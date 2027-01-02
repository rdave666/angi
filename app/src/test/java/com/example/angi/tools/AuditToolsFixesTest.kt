package com.example.angi.tools

import androidx.test.core.app.ApplicationProvider
import com.example.angi.api.OpenAiHttpServer
import com.example.angi.domain.context.ContextBudget
import com.example.angi.domain.context.ContextManager
import com.example.angi.domain.conversation.Message
import com.example.angi.domain.conversation.StandardPromptBuilder
import com.example.angi.domain.inference.GenerationEvent
import com.example.angi.domain.inference.GenerationRequest
import com.example.angi.domain.inference.InferenceEngine
import com.example.angi.domain.inference.RuntimeInfo
import com.example.angi.domain.inference.RuntimeState
import com.example.angi.domain.models.ComputeUnit
import com.example.angi.domain.models.ModelDescriptor
import com.example.angi.domain.models.ModelFormat
import com.example.angi.domain.models.RuntimeType
import com.example.angi.domain.tools.AngiTool
import com.example.angi.domain.tools.CapabilityPolicy
import com.example.angi.domain.tools.ToolCall
import com.example.angi.domain.tools.ToolDefinition
import com.example.angi.domain.tools.ToolExecutionContext
import com.example.angi.domain.tools.ToolExecutor
import com.example.angi.domain.tools.ToolParameter
import com.example.angi.domain.tools.ToolRegistry
import com.example.angi.domain.tools.ToolResult
import com.example.angi.domain.tools.validateToolArguments
import com.example.angi.data.settings.SettingsRepository
import com.example.angi.runtime.openai.OpenAiCompatibleInferenceEngine
import com.example.angi.runtime.openai.StreamedToolCallBuilder
import com.example.angi.tools.extensible.CustomToolKind
import com.example.angi.tools.extensible.CustomToolRepository
import com.example.angi.tools.extensible.CustomToolSpec
import com.example.angi.tools.extensible.DynamicToolProvider
import com.example.angi.tools.impl.WebFetchTool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class AuditToolsFixesTest {

    private class StubPolicy(
        private val enabled: Boolean = true,
        private val promptFree: Boolean = true
    ) : CapabilityPolicy {
        override fun isToolEnabled(toolName: String): Boolean = enabled
        override fun canExecuteWithoutPrompt(toolName: String): Boolean = promptFree
        override fun setToolEnabled(toolName: String, enabled: Boolean) = Unit
    }

    private class StubTool(
        override val definition: ToolDefinition,
        private val behavior: suspend () -> Unit = {}
    ) : AngiTool {
        override suspend fun execute(arguments: Map<String, Any?>): ToolResult {
            behavior()
            return ToolResult(definition.name, definition.name, true, "ok")
        }
    }

    private fun def(
        name: String = "echo_tool",
        params: Map<String, ToolParameter> = mapOf("text" to ToolParameter("string", "Text")),
        required: List<String> = listOf("text")
    ) = ToolDefinition(name, "desc", params, required)

    // ---- ToolExecutor: callId stamping + cancellation ----

    @Test
    fun executorStampsCallerCallIdOnEveryReturnPath() = runBlocking {
        val registry = ToolRegistry()
        registry.register(StubTool(def()))
        val executor = ToolExecutor(registry, StubPolicy())

        val ok = executor.execute("echo_tool", mapOf("text" to "hi"), callId = "call-42")
        assertEquals("call-42", ok.callId)
        assertTrue(ok.isSuccess)

        val missing = executor.execute("missing_tool", emptyMap(), callId = "call-42")
        assertEquals("call-42", missing.callId)
        assertEquals("TOOL_NOT_FOUND", missing.error)

        val invalid = executor.execute("echo_tool", emptyMap(), callId = "call-42")
        assertEquals("call-42", invalid.callId)
        assertEquals("INVALID_ARGUMENTS", invalid.error)

        val disabled = ToolExecutor(registry, StubPolicy(enabled = false))
            .execute("echo_tool", mapOf("text" to "hi"), callId = "call-42")
        assertEquals("call-42", disabled.callId)
        assertEquals("TOOL_DISABLED", disabled.error)

        val needsConfirm = registry.apply {
            register(StubTool(def(name = "confirm_tool").copy(requiresUserConfirmation = true)))
        }
        val confirm = executor.execute("confirm_tool", mapOf("text" to "hi"), callId = "call-42")
        assertEquals("call-42", confirm.callId)
        assertEquals("CONFIRMATION_REQUIRED", confirm.error)

        // Default (no caller id) keeps legacy toolName stamp.
        val legacy = executor.execute("echo_tool", mapOf("text" to "hi"))
        assertEquals("echo_tool", legacy.callId)
    }

    @Test
    fun executorPropagatesCancellationInsteadOfSwallowingToResult(): Unit = runBlocking {
        val registry = ToolRegistry()
        registry.register(StubTool(def()) { throw CancellationException("stop") })
        val executor = ToolExecutor(registry, StubPolicy())
        assertThrows(CancellationException::class.java) {
            runBlocking { executor.execute("echo_tool", mapOf("text" to "hi"), callId = "c1") }
        }
    }

    // ---- Argument validation ----

    @Test
    fun stringParamRejectsMapCoercionAndCompositeCapsAreEnforced() {
        val stringDef = def()
        val mapValue = validateToolArguments(stringDef, mapOf("text" to mapOf("a" to "b")))
        assertFalse(mapValue.isValid)

        val scalar = validateToolArguments(stringDef, mapOf("text" to 42))
        assertTrue(scalar.isValid)
        assertEquals("42", scalar.sanitizedArguments["text"])

        val objectDef = def(
            params = mapOf("payload" to ToolParameter("object", "Payload")),
            required = listOf("payload")
        )
        val small = mapOf("n" to 3, "flag" to true, "nested" to mapOf("list" to listOf(1, 2)))
        val ok = validateToolArguments(objectDef, mapOf("payload" to small))
        assertTrue(ok.sanitizedArguments["payload"] == small)

        val huge = mapOf("items" to List(2_000) { "x$it".repeat(10) })
        assertFalse(validateToolArguments(objectDef, mapOf("payload" to huge)).isValid)

        // Deeply nested structures beyond the depth cap are rejected.
        var deep: Any = "leaf"
        repeat(12) { deep = mapOf("d" to deep) }
        assertFalse(validateToolArguments(objectDef, mapOf("payload" to deep)).isValid)
    }

    // ---- PromptBuilder JSON serialization ----

    @Test
    fun promptBuilderSerializesToolArgsAsRealJsonPreservingTypes() {
        val model = ModelDescriptor(
            id = "m1", name = "M", family = "Qwen", format = ModelFormat.GGUF,
            runtime = RuntimeType.LLAMA_CPP, preferredCompute = ComputeUnit.CPU,
            contextLength = 2048, modelPath = "/tmp/m.gguf", tokenizerPath = "",
            fileSizeBytes = 1, isBundled = false, description = ""
        )
        val args = mapOf<String, Any?>(
            "text" to "say \"hi\"\nbye",
            "count" to 42,
            "ratio" to 1.5,
            "flag" to true,
            "nothing" to null,
            "nested" to mapOf("list" to listOf(1, "two", false))
        )
        val messages = listOf(
            Message.Assistant("a1", "conv", 0L, "", toolCall = ToolCall("c1", "echo_tool", args))
        )
        val prompt = StandardPromptBuilder().build(messages, emptyList(), model, null)
        val start = prompt.indexOf("```tool_code\n") + "```tool_code\n".length
        val block = prompt.substring(start, prompt.indexOf("\n```", start))
        val parsed = JSONObject(block)
        assertEquals("echo_tool", parsed.getString("tool"))
        val a = parsed.getJSONObject("arguments")
        assertEquals("say \"hi\"\nbye", a.getString("text"))
        assertEquals(42, a.getInt("count"))
        assertEquals(1.5, a.getDouble("ratio"), 0.0001)
        assertTrue(a.getBoolean("flag"))
        assertTrue(a.isNull("nothing"))
        assertEquals("two", a.getJSONObject("nested").getJSONArray("list").getString(1))
        assertFalse(a.getJSONObject("nested").getJSONArray("list").getBoolean(2))
    }

    // ---- ContextManager pair protection ----

    @Test
    fun contextManagerNeverSplitsAssistantFromCriticalToolResult() = runBlocking {
        val manager = ContextManager(
            ContextBudget(maxTokens = 200, reserveForGeneration = 100, recentMessageFloor = 1)
        )
        val call = ToolCall("c1", "linux_exec", mapOf("command" to "echo hi"))
        val messages = listOf(
            Message.User("u0", "conv", 0L, "hi"),
            Message.Assistant("a1", "conv", 0L, "calling tool", toolCall = call),
            Message.Tool(
                "t1", "conv", 0L,
                ToolResult("c1", "linux_exec", false, "failure: " + "x".repeat(200), "EXIT_1")
            ),
            Message.User("u2", "conv", 0L, "y".repeat(400)),
            Message.User("u3", "conv", 0L, "final question")
        )
        val result = manager.prepare(messages, "", emptyList())
        assertTrue(result.messages.any { it.id == "a1" })
        assertTrue(result.messages.any { it.id == "t1" })
        assertFalse(result.messages.any { it.id == "u2" })
        assertTrue(result.messages.any { it.id == "u3" })
    }

    // ---- OpenAiCompatible streamed fragments / malformed args / schema ----

    @Test
    fun streamedToolCallFragmentsAppendAndMalformedArgsRecoverToEmpty() {
        val builder = StreamedToolCallBuilder()
        builder.absorb(JSONObject("""{"id":"call_","index":0,"function":{"name":"echo_","arguments":"{\"text\":"}}"""))
        builder.absorb(JSONObject("""{"id":"abc","index":0,"function":{"name":"tool","arguments":" \"hi\"}"}}"""))
        val call = builder.toToolCall()!!
        assertEquals("call_abc", call.id)
        assertEquals("echo_tool", call.name)
        assertEquals("hi", call.arguments["text"])

        val malformed = StreamedToolCallBuilder()
        malformed.absorb(JSONObject("""{"id":"c9","function":{"name":"echo_tool","arguments":"{not json"}}"""))
        val recovered = malformed.toToolCall()!!
        assertEquals("c9", recovered.id)
        assertTrue(recovered.arguments.isEmpty())
        // ...so executor validation turns it into INVALID_ARGUMENTS recovery.
        val validation = validateToolArguments(def(), recovered.arguments)
        assertFalse(validation.isValid)

        assertEquals("object", OpenAiCompatibleInferenceEngine.openAiTypeForType("object"))
        assertEquals("array", OpenAiCompatibleInferenceEngine.openAiTypeForType("array"))
    }

    @Test
    fun arrayToolParameterSerializesItemsSchemaInCompleteDefinition() {
        val engine = OpenAiCompatibleInferenceEngine(
            SettingsRepository(ApplicationProvider.getApplicationContext())
        )
        val json = engine.toolDefinitionToJson(
            def(
                params = mapOf(
                    "tags" to ToolParameter("array", "Tags"),
                    "text" to ToolParameter("string", "Text")
                ),
                required = listOf("tags")
            )
        )
        val properties = json.getJSONObject("function")
            .getJSONObject("parameters")
            .getJSONObject("properties")
        val tags = properties.getJSONObject("tags")
        assertEquals("array", tags.getString("type"))
        assertEquals("string", tags.getJSONObject("items").getString("type"))
        assertFalse(properties.getJSONObject("text").has("items"))
    }

    // ---- DynamicToolProvider shell bridge cancellation ----

    @Test
    fun dynamicShellBridgeCancellationPropagates(): Unit = runBlocking {
        val root = File(System.getProperty("java.io.tmpdir"), "angi-audit-${System.nanoTime()}")
        root.mkdirs()
        val spec = CustomToolSpec(
            name = "shell_tool", description = "shell",
            kind = CustomToolKind.SHELL_TEMPLATE,
            parameters = mapOf("cmd" to ToolParameter("string", "Cmd")),
            requiredParameters = listOf("cmd"),
            commandTemplate = "echo {cmd}",
            requiresUserConfirmation = true
        )
        val provider = DynamicToolProvider(
            CustomToolRepository(File(root, "tools.json")),
            shellBridge = { _, _ -> throw CancellationException("stop") }
        )
        val registry = ToolRegistry()
        provider.syncSkillInto(registry, "s1", listOf(spec))
        val tool = registry.getTool("shell_tool")!!
        assertThrows(CancellationException::class.java) {
            runBlocking { tool.execute(mapOf("cmd" to "hi"), ToolExecutionContext("conv")) }
        }
        root.deleteRecursively()
    }

    // ---- WebFetch blocking call cancellation ----

    @Test
    fun webFetchCancellationCancelsBlockingCallAndPropagates(): Unit = runBlocking {
        val server = ServerSocket(0)
        val port = server.localPort
        val worker = thread {
            try {
                val socket = server.accept()
                Thread.sleep(5_000)
                socket.close()
            } catch (_: Exception) {
            } finally {
                runCatching { server.close() }
            }
        }
        try {
            val deferred = async {
                WebFetchTool().execute(mapOf("url" to "http://127.0.0.1:$port/slow"))
            }
            delay(300)
            deferred.cancel()
            assertThrows(CancellationException::class.java) {
                runBlocking { deferred.await() }
            }
        } finally {
            worker.interrupt()
            runCatching { server.close() }
        }
    }

    // ---- OpenAiHttpServer tool_calls surfacing ----

    private class ToolEmittingEngine : InferenceEngine {
        private var loaded: ModelDescriptor? = null
        override suspend fun loadModel(model: ModelDescriptor): Result<Unit> {
            loaded = model
            return Result.success(Unit)
        }
        override fun generate(request: GenerationRequest): Flow<GenerationEvent> = flowOf(
            GenerationEvent.ToolRequest(
                ToolCall("call_9", "echo_tool", mapOf("text" to "hi", "count" to 2))
            ),
            GenerationEvent.Completed
        )
        override suspend fun cancel() = Unit
        override suspend fun unload() {
            loaded = null
        }
        override suspend fun unloadModel(): Result<Unit> {
            loaded = null
            return Result.success(Unit)
        }
        override suspend fun applyChatTemplate(
            messages: List<Message>,
            availableTools: List<com.example.angi.domain.tools.ToolDefinition>,
            systemInstruction: String?
        ): Result<String> = Result.success("prompt")
        override fun runtimeInfo(): RuntimeInfo = RuntimeInfo(
            engineName = "stub", backend = "STUB", computeUnit = "CPU",
            isModelLoaded = loaded != null, loadedModelId = loaded?.id,
            detectedChipset = "stub", isSnapdragonHexagonSupported = false,
            sdkVersion = "1", isSdkInitialized = true,
            runtimeState = if (loaded != null) RuntimeState.MODEL_LOADED else RuntimeState.READY,
            lastError = null
        )
    }

    @Test
    fun localServerSurfacesToolRequestAsToolCallsAndFinishReason() {
        val engine = ToolEmittingEngine()
        val model = ModelDescriptor(
            id = "m1", name = "M", family = "Qwen", format = ModelFormat.GGUF,
            runtime = RuntimeType.LLAMA_CPP, preferredCompute = ComputeUnit.CPU,
            contextLength = 2048, modelPath = "/tmp/m.gguf", tokenizerPath = "",
            fileSizeBytes = 1, isBundled = false, description = ""
        )
        runBlocking { engine.loadModel(model) }
        val server = OpenAiHttpServer(host = "127.0.0.1", port = 0, inferenceEngine = engine)
        val port = server.start()
        try {
            // Non-streaming
            val conn = URL("http://127.0.0.1:$port/v1/chat/completions").openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.outputStream.use {
                it.write("""{"model":"m1","messages":[{"role":"user","content":"hi"}]}""".toByteArray())
            }
            assertEquals(200, conn.responseCode)
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            val choice = JSONObject(body).getJSONArray("choices").getJSONObject(0)
            assertEquals("tool_calls", choice.getString("finish_reason"))
            val toolCalls = choice.getJSONObject("message").getJSONArray("tool_calls")
            assertEquals(1, toolCalls.length())
            val fn = toolCalls.getJSONObject(0).getJSONObject("function")
            assertEquals("echo_tool", fn.getString("name"))
            assertEquals("hi", JSONObject(fn.getString("arguments")).getString("text"))
            assertEquals("call_9", toolCalls.getJSONObject(0).getString("id"))

            // Streaming. The server legitimately answers 429 while the previous
            // request is still finishing teardown (busy gate), so a sequential
            // client waits out that window instead of asserting on the first try.
            var streamed: String? = null
            var lastCode = -1
            for (attempt in 0 until 100) {
                val conn2 = URL("http://127.0.0.1:$port/v1/chat/completions").openConnection() as HttpURLConnection
                conn2.requestMethod = "POST"
                conn2.doOutput = true
                conn2.setRequestProperty("Content-Type", "application/json")
                conn2.outputStream.use {
                    it.write("""{"model":"m1","stream":true,"messages":[{"role":"user","content":"hi"}]}""".toByteArray())
                }
                lastCode = conn2.responseCode
                if (lastCode == 200) {
                    streamed = conn2.inputStream.bufferedReader().use { it.readText() }
                    conn2.disconnect()
                    break
                }
                conn2.disconnect()
                Thread.sleep(50)
            }
            assertEquals("streaming request never succeeded (last code $lastCode)", 200, lastCode)
            val streamedBody = streamed!!
            assertTrue(streamedBody.contains("\"tool_calls\""))
            assertTrue(streamedBody.contains("\"finish_reason\":\"tool_calls\""))
        } finally {
            server.stop()
        }
    }
}
