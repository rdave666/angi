package com.example.angi.domain.conversation

import com.example.angi.data.db.ConversationRepository
import com.example.angi.data.models.ModelRepository
import com.example.angi.data.settings.InferenceSource
import com.example.angi.data.settings.SettingsRepository
import com.example.angi.domain.agent.AgentPlanner
import com.example.angi.domain.agent.ContextStats
import com.example.angi.domain.agent.ExecutionEvidence
import com.example.angi.domain.agent.FailureRecovery
import com.example.angi.domain.agent.LocalToolCallParser
import com.example.angi.domain.agent.ObjectivePlan
import com.example.angi.domain.agent.PendingToolConfirmation
import com.example.angi.domain.agent.TaskOutcome
import com.example.angi.domain.context.ContextManager
import com.example.angi.domain.inference.ChatRequestContext
import com.example.angi.domain.inference.GenerationEvent
import com.example.angi.domain.inference.GenerationRequest
import com.example.angi.domain.inference.InferenceEngine
import com.example.angi.domain.memory.MemoryService
import com.example.angi.domain.tools.ToolCall
import com.example.angi.domain.tools.ToolExecutor
import com.example.angi.domain.tools.ToolExecutionContext
import com.example.angi.domain.tools.ToolRegistry
import com.example.angi.tools.extensible.SkillCatalog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Autonomous objective → plan → tool execution → observation → adaptation loop.
 *
 * Truthfulness rules:
 * - Inference failures are never replaced with fabricated answers.
 * - Tool results shown to the model and displayed in UI come from real ToolExecutor calls.
 * - A task is marked VERIFIED only when planned steps succeeded with real positive evidence.
 */
