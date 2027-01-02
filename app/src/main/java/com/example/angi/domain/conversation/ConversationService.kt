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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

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
    // SupervisorJob: one child's uncaught failure must not cancel this scope
    // and permanently deaden every later launch (send / resume / stop).
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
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

    @Volatile
    private var activeJob: Job? = null

    @Volatile
    private var activeInferenceEngine: InferenceEngine? = null

    /** Serializes synchronous claim transitions (send / confirm / deny / stop). */
    private val stateLock = Any()

    /**
     * Monotonic run token. Every accepted send/resume (and every stop) claims a
     * new token; a stale run must not publish state, clear the successor's
     * engine, or overwrite its outcome.
     */
    private val generationToken = AtomicLong(0L)

    private fun isCurrent(token: Long): Boolean = generationToken.get() == token

    private fun setStateIfCurrent(token: Long, state: GenerationState) {
        if (isCurrent(token)) _generationState.value = state
    }

    private fun clearEngineIfCurrent(token: Long) {
        if (isCurrent(token)) activeInferenceEngine = null
    }

    private fun isBusyState(state: GenerationState): Boolean =
        state is GenerationState.Preparing ||
            state is GenerationState.Generating ||
            state is GenerationState.ExecutingTool ||
            state is GenerationState.Stopping

    /**
     * Terminal publish for a token-current cancellation (e.g. a
     * CancellationException thrown by engine/tool code for this run; a user
     * stop invalidates the token first, so its stopper owns publishing Idle).
     * Without this the state latches busy forever, so later sends are
     * claimed against a dead generation.
     */
    private fun publishIdleOnCancellation(token: Long) {
        if (isCurrent(token) && isBusyState(_generationState.value)) {
            _generationState.value = GenerationState.Idle
        }
    }

    /** Terminal publish for an unexpected failure; never overwrite a successor run. */
    private fun publishFailedOnException(token: Long, error: Throwable) {
        val message = error.message?.takeIf { it.isNotBlank() }
            ?: "Generation failed unexpectedly (${error::class.simpleName ?: "error"})."
        setStateIfCurrent(token, GenerationState.Failed(message))
    }

    /**
     * Claims the busy slot synchronously (under [stateLock], before launching)
     * so a double-send cannot spawn concurrent jobs. Returns whether the
     * message was accepted; callers should clear their draft only on `true`.
     */
    fun sendUserMessage(
        conversationId: String,
        userText: String,
        currentMessages: List<Message>,
        toolConfirmed: Boolean = false
    ): Boolean {
        var token = -1L
        synchronized(stateLock) {
            val state = _generationState.value
            val allowed = (state is GenerationState.Idle ||
                state is GenerationState.Failed ||
                state is GenerationState.AwaitingConfirmation) &&
                _pendingConfirmation.value == null
            if (allowed) {
                token = generationToken.incrementAndGet()
                _generationState.value = GenerationState.Preparing("Starting...")
            }
        }
        if (token < 0L) return false

        val userMessage = Message.User(
            id = UUID.randomUUID().toString(),
            conversationId = conversationId,
            text = userText
        )

        activeJob = scope.launch {
          try {
            conversationRepository.saveMessage(userMessage)
            if (!isCurrent(token)) return@launch

            val settings = settingsRepository.settings.value
            val useExternal = settings.inferenceSource == InferenceSource.EXTERNAL
            val engine = if (useExternal) {
                externalInferenceEngine ?: run {
                    setStateIfCurrent(token, GenerationState.Failed("External inference provider is unavailable."))
                    return@launch
                }
            } else {
                inferenceEngine
            }
            activeInferenceEngine = engine

            if (useExternal) {
                if (settings.externalApiBaseUrl.isBlank() || settings.externalApiKey.isBlank()) {
                    setStateIfCurrent(
                        token,
                        GenerationState.Failed(
                            "External provider needs an OpenAI-compatible endpoint and API key."
                        )
                    )
                    return@launch
                }
                if (settings.externalModelId.isBlank()) {
                    setStateIfCurrent(
                        token,
                        GenerationState.Failed(
                            "Select an external model in Settings before starting a chat."
                        )
                    )
                    return@launch
                }
            }

            val localModel = if (useExternal) {
                null
            } else {
                modelRepository.getActiveModel() ?: run {
                    setStateIfCurrent(
                        token,
                        GenerationState.Failed(
                            "No active model found. Please select a model in Model Manager."
                        )
                    )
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
            if (isCurrent(token)) {
                _activePlan.value = plan
                _lastOutcome.value = null
            }
            var currentHistory = currentMessages + userMessage
            var toolStepCount = 0
            var reflectionCount = 0
            val failureSignatures = mutableListOf<String>()
            val failures = mutableListOf<String>()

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
                toolConfirmed = toolConfirmed,
                generationTokenValue = token,
                originalUserText = userText
            )
          } catch (e: CancellationException) {
            publishIdleOnCancellation(token)
            throw e
          } catch (e: Exception) {
            publishFailedOnException(token, e)
          } finally {
            clearEngineIfCurrent(token)
          }
        }
        return true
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
        toolConfirmed: Boolean = false,
        generationTokenValue: Long,
        originalUserText: String = ""
    ) {
        var currentHistory = initialHistory
        var plan = initialPlan
        var toolStepCount = initialToolSteps
        var reflectionCount = initialReflectionCount
        var autoConfirm = toolConfirmed
        // Pin the real user request for gating/recall: synthetic recovery and
        // verification User messages appended below must not hijack either.
        val pinnedUserText = originalUserText.ifBlank { plan.objective }

        while (toolStepCount + reflectionCount < MAX_TOOL_STEPS + MAX_REFLECTION_STEPS) {
            if (!isCurrent(generationTokenValue)) return
            if (!useExternal && localModel == null) {
                setStateIfCurrent(
                    generationTokenValue,
                    GenerationState.Failed("No active model found. Please select a model in Model Manager.")
                )
                return
            }
            setStateIfCurrent(
                generationTokenValue,
                GenerationState.Preparing(
                    if (useExternal) {
                        "Preparing external model ${settings.externalModelId}..."
                    } else {
                        "Preparing model context on ${localModel?.preferredCompute?.name ?: "active model"}..."
                    }
                )
            )

            val recalledMemories = runCatching {
                memoryService?.recall(pinnedUserText, limit = 8)?.entries.orEmpty()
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
                    userText = pinnedUserText,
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
                    localModel?.let { model ->
                        promptBuilder.build(
                            messages = windowedHistory,
                            availableTools = availableTools,
                            model = model,
                            systemInstruction = effectiveSystem
                        )
                    } ?: ""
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

            setStateIfCurrent(generationTokenValue, GenerationState.Generating("", 0))

            engine.generate(request).collect { event ->
                when (event) {
                    is GenerationEvent.Token -> {
                        streamedText.append(event.text)
                        setStateIfCurrent(
                            generationTokenValue,
                            GenerationState.Generating(
                                streamedText.toString(),
                                streamedText.length
                            )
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
                        setStateIfCurrent(generationTokenValue, GenerationState.Failed(event.userMessage))
                    }
                    is GenerationEvent.Completed -> Unit
                }
            }

            if (!isCurrent(generationTokenValue)) return
            if (generationFailed) {
                val errorText = (_generationState.value as? GenerationState.Failed)?.error ?: "Inference failed"
                failures.add(errorText)
                if (isCurrent(generationTokenValue)) {
                    _lastOutcome.value = agentPlanner.buildOutcome(plan, "", failures, aborted = true)
                }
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
                if (isCurrent(generationTokenValue)) {
                    _lastOutcome.value = outcome
                    setStateIfCurrent(generationTokenValue, GenerationState.Idle)
                }
                return
            }

            if (toolStepCount >= MAX_TOOL_STEPS) {
                // Persist a synthetic result so this Assistant(toolCall) is answered.
                val limitMessage = "Stopped: maximum $MAX_TOOL_STEPS tool steps reached."
                val consumed = persistSyntheticToolResult(
                    conversationId = conversationId,
                    toolCall = toolCall,
                    errorCode = "STEP_LIMIT",
                    output = "$limitMessage The proposed '${toolCall.name}' call was not executed.",
                    plan = plan,
                    currentHistory = currentHistory,
                    toolNames = toolNames,
                    failureSignatures = failureSignatures,
                    failures = failures
                )
                plan = consumed.plan
                // consumeToolResult already recorded the STEP_LIMIT failure.
                if (isCurrent(generationTokenValue)) {
                    _lastOutcome.value = agentPlanner.buildOutcome(plan, assistantMsg.text, failures, aborted = true)
                    setStateIfCurrent(generationTokenValue, GenerationState.Failed(limitMessage))
                }
                return
            }

            toolStepCount++
            setStateIfCurrent(generationTokenValue, GenerationState.ExecutingTool(toolCall.name))

            val rawToolResult = try {
                toolExecutor.execute(
                    toolName = toolCall.name,
                    arguments = toolCall.arguments,
                    confirmed = autoConfirm,
                    context = ToolExecutionContext(conversationId)
                )
            } catch (e: CancellationException) {
                // Cancellation must propagate, never become a fabricated failure
                // result. ToolExecutor's own runCatching fix is owned elsewhere;
                // once it rethrows, this path closes the orphan tool call.
                withContext(NonCancellable) {
                    persistSyntheticToolResult(
                        conversationId = conversationId,
                        toolCall = toolCall,
                        errorCode = "STOPPED",
                        output = "Generation stopped while '${toolCall.name}' was executing; its result is unknown and it was not recorded as a failure.",
                        plan = plan,
                        currentHistory = currentHistory,
                        toolNames = toolNames,
                        failureSignatures = failureSignatures,
                        failures = failures
                    )
                }
                throw e
            }

            if (rawToolResult.requiresConfirmation) {
                _pendingConfirmation.value = PendingToolConfirmation(
                    conversationId = conversationId,
                    toolName = toolCall.name,
                    arguments = toolCall.arguments,
                    toolCallId = toolCall.id,
                    pendingHistory = currentHistory,
                    pendingPlan = plan,
                    toolStepCount = toolStepCount,
                    failures = failures.toList(),
                    failureSignatures = failureSignatures.toList(),
                    reflectionCount = reflectionCount,
                    originalUserText = pinnedUserText,
                    useExternal = useExternal,
                    externalModelId = if (useExternal) settings.externalModelId else null,
                    localModelId = localModel?.id
                )
                setStateIfCurrent(generationTokenValue, GenerationState.AwaitingConfirmation(toolCall, toolCall.name))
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
        // Defensive: never leave an Assistant(toolCall) without its Tool message.
        orphanToolCall(currentHistory)?.let { orphan ->
            val consumed = persistSyntheticToolResult(
                conversationId = conversationId,
                toolCall = orphan,
                errorCode = "STEP_LIMIT",
                output = "$limitMessage The proposed '${orphan.name}' call was not executed.",
                plan = plan,
                currentHistory = currentHistory,
                toolNames = toolNames,
                failureSignatures = failureSignatures,
                failures = failures
            )
            plan = consumed.plan
            currentHistory = consumed.history
        }
        failures.add(limitMessage)
        if (isCurrent(generationTokenValue)) {
            _lastOutcome.value = agentPlanner.buildOutcome(plan, "", failures, aborted = true)
            setStateIfCurrent(generationTokenValue, GenerationState.Failed(limitMessage))
        }
    }

    /** Last Assistant tool call in [history] not yet answered by a matching Tool message. */
    private fun orphanToolCall(history: List<Message>): ToolCall? {
        var pending: ToolCall? = null
        for (message in history) {
            when (message) {
                is Message.Assistant -> pending = message.toolCall
                is Message.Tool -> if (pending != null && message.result.callId == pending.id) pending = null
                is Message.User -> Unit
            }
        }
        return pending
    }

    /** Persists a denied/step-limit/stopped result through the normal consume path. */
    private suspend fun persistSyntheticToolResult(
        conversationId: String,
        toolCall: ToolCall,
        errorCode: String,
        output: String,
        plan: ObjectivePlan,
        currentHistory: List<Message>,
        toolNames: Set<String>,
        failureSignatures: MutableList<String>,
        failures: MutableList<String>
    ): ConsumptionResult = consumeToolResult(
        conversationId = conversationId,
        toolCall = toolCall,
        toolResult = com.example.angi.domain.tools.ToolResult(
            callId = toolCall.id,
            toolName = toolCall.name,
            isSuccess = false,
            output = output,
            error = errorCode
        ),
        plan = plan,
        currentHistory = currentHistory,
        toolNames = toolNames,
        failureSignatures = failureSignatures,
        failures = failures
    )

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

        if (!toolResult.isSuccess && toolResult.error != "STOPPED") {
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

    fun confirmPendingTool() = resumePending(approved = true)

    fun denyPendingTool() = resumePending(approved = false)

    /** Atomically claims the pending confirmation before launching the resume job. */
    private fun resumePending(approved: Boolean) {
        var claimed: PendingToolConfirmation? = null
        var token = -1L
        synchronized(stateLock) {
            val current = _pendingConfirmation.value
            if (current != null) {
                claimed = current
                _pendingConfirmation.value = null
                token = generationToken.incrementAndGet()
                _generationState.value = if (approved) {
                    GenerationState.ExecutingTool(current.toolName)
                } else {
                    GenerationState.Preparing("Resuming after denied tool call...")
                }
            }
        }
        val pending = claimed ?: return
        activeJob = scope.launch {
            try {
                continueAfterConfirmation(pending, approved = approved, token = token)
            } catch (e: CancellationException) {
                publishIdleOnCancellation(token)
                throw e
            } catch (e: Exception) {
                publishFailedOnException(token, e)
            }
        }
    }

    private suspend fun continueAfterConfirmation(
        pending: PendingToolConfirmation,
        approved: Boolean,
        token: Long
    ) {
        val settings = settingsRepository.settings.value
        // Resume on the routing captured at send time when available; a settings
        // flip while awaiting confirmation must not silently swap engines/models.
        val useExternal = pending.useExternal ?: (settings.inferenceSource == InferenceSource.EXTERNAL)
        val effectiveSettings = if (pending.useExternal == null) {
            settings
        } else {
            settings.copy(
                inferenceSource = if (useExternal) InferenceSource.EXTERNAL else InferenceSource.LOCAL,
                externalModelId = pending.externalModelId ?: settings.externalModelId
            )
        }
        val engine = if (useExternal) externalInferenceEngine else inferenceEngine
        val availableTools = toolRegistry.getAllDefinitions()
            .filter { settingsRepository.isToolEnabled(it.name) }
        val toolNames = availableTools.map { it.name }.toSet()
        val failures = pending.failures.toMutableList()
        val failureSignatures = pending.failureSignatures.toMutableList()
        val localModel = if (useExternal) {
            null
        } else if (pending.localModelId != null) {
            runCatching { modelRepository.getModelById(pending.localModelId) }.getOrNull()
                ?: modelRepository.getActiveModel()?.takeIf { it.id == pending.localModelId }
        } else {
            modelRepository.getActiveModel()
        }
        val validationError: String? = when {
            engine == null -> "Inference engine unavailable."
            useExternal && (effectiveSettings.externalApiBaseUrl.isBlank() || effectiveSettings.externalApiKey.isBlank()) ->
                "External provider needs an OpenAI-compatible endpoint and API key."
            useExternal && effectiveSettings.externalModelId.isBlank() ->
                "Select an external model in Settings before starting a chat."
            !useExternal && localModel == null ->
                "No active model found. Please select a model in Model Manager."
            else -> null
        }
        try {
            var history = pending.pendingHistory
            var plan = pending.pendingPlan ?: agentPlanner.createPlan(
                pending.originalUserText.ifBlank { "Approved tool action" },
                availableTools.map { it.name }
            )
            if (validationError != null) {
                // Answer the pending tool call synthetically, then fail truthfully
                // instead of crashing (previously localModel!! in the loop).
                val consumed = persistSyntheticToolResult(
                    conversationId = pending.conversationId,
                    toolCall = ToolCall(pending.toolCallId, pending.toolName, pending.arguments),
                    errorCode = "RESUME_VALIDATION_FAILED",
                    output = "Pending tool '${pending.toolName}' was not executed: $validationError",
                    plan = plan,
                    currentHistory = history,
                    toolNames = toolNames,
                    failureSignatures = failureSignatures,
                    failures = failures
                )
                plan = consumed.plan
                if (isCurrent(token)) {
                    _lastOutcome.value = agentPlanner.buildOutcome(plan, "", failures, aborted = true)
                    setStateIfCurrent(token, GenerationState.Failed(validationError))
                }
                return
            }
            if (!isCurrent(token)) return
            activeInferenceEngine = engine
            if (approved) {
                setStateIfCurrent(token, GenerationState.ExecutingTool(pending.toolName))
                val toolCall = ToolCall(pending.toolCallId, pending.toolName, pending.arguments)
                val result = try {
                    toolExecutor.execute(
                        toolName = pending.toolName,
                        arguments = pending.arguments,
                        confirmed = true,
                        context = ToolExecutionContext(pending.conversationId)
                    )
                } catch (e: CancellationException) {
                    withContext(NonCancellable) {
                        persistSyntheticToolResult(
                            conversationId = pending.conversationId,
                            toolCall = toolCall,
                            errorCode = "STOPPED",
                            output = "Generation stopped while '${pending.toolName}' was executing; its result is unknown and it was not recorded as a failure.",
                            plan = plan,
                            currentHistory = history,
                            toolNames = toolNames,
                            failureSignatures = failureSignatures,
                            failures = failures
                        )
                    }
                    throw e
                }
                val consumed = consumeToolResult(
                    conversationId = pending.conversationId,
                    toolCall = toolCall,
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
                val consumed = persistSyntheticToolResult(
                    conversationId = pending.conversationId,
                    toolCall = ToolCall(pending.toolCallId, pending.toolName, pending.arguments),
                    errorCode = "USER_DENIED",
                    output = "User denied permission to execute '${pending.toolName}'.",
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
                engine = engine!!,
                useExternal = useExternal,
                settings = effectiveSettings,
                localModel = localModel,
                availableTools = availableTools,
                toolNames = toolNames,
                initialHistory = history,
                initialPlan = plan,
                initialToolSteps = pending.toolStepCount,
                initialReflectionCount = pending.reflectionCount,
                failureSignatures = failureSignatures,
                failures = failures,
                generationTokenValue = token,
                originalUserText = pending.originalUserText.ifBlank { plan.objective }
            )
        } finally {
            clearEngineIfCurrent(token)
        }
    }

    fun stopGeneration() {
        var job: Job? = null
        var engine: InferenceEngine? = null
        var pending: PendingToolConfirmation? = null
        var stopToken = -1L
        var nothingToStop = false
        synchronized(stateLock) {
            job = activeJob
            engine = activeInferenceEngine
            pending = _pendingConfirmation.value
            _pendingConfirmation.value = null
            // Invalidate the running token so its finally cannot null a successor's engine.
            stopToken = generationToken.incrementAndGet()
            val currentState = _generationState.value
            // Nothing running and already terminal: keep the token claim
            // above, but do not flash (or latch into) Stopping / erase a
            // Failed state by publishing Idle from the stopper below.
            nothingToStop = job?.isActive != true && pending == null &&
                (currentState is GenerationState.Idle || currentState is GenerationState.Failed)
            if (!nothingToStop) {
                _generationState.value = GenerationState.Stopping
            }
        }
        if (nothingToStop) return
        // Job first, then engine (inside the stopper below); Idle only after join.
        job?.cancel()
        scope.launch {
            // Bounded: a native flow ignoring cancellation must not wedge
            // the service in Stopping forever (all sends would be rejected).
            withTimeoutOrNull(10_000) {
                if (engine != null) {
                    try {
                        engine.cancel()
                    } catch (e: CancellationException) {
                        // Engine-side cancellation is the goal; keep stopping.
                    } catch (e: Exception) {
                        // Best-effort engine cancel; job cancellation above is authoritative.
                    }
                }
                job?.join()
            }
            if (pending != null) {
                // Stop during confirmation: the loop already returned, so no
                // CancellationException path exists. Close the orphan explicitly.
                withContext(NonCancellable) {
                    val availableTools = toolRegistry.getAllDefinitions()
                        .filter { settingsRepository.isToolEnabled(it.name) }
                    val plan = pending.pendingPlan ?: agentPlanner.createPlan(
                        pending.originalUserText.ifBlank { "Approved tool action" },
                        availableTools.map { it.name }
                    )
                    persistSyntheticToolResult(
                        conversationId = pending.conversationId,
                        toolCall = ToolCall(pending.toolCallId, pending.toolName, pending.arguments),
                        errorCode = "STOPPED",
                        output = "Generation stopped while awaiting confirmation for '${pending.toolName}'; the tool was not executed.",
                        plan = plan,
                        currentHistory = pending.pendingHistory,
                        toolNames = availableTools.map { it.name }.toSet(),
                        failureSignatures = pending.failureSignatures.toMutableList(),
                        failures = pending.failures.toMutableList()
                    )
                }
            }
            if (isCurrent(stopToken)) {
                activeInferenceEngine = null
                _generationState.value = GenerationState.Idle
            }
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
