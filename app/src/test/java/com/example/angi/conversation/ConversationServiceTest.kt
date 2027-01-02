package com.example.angi.conversation

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.angi.data.db.ConversationRepository
import com.example.angi.data.models.ModelRepository
import com.example.angi.data.settings.InferenceSource
import com.example.angi.data.settings.SettingsRepository
import com.example.angi.domain.conversation.Conversation
import com.example.angi.domain.conversation.ConversationService
import com.example.angi.domain.conversation.GenerationState
import com.example.angi.domain.conversation.Message
import com.example.angi.domain.inference.GenerationEvent
import com.example.angi.domain.inference.GenerationRequest
import com.example.angi.domain.inference.InferenceEngine
import com.example.angi.domain.inference.RuntimeInfo
import com.example.angi.domain.models.ComputeUnit
import com.example.angi.domain.models.ModelDescriptor
import com.example.angi.domain.models.ModelFormat
import com.example.angi.domain.models.RuntimeType
import com.example.angi.domain.tools.AngiTool
import com.example.angi.domain.tools.ToolCall
import com.example.angi.domain.tools.ToolDefinition
import com.example.angi.domain.tools.ToolExecutionContext
import com.example.angi.domain.tools.ToolExecutor
import com.example.angi.domain.tools.ToolParameter
import com.example.angi.domain.tools.ToolRegistry
import com.example.angi.domain.tools.ToolResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/**
 * Focused ConversationService runtime tests: synchronous busy-guard claim,
 * stop ordering/token, step-limit and stop-during-confirmation orphan tool
 * results, and AwaitingConfirmation resume carrying failures/model validation.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ConversationServiceTest {

    private class FakeConversationRepository : ConversationRepository {
        private val lock = Any()
        private val saved = mutableListOf<Message>()
        fun messages(): List<Message> = synchronized(lock) { saved.toList() }
        override fun getConversations(): Flow<List<Conversation>> = flowOf(emptyList())
        override fun getMessages(conversationId: String): Flow<List<Message>> = flowOf(messages())
        override suspend fun getOrCreateCurrentConversation(): Conversation =
            Conversation("conv-1", "test", 0L, 0L)
        override suspend fun saveConversation(conversation: Conversation) = Unit
        override suspend fun saveMessage(message: Message) {
            synchronized(lock) { saved.add(message) }
        }
        override suspend fun deleteConversation(id: String) = Unit
    }

    private class FakeModelRepository : ModelRepository {
        @Volatile var available: Boolean = true
        val descriptor = ModelDescriptor(
            id = "m1", name = "Stub", family = "stub", format = ModelFormat.GGUF,
            runtime = RuntimeType.LLAMA_CPP, preferredCompute = ComputeUnit.CPU,
            modelPath = "/tmp/stub.gguf"
        )
        override fun getModels(): Flow<List<ModelDescriptor>> = flowOf(listOf(descriptor))
        override suspend fun getModelById(id: String): ModelDescriptor? =
            if (available && id == descriptor.id) descriptor else null
        override suspend fun registerModel(model: ModelDescriptor) = Unit
        override suspend fun updateModelCompute(id: String, computeUnit: ComputeUnit) = Unit
        override suspend fun updateModelLifecycleState(
            id: String,
            lifecycleState: com.example.angi.domain.models.ModelLifecycleState
        ) = Unit
        override suspend fun importModelFromUri(uri: Uri, displayName: String?): Result<ModelDescriptor> =
            Result.failure(IllegalStateException("stub"))
        override suspend fun deleteModel(id: String): Result<Unit> = Result.success(Unit)
        override suspend fun getActiveModel(): ModelDescriptor? = if (available) descriptor else null
        override suspend fun setActiveModel(id: String) = Unit
        override suspend fun clearActiveModel() = Unit
        override suspend fun initializeBundledOrPresetModels() = Unit
    }

    private class StubEngine : InferenceEngine {
        @Volatile var script: (Int) -> Flow<GenerationEvent> = {
            flow { emit(GenerationEvent.Token("ok")); emit(GenerationEvent.Completed) }
        }
        private val calls = AtomicInteger(0)
        val cancelCalls = AtomicInteger(0)
        override suspend fun loadModel(model: ModelDescriptor): Result<Unit> = Result.success(Unit)
        override fun generate(request: GenerationRequest): Flow<GenerationEvent> =
            script(calls.getAndIncrement())
        override suspend fun cancel() { cancelCalls.incrementAndGet() }
        override suspend fun unload() = Unit
        override fun runtimeInfo(): RuntimeInfo = RuntimeInfo(
            engineName = "stub", backend = "STUB", computeUnit = "CPU", isModelLoaded = true,
            loadedModelId = "m1", detectedChipset = "stub", isSnapdragonHexagonSupported = false,
            sdkVersion = "stub-1"
        )
    }

    private class StubTool(
        name: String,
        param: String,
        confirm: Boolean = false,
        private val success: Boolean = true,
        private val hang: Boolean = false,
        private val throwCancellation: Boolean = false
    ) : AngiTool {
        override val definition = ToolDefinition(
            name = name,
            description = "$name stub",
            parameters = mapOf(param to ToolParameter("string", param)),
            requiredParameters = listOf(param),
            requiresUserConfirmation = confirm
        )
        val executions = AtomicInteger(0)
        override suspend fun execute(arguments: Map<String, Any?>, context: ToolExecutionContext): ToolResult {
            executions.incrementAndGet()
            if (throwCancellation) throw CancellationException("stub tool cancellation")
            if (hang) delay(3_600_000L)
            return ToolResult(
                callId = definition.name, toolName = definition.name, isSuccess = success,
                output = if (success) "ok ${definition.name}" else "failed ${definition.name}",
                error = if (success) null else "STUB_ERROR"
            )
        }
    }

    private class Harness(
        val service: ConversationService,
        val repo: FakeConversationRepository,
        val models: FakeModelRepository,
        val engine: StubEngine
    )

    private fun harness(tools: List<StubTool>): Harness {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val settingsRepo = SettingsRepository(context)
        settingsRepo.updateSettings(
            settingsRepo.settings.value.copy(
                inferenceSource = InferenceSource.LOCAL,
                disabledToolNames = emptySet()
            )
        )
        val registry = ToolRegistry()
        tools.forEach { registry.register(it) }
        settingsRepo.toolRegistryProvider = { registry }
        val repo = FakeConversationRepository()
        val models = FakeModelRepository()
        val engine = StubEngine()
        val service = ConversationService(
            conversationRepository = repo,
            modelRepository = models,
            settingsRepository = settingsRepo,
            inferenceEngine = engine,
            toolRegistry = registry,
            toolExecutor = ToolExecutor(registry, settingsRepo),
            scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        )
        return Harness(service, repo, models, engine)
    }

    private fun awaitCondition(timeoutMs: Long = 10_000, cond: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return true
            Thread.sleep(10)
        }
        return cond()
    }

    private fun toolRequestFlow(call: ToolCall): Flow<GenerationEvent> = flow {
        emit(GenerationEvent.ToolRequest(call))
        emit(GenerationEvent.Completed)
    }

    private fun plainFlow(text: String): Flow<GenerationEvent> = flow {
        emit(GenerationEvent.Token(text))
        emit(GenerationEvent.Completed)
    }

    @Test
    fun `double send is rejected while busy, stop joins to idle, then send works again`() {
        val h = harness(emptyList())
        h.engine.script = {
            flow {
                emit(GenerationEvent.Token("hi"))
                delay(3_600_000L)
            }
        }
        assertTrue(h.service.sendUserMessage("conv-1", "hello", emptyList()))
        // Synchronous claim: rejected regardless of launch progress.
        assertFalse(h.service.sendUserMessage("conv-1", "second", emptyList()))
        assertTrue(awaitCondition { h.service.generationState.value is GenerationState.Generating })

        h.service.stopGeneration()
        assertTrue(awaitCondition { h.service.generationState.value is GenerationState.Idle })
        assertTrue("engine cancel must be called", h.engine.cancelCalls.get() >= 1)

        h.engine.script = { plainFlow("done") }
        assertTrue(h.service.sendUserMessage("conv-1", "again", emptyList()))
        assertTrue(awaitCondition { h.service.generationState.value is GenerationState.Idle })
        assertEquals(2, h.repo.messages().filterIsInstance<Message.User>().size)
    }

    @Test
    fun `step limit persists synthetic tool result answering the orphan tool call`() {
        val tool = StubTool("device_info", "item")
        val h = harness(listOf(tool))
        h.engine.script = { index ->
            toolRequestFlow(ToolCall("call-$index", "device_info", mapOf("item" to "x")))
        }
        assertTrue(h.service.sendUserMessage("conv-1", "loop forever", emptyList()))
        assertTrue(awaitCondition { h.service.generationState.value is GenerationState.Failed })

        val messages = h.repo.messages()
        val assistants = messages.filterIsInstance<Message.Assistant>().filter { it.toolCall != null }
        val tools = messages.filterIsInstance<Message.Tool>()
        assertEquals(ConversationService.MAX_TOOL_STEPS + 1, assistants.size)
        assertEquals(assistants.size, tools.size)
        assertEquals("STEP_LIMIT", tools.last().result.error)
        assertEquals(assistants.last().toolCall?.id, tools.last().result.callId)
    }

    @Test
    fun `confirmation carries prior failures and deny answers the tool call`() {
        val failing = StubTool("device_info", "item", success = false)
        val confirmTool = StubTool("open_url", "url", confirm = true)
        val h = harness(listOf(failing, confirmTool))
        h.engine.script = { index ->
            when (index) {
                0 -> toolRequestFlow(ToolCall("c0", "device_info", mapOf("item" to "x")))
                1 -> toolRequestFlow(ToolCall("c1", "open_url", mapOf("url" to "https://example.com")))
                else -> plainFlow("reported honestly")
            }
        }
        assertTrue(h.service.sendUserMessage("conv-1", "please do the thing", emptyList()))
        assertTrue(awaitCondition {
            h.service.generationState.value is GenerationState.AwaitingConfirmation &&
                h.service.pendingConfirmation.value != null
        })
        val pending = h.service.pendingConfirmation.value
        assertNotNull(pending)
        assertTrue("failures must be carried into pending", pending!!.failures.any { it.contains("device_info") })
        assertEquals("please do the thing", pending.originalUserText)
        assertEquals(0, pending.reflectionCount)
        assertEquals("m1", pending.localModelId)

        h.service.denyPendingTool()
        assertTrue(awaitCondition { h.service.generationState.value is GenerationState.Idle })
        assertEquals(0, confirmTool.executions.get())
        val tools = h.repo.messages().filterIsInstance<Message.Tool>()
        assertTrue(tools.any { it.result.error == "USER_DENIED" && it.result.callId == "c1" })
        val outcome = h.service.lastOutcome.value
        assertNotNull(outcome)
        assertTrue("carried failure must survive into outcome", outcome!!.failures.any { it.contains("device_info") })
    }

    @Test
    fun `approve after model disappears fails truthfully and answers the tool call`() {
        val confirmTool = StubTool("open_url", "url", confirm = true)
        val h = harness(listOf(confirmTool))
        h.engine.script = { index ->
            if (index == 0) {
                toolRequestFlow(ToolCall("c0", "open_url", mapOf("url" to "https://example.com")))
            } else plainFlow("should not run")
        }
        assertTrue(h.service.sendUserMessage("conv-1", "open it", emptyList()))
        assertTrue(awaitCondition {
            h.service.generationState.value is GenerationState.AwaitingConfirmation &&
                h.service.pendingConfirmation.value != null
        })
        h.models.available = false
        h.service.confirmPendingTool()
        assertTrue(awaitCondition { h.service.generationState.value is GenerationState.Failed })
        assertEquals(0, confirmTool.executions.get())
        val tools = h.repo.messages().filterIsInstance<Message.Tool>()
        assertTrue(tools.any { it.result.error == "RESUME_VALIDATION_FAILED" && it.result.callId == "c0" })
    }

    @Test
    fun `stop during confirmation persists synthetic stopped result`() {
        val confirmTool = StubTool("open_url", "url", confirm = true)
        val h = harness(listOf(confirmTool))
        h.engine.script = { index ->
            if (index == 0) {
                toolRequestFlow(ToolCall("c0", "open_url", mapOf("url" to "https://example.com")))
            } else plainFlow("should not run")
        }
        assertTrue(h.service.sendUserMessage("conv-1", "open it", emptyList()))
        assertTrue(awaitCondition {
            h.service.generationState.value is GenerationState.AwaitingConfirmation &&
                h.service.pendingConfirmation.value != null
        })
        h.service.stopGeneration()
        assertTrue(awaitCondition { h.service.generationState.value is GenerationState.Idle })
        assertEquals(null, h.service.pendingConfirmation.value)
        assertEquals(0, confirmTool.executions.get())
        val tools = h.repo.messages().filterIsInstance<Message.Tool>()
        assertTrue(tools.any { it.result.error == "STOPPED" && it.result.callId == "c0" })
    }

    @Test
    fun `stop during tool execution leaves a tool message after the assistant call`() {
        // NOTE: a Tool message is asserted, not a specific error code: until the
        // ToolExecutor CancellationException fix (owned by another agent) lands,
        // the executor may convert cancellation into a failure result itself.
        // After that fix, ConversationService persists its STOPPED synthetic.
        val tool = StubTool("device_info", "item", hang = true)
        val h = harness(listOf(tool))
        h.engine.script = { index ->
            if (index == 0) toolRequestFlow(ToolCall("c0", "device_info", mapOf("item" to "x")))
            else plainFlow("done")
        }
        assertTrue(h.service.sendUserMessage("conv-1", "run it", emptyList()))
        assertTrue(awaitCondition { h.service.generationState.value is GenerationState.ExecutingTool })
        h.service.stopGeneration()
        assertTrue(awaitCondition { h.service.generationState.value is GenerationState.Idle })
        val messages = h.repo.messages()
        val assistant = messages.filterIsInstance<Message.Assistant>().first { it.toolCall?.id == "c0" }
        val toolIndex = messages.indexOfFirst {
            it is Message.Tool && it.result.callId == assistant.toolCall?.id
        }
        assertTrue("tool message must follow the assistant call", toolIndex > messages.indexOf(assistant))
    }

    @Test
    fun `engine runtime exception ends in Failed not stuck busy and next send runs`() {
        val h = harness(emptyList())
        h.engine.script = {
            flow { throw RuntimeException("engine boom") }
        }
        assertTrue(h.service.sendUserMessage("conv-1", "hello", emptyList()))
        assertTrue(awaitCondition { h.service.generationState.value is GenerationState.Failed })
        val failed = h.service.generationState.value as GenerationState.Failed
        assertTrue("failed state must carry the error", failed.error.contains("engine boom"))

        // Regression: the failed run must not latch busy or deaden the scope.
        h.engine.script = { plainFlow("recovered") }
        assertTrue(h.service.sendUserMessage("conv-1", "again", emptyList()))
        assertTrue(awaitCondition {
            h.repo.messages().filterIsInstance<Message.Assistant>().any { it.text == "recovered" }
        })
        assertTrue(awaitCondition { h.service.generationState.value is GenerationState.Idle })
        assertEquals(2, h.repo.messages().filterIsInstance<Message.User>().size)
    }

    @Test
    fun `token-current tool cancellation ends non-busy and next send runs`() {
        val tool = StubTool("device_info", "item", throwCancellation = true)
        val h = harness(listOf(tool))
        h.engine.script = { index ->
            if (index == 0) toolRequestFlow(ToolCall("c0", "device_info", mapOf("item" to "x")))
            else plainFlow("recovered")
        }
        assertTrue(h.service.sendUserMessage("conv-1", "run it", emptyList()))
        // The CancellationException escapes tool execution (after the STOPPED
        // synthetic answers the orphan call); the launch must still publish a
        // terminal state instead of latching ExecutingTool.
        assertTrue(awaitCondition { h.service.generationState.value is GenerationState.Idle })
        val tools = h.repo.messages().filterIsInstance<Message.Tool>()
        assertTrue(tools.any { it.result.error == "STOPPED" && it.result.callId == "c0" })

        assertTrue(h.service.sendUserMessage("conv-1", "again", emptyList()))
        assertTrue(awaitCondition {
            h.repo.messages().filterIsInstance<Message.Assistant>().any { it.text == "recovered" }
        })
        assertTrue(awaitCondition { h.service.generationState.value is GenerationState.Idle })
    }

    @Test
    fun `stop from idle or failed does not publish stopping`() {
        val h = harness(emptyList())
        assertEquals(GenerationState.Idle, h.service.generationState.value)
        h.service.stopGeneration()
        assertEquals(GenerationState.Idle, h.service.generationState.value)

        h.engine.script = {
            flow { throw RuntimeException("engine boom") }
        }
        assertTrue(h.service.sendUserMessage("conv-1", "hello", emptyList()))
        assertTrue(awaitCondition { h.service.generationState.value is GenerationState.Failed })
        // Failed is published from the catch just before that job unwinds; let
        // it finish so the job is observably no longer active.
        Thread.sleep(100)
        h.service.stopGeneration()
        assertTrue(
            "failed state must be preserved, not flashed through Stopping",
            h.service.generationState.value is GenerationState.Failed
        )
    }
}