class ConversationService(
    private val conversationRepository: ConversationRepository,
    private val modelRepository: ModelRepository,
    private val settingsRepository: SettingsRepository,
    private val inferenceEngine: InferenceEngine,
    private val toolRegistry: ToolRegistry,
    private val toolExecutor: ToolExecutor,
    private val externalInferenceEngine: InferenceEngine? = null,
    private val promptBuilder: PromptBuilder = StandardPromptBuilder(),
    private val memoryService: MemoryService? = null,
    private val contextManager: ContextManager? = null,
    private val agentPlanner: AgentPlanner = AgentPlanner(),
    private val skillCatalog: SkillCatalog? = null,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.Default)
) {

    companion object {
        const val MAX_TOOL_STEPS = 8
        private const val MAX_REFLECTION_STEPS = 2
        private val AUTONOMOUS_PROTOCOL = """
You are ANGI, a local-first autonomous AI assistant on Samsung Galaxy S23 Ultra (Snapdragon 8 Gen 2).
Operate as an agent, not a chatbot that only gives instructions:
1. Work through the active objective and plan step by step.
2. When a tool is needed, call it using the declared tool format. Observe the real result before proceeding.
3. If a tool fails, read the error, adapt your arguments or choose another permitted tool. Never claim success for a failed call.
4. Respect user permission boundaries. Never attempt to bypass disabled tools or required confirmations.
5. Finish only when the objective is actually accomplished, or state precisely what failed and why.
6. Use persistent memory only for facts explicitly listed in the memory block; never invent memories.
""".trimIndent()
    }

    private val _generationState = MutableStateFlow<GenerationState>(GenerationState.Idle)
    val generationState: StateFlow<GenerationState> = _generationState.asStateFlow()

    private val _activePlan = MutableStateFlow<ObjectivePlan?>(null)
    val activePlan: StateFlow<ObjectivePlan?> = _activePlan.asStateFlow()

    private val _lastOutcome = MutableStateFlow<TaskOutcome?>(null)
    val lastOutcome: StateFlow<TaskOutcome?> = _lastOutcome.asStateFlow()

    private val _contextStats = MutableStateFlow<ContextStats?>(null)
    val contextStats: StateFlow<ContextStats?> = _contextStats.asStateFlow()

    private val _pendingConfirmation = MutableStateFlow<PendingToolConfirmation?>(null)
    val pendingConfirmation: StateFlow<PendingToolConfirmation?> = _pendingConfirmation.asStateFlow()

    private var activeJob: Job? = null

    @Volatile
    private var activeInferenceEngine: InferenceEngine? = null

    fun sendUserMessage(
        conversationId: String,
        userText: String,
        currentMessages: List<Message>,
        toolConfirmed: Boolean = false
    ) {
        if (_generationState.value !is GenerationState.Idle &&
            _generationState.value !is GenerationState.Failed &&
            _generationState.value !is GenerationState.AwaitingConfirmation
        ) {
            return
        }
        if (_pendingConfirmation.value != null) return

        val userMessage = Message.User(
            id = UUID.randomUUID().toString(),
            conversationId = conversationId,
            text = userText
        )

        activeJob = scope.launch {
            conversationRepository.saveMessage(userMessage)

            val settings = settingsRepository.settings.value
            val useExternal = settings.inferenceSource == InferenceSource.EXTERNAL
            val engine = if (useExternal) {
                externalInferenceEngine ?: run {
                    _generationState.value = GenerationState.Failed("External inference provider is unavailable.")
                    return@launch
                }
            } else {
                inferenceEngine
            }
            activeInferenceEngine = engine

            if (useExternal) {
                if (settings.externalApiBaseUrl.isBlank() || settings.externalApiKey.isBlank()) {
                    _generationState.value = GenerationState.Failed(
                        "External provider needs an OpenAI-compatible endpoint and API key."
                    )
                    activeInferenceEngine = null
                    return@launch
                }
                if (settings.externalModelId.isBlank()) {
                    _generationState.value = GenerationState.Failed(
                        "Select an external model in Settings before starting a chat."
                    )
                    activeInferenceEngine = null
                    return@launch
                }
            }

            val localModel = if (useExternal) {
                null
            } else {
                modelRepository.getActiveModel() ?: run {
                    _generationState.value = GenerationState.Failed(
                        "No active model found. Please select a model in Model Manager."
                    )
                    activeInferenceEngine = null
                    return@launch
                }
            }

            val availableTools = toolRegistry.getAllDefinitions()
                .filter { settingsRepository.isToolEnabled(it.name) }
            val toolNames = availableTools.map { it.name }.toSet()

            // Durable memory: extract facts/objectives stated by the user (never fake).
            runCatching {
                memoryService?.extractFromUserText(userText, conversationId)
            }

            var plan = agentPlanner.createPlan(userText, availableTools.map { it.name })
            _activePlan.value = plan
            _lastOutcome.value = null
            var currentHistory = currentMessages + userMessage
            var toolStepCount = 0
            var reflectionCount = 0
            val failureSignatures = mutableListOf<String>()
            val failures = mutableListOf<String>()

            try {
                runAgentLoop(
                    conversationId = conversationId,
                    engine = engine,
                    useExternal = useExternal,
                    settings = settings,
                    localModel = localModel,
                    availableTools = availableTools,
                    toolNames = toolNames,
                    initialHistory = currentHistory,
                    initialPlan = plan,
                    initialToolSteps = toolStepCount,
                    initialReflectionCount = reflectionCount,
                    failureSignatures = failureSignatures,
                    failures = failures,
                    toolConfirmed = toolConfirmed
                )
            } finally {
                activeInferenceEngine = null
            }
        }
    }

    private suspend fun runAgentLoop(
        conversationId: String,
        engine: InferenceEngine,
        useExternal: Boolean,
        settings: com.example.angi.data.settings.AngiSettings,
        localModel: com.example.angi.domain.models.ModelDescriptor?,
        availableTools: List<com.example.angi.domain.tools.ToolDefinition>,
        toolNames: Set<String>,
        initialHistory: List<Message>,
        initialPlan: ObjectivePlan,
        initialToolSteps: Int,
        initialReflectionCount: Int,
        failureSignatures: MutableList<String>,
        failures: MutableList<String>,
        toolConfirmed: Boolean = false
    ) {
        var currentHistory = initialHistory
        var plan = initialPlan
        var toolStepCount = initialToolSteps
        var reflectionCount = initialReflectionCount
        var autoConfirm = toolConfirmed

        while (toolStepCount + reflectionCount < MAX_TOOL_STEPS + MAX_REFLECTION_STEPS) {
            _generationState.value = GenerationState.Preparing(
                if (useExternal) {
                    "Preparing external model ${settings.externalModelId}..."
                } else {
                    "Preparing model context on ${localModel!!.preferredCompute.name}..."
                }
            )

            val recalledMemories = runCatching {
                val query = currentHistory.filterIsInstance<Message.User>().lastOrNull()?.text.orEmpty()
                memoryService?.recall(query, limit = 8)?.entries.orEmpty()
            }.getOrDefault(emptyList())

            // Budget skill instructions against the real prompt ceiling: reserve
            // a quarter of the ceiling for the current request/history/memories
            // so skill text can never crowd the user's own message out.
            val promptCeiling = contextManager?.let {
                (it.budget.maxTokens - it.budget.reserveForGeneration).coerceAtLeast(0)
            } ?: settings.contextLength.coerceAtLeast(0)
            val fixedText = settings.systemPrompt.orEmpty() + "\n\n" + AUTONOMOUS_PROTOCOL +
                "\n\n" + plan.formatForPrompt()
            val estimateTokens = { text: String ->
                contextManager?.estimateTokens(text) ?: ((text.length / 3.5).toInt() + 1)
            }
            val fixedTokens = estimateTokens(fixedText)
            val skillAllowanceTokens = (promptCeiling - fixedTokens - promptCeiling / 4).coerceAtLeast(0)
            // Coarse char pre-cap for the catalog API (its own hard caps also
            // apply), then trim in token units with the same estimator used
            // for the rest of the prompt instead of trusting a fixed
            // chars-per-token conversion.
            val skillMaxChars = (skillAllowanceTokens * 3.5).toInt()
            var skillBlock = runCatching {
                skillCatalog?.instructionsBlock(
                    userText = currentHistory.filterIsInstance<Message.User>().lastOrNull()?.text.orEmpty(),
                    skillsEnabled = settings.isSkillsEnabled,
                    maxChars = skillMaxChars
                ).orEmpty()
            }.getOrDefault("")
            while (skillBlock.isNotEmpty() && estimateTokens(skillBlock) > skillAllowanceTokens) {
                val excessTokens = estimateTokens(skillBlock) - skillAllowanceTokens
                skillBlock = skillBlock.dropLast((excessTokens * 4).coerceAtLeast(1))
            }
            val baseSystem = listOf(settings.systemPrompt.orEmpty(), AUTONOMOUS_PROTOCOL, skillBlock)
                .filter { it.isNotBlank() }.joinToString("\n\n")
            val effectiveSystem = if (contextManager != null) {
                contextManager.buildSystemPrompt(baseSystem, recalledMemories, plan.formatForPrompt(), toolNames.toList())
            } else {
                buildString {
                    append(baseSystem).append("\n\n").append(plan.formatForPrompt())
                    if (recalledMemories.isNotEmpty()) {
                        append("\n\nPersistent memory (stated by user, do not invent):\n")
                        recalledMemories.forEach { append("- ").append(it.content).append('\n') }
                    }
                }
            }

            val prepared = contextManager?.prepare(
                messages = currentHistory,
                systemInstruction = effectiveSystem,
                memories = recalledMemories,
                planText = plan.formatForPrompt()
            )
            val rawWindow = prepared?.messages ?: currentHistory
            val windowedHistory = if (useExternal) sanitizeExternalWindow(rawWindow) else rawWindow
            _contextStats.value = ContextStats(
                estimatedTokens = prepared?.estimatedTokens ?: (estimateTokens(windowedHistory) + effectiveSystem.length / 4),
                budgetTokens = contextManager?.budget?.maxTokens ?: settings.contextLength,
                droppedMessages = prepared?.droppedCount ?: 0,
                compactedToolOutputs = prepared?.compactedToolOutputs ?: 0,
                recalledMemories = recalledMemories.size,
                planIncluded = true
            )

            val prompt = if (useExternal) {
                ""
            } else {
                engine.applyChatTemplate(
                    messages = windowedHistory,
                    availableTools = availableTools,
                    systemInstruction = effectiveSystem
                ).getOrElse {
                    promptBuilder.build(
                        messages = windowedHistory,
                        availableTools = availableTools,
                        model = localModel!!,
                        systemInstruction = effectiveSystem
                    )
                }
            }

            val request = GenerationRequest(
                prompt = prompt,
                maxTokens = settings.maxTokens,
                temperature = settings.temperature,
                topP = settings.topP,
                systemPrompt = effectiveSystem,
                chatContext = ChatRequestContext(
                    messages = windowedHistory,
                    availableTools = availableTools,
                    systemInstruction = effectiveSystem
                ),
                modelId = if (useExternal) settings.externalModelId else localModel?.id
            )

            val assistantMsgId = UUID.randomUUID().toString()
            val streamedText = StringBuilder()
            var detectedToolCall: ToolCall? = null
            var generationFailed = false
            var lastMetrics: com.example.angi.domain.inference.GenerationMetrics? = null

            _generationState.value = GenerationState.Generating("", 0)

            engine.generate(request).collect { event ->
                when (event) {
                    is GenerationEvent.Token -> {
                        streamedText.append(event.text)
                        _generationState.value = GenerationState.Generating(
                            streamedText.toString(),
                            streamedText.length
                        )
                    }
                    is GenerationEvent.ToolRequest -> {
                        detectedToolCall = event.toolCall
                    }
                    is GenerationEvent.Metrics -> {
                        lastMetrics = event.stats
                    }
                    is GenerationEvent.Error -> {
                        generationFailed = true
                        _generationState.value = GenerationState.Failed(event.userMessage)
                    }
                    is GenerationEvent.Completed -> Unit
                }
            }

            if (generationFailed) {
                val errorText = (_generationState.value as? GenerationState.Failed)?.error ?: "Inference failed"
                failures.add(errorText)
                _lastOutcome.value = agentPlanner.buildOutcome(plan, "", failures, aborted = true)
                return
            }

            // Local models may emit tool JSON outside the native parser's fenced format.
            if (detectedToolCall == null && !useExternal) {
                detectedToolCall = LocalToolCallParser.parse(streamedText.toString(), toolNames)
            }

            // Allow a model to propose a refined plan once, before any real evidence exists.
            if (plan.evidence.isEmpty()) {
                agentPlanner.parseProposedPlan(streamedText.toString(), plan.objective)?.let { proposed ->
                    plan = proposed
                    _activePlan.value = plan
                }
            }

            val assistantMsg = Message.Assistant(
                id = assistantMsgId,
                conversationId = conversationId,
                text = streamedText.toString(),
                metrics = lastMetrics,
                toolCall = detectedToolCall
            )
            conversationRepository.saveMessage(assistantMsg)
            currentHistory = currentHistory + assistantMsg

            val toolCall = detectedToolCall
            if (toolCall == null) {
                // If a plan still has unfinished steps after real tool evidence, ask for
                // one bounded verification/reflection pass before declaring completion.
                if (plan.status == com.example.angi.domain.agent.PlanStatus.ACTIVE && toolStepCount > 0 && reflectionCount < 1) {
                    reflectionCount++
                    currentHistory = currentHistory + Message.User(
                        id = UUID.randomUUID().toString(),
                        conversationId = conversationId,
                        text = "[ANGI verification step] Review the real tool results above. Either execute a remaining needed tool to finish the objective, or state precisely what could not be verified. Do not claim success for failed calls."
                    )
                    continue
                }
                runCatching { memoryService?.extractFromAssistantText(assistantMsg.text, conversationId) }
                val outcome = agentPlanner.buildOutcome(plan, assistantMsg.text, failures)
                _lastOutcome.value = outcome
                _generationState.value = GenerationState.Idle
                return
            }

            if (toolStepCount >= MAX_TOOL_STEPS) {
                val limitMessage = "Stopped: maximum $MAX_TOOL_STEPS tool steps reached."
                failures.add(limitMessage)
                _lastOutcome.value = agentPlanner.buildOutcome(plan, assistantMsg.text, failures, aborted = true)
                _generationState.value = GenerationState.Failed(limitMessage)
                return
            }

            toolStepCount++
            _generationState.value = GenerationState.ExecutingTool(toolCall.name)

            val rawToolResult = toolExecutor.execute(
                toolName = toolCall.name,
                arguments = toolCall.arguments,
                confirmed = autoConfirm,
                context = ToolExecutionContext(conversationId)
            )

            if (rawToolResult.requiresConfirmation) {
                _pendingConfirmation.value = PendingToolConfirmation(
                    conversationId = conversationId,
                    toolName = toolCall.name,
                    arguments = toolCall.arguments,
                    toolCallId = toolCall.id,
                    pendingHistory = currentHistory,
                    pendingPlan = plan,
                    toolStepCount = toolStepCount
                )
                _generationState.value = GenerationState.AwaitingConfirmation(toolCall, toolCall.name)
                return
            }

            val consumed = consumeToolResult(
                conversationId = conversationId,
                toolCall = toolCall,
                toolResult = rawToolResult.copy(callId = toolCall.id),
                plan = plan,
                currentHistory = currentHistory,
                toolNames = toolNames,
                failureSignatures = failureSignatures,
                failures = failures
            )
            plan = consumed.plan
            currentHistory = consumed.history
            autoConfirm = false
        }

        val limitMessage = "Stopped: bounded autonomous step budget reached before verification."
        failures.add(limitMessage)
        _lastOutcome.value = agentPlanner.buildOutcome(plan, "", failures, aborted = true)
        _generationState.value = GenerationState.Failed(limitMessage)
    }

    private data class ConsumptionResult(val plan: ObjectivePlan, val history: List<Message>)

    private suspend fun consumeToolResult(
        conversationId: String,
        toolCall: ToolCall,
        toolResult: com.example.angi.domain.tools.ToolResult,
        plan: ObjectivePlan,
        currentHistory: List<Message>,
        toolNames: Set<String>,
        failureSignatures: MutableList<String>,
        failures: MutableList<String>
    ): ConsumptionResult {
        val toolMessage = Message.Tool(
            id = UUID.randomUUID().toString(),
            conversationId = conversationId,
            result = toolResult
        )
        conversationRepository.saveMessage(toolMessage)
        var nextHistory = currentHistory + toolMessage
        val evidence = ExecutionEvidence(
            toolName = toolCall.name,
            arguments = toolCall.arguments,
            isSuccess = toolResult.isSuccess,
            summary = FailureRecovery.evidenceSummary(toolResult)
        )
        var nextPlan = agentPlanner.recordEvidence(plan, evidence)
        _activePlan.value = nextPlan

        if (!toolResult.isSuccess) {
            val definition = toolRegistry.getTool(toolCall.name)?.definition
            val advice = FailureRecovery.advise(
                result = toolResult,
                call = toolCall,
                definition = definition,
                attemptCount = failureSignatures.count { it.startsWith("${toolCall.name}|") } + 1,
                priorSignatures = failureSignatures
            )
            failureSignatures.add(advice.signature)
            failures.add("${toolCall.name}: ${toolResult.error ?: toolResult.output.take(160)}")
            nextHistory = nextHistory + Message.User(
                id = UUID.randomUUID().toString(),
                conversationId = conversationId,
                text = "[ANGI failure recovery]\n${advice.guidance}"
            )
            if (!advice.shouldRetry || nextPlan.status == com.example.angi.domain.agent.PlanStatus.BLOCKED) {
                // Give the model one chance to report honestly or choose an alternative.
                nextHistory = nextHistory + Message.User(
                    id = UUID.randomUUID().toString(),
                    conversationId = conversationId,
                    text = "[ANGI instruction] Do not repeat this failed call. Either use a different permitted tool or explain the blocker truthfully."
                )
            }
        }
        return ConsumptionResult(nextPlan, nextHistory)
    }

    fun confirmPendingTool() {
        val pending = _pendingConfirmation.value ?: return
        _pendingConfirmation.value = null
        activeJob = scope.launch {
            continueAfterConfirmation(pending, approved = true)
        }
    }

    fun denyPendingTool() {
        val pending = _pendingConfirmation.value ?: return
        _pendingConfirmation.value = null
        activeJob = scope.launch {
            continueAfterConfirmation(pending, approved = false)
        }
    }

    private suspend fun continueAfterConfirmation(pending: PendingToolConfirmation, approved: Boolean) {
        val settings = settingsRepository.settings.value
        val useExternal = settings.inferenceSource == InferenceSource.EXTERNAL
        val engine = if (useExternal) externalInferenceEngine else inferenceEngine
        if (engine == null) {
            _generationState.value = GenerationState.Failed("Inference engine unavailable.")
            return
        }
        activeInferenceEngine = engine
        val localModel = if (useExternal) null else modelRepository.getActiveModel()
        val availableTools = toolRegistry.getAllDefinitions()
            .filter { settingsRepository.isToolEnabled(it.name) }
        val toolNames = availableTools.map { it.name }.toSet()
        val failures = mutableListOf<String>()
        val failureSignatures = mutableListOf<String>()
        try {
            var history = pending.pendingHistory
            var plan = pending.pendingPlan ?: agentPlanner.createPlan("Approved tool action", availableTools.map { it.name })
            if (approved) {
                _generationState.value = GenerationState.ExecutingTool(pending.toolName)
                val result = toolExecutor.execute(
                    toolName = pending.toolName,
                    arguments = pending.arguments,
                    confirmed = true,
                    context = ToolExecutionContext(pending.conversationId)
                )
                val consumed = consumeToolResult(
                    conversationId = pending.conversationId,
                    toolCall = ToolCall(pending.toolCallId, pending.toolName, pending.arguments),
                    toolResult = result.copy(callId = pending.toolCallId),
                    plan = plan,
                    currentHistory = history,
                    toolNames = toolNames,
                    failureSignatures = failureSignatures,
                    failures = failures
                )
                plan = consumed.plan
                history = consumed.history
            } else {
                val denied = com.example.angi.domain.tools.ToolResult(
                    callId = pending.toolCallId,
                    toolName = pending.toolName,
                    isSuccess = false,
                    output = "User denied permission to execute '${pending.toolName}'.",
                    error = "USER_DENIED"
                )
                val consumed = consumeToolResult(
                    conversationId = pending.conversationId,
                    toolCall = ToolCall(pending.toolCallId, pending.toolName, pending.arguments),
                    toolResult = denied,
                    plan = plan,
                    currentHistory = history,
                    toolNames = toolNames,
                    failureSignatures = failureSignatures,
                    failures = failures
                )
                plan = consumed.plan
                history = consumed.history
            }
            runAgentLoop(
                conversationId = pending.conversationId,
                engine = engine,
                useExternal = useExternal,
                settings = settings,
                localModel = localModel,
                availableTools = availableTools,
                toolNames = toolNames,
                initialHistory = history,
                initialPlan = plan,
                initialToolSteps = pending.toolStepCount,
                initialReflectionCount = 1,
                failureSignatures = failureSignatures,
                failures = failures
            )
        } finally {
            activeInferenceEngine = null
        }
    }

    fun stopGeneration() {
        scope.launch {
            _generationState.value = GenerationState.Stopping
            activeInferenceEngine?.cancel()
            activeJob?.cancel()
            activeInferenceEngine = null
            _pendingConfirmation.value = null
            _generationState.value = GenerationState.Idle
        }
    }

    /** OpenAI-compatible APIs reject orphan tool results or unanswered tool calls. */
    private fun sanitizeExternalWindow(messages: List<Message>): List<Message> {
        val validToolIds = mutableSetOf<String>()
        var pendingCallId: String? = null
        for (message in messages) {
            when (message) {
                is Message.Assistant -> pendingCallId = message.toolCall?.id
                is Message.Tool -> {
                    if (pendingCallId != null && message.result.callId == pendingCallId) {
                        validToolIds.add(pendingCallId)
                    }
                    pendingCallId = null
                }
                else -> pendingCallId = null
            }
        }
        return messages.filter { message ->
            message !is Message.Tool || message.result.callId in validToolIds
        }.map { message ->
            if (message is Message.Assistant && message.toolCall != null && message.toolCall.id !in validToolIds) {
                message.copy(toolCall = null)
            } else {
                message
            }
        }
    }

    private fun estimateTokens(messages: List<Message>): Int = messages.sumOf { message ->
        when (message) {
            is Message.User -> message.text.length
            is Message.Assistant -> message.text.length
            is Message.Tool -> message.result.output.length
        }
    } / 4
}
