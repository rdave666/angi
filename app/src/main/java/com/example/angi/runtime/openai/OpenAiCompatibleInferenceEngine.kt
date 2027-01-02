package com.example.angi.runtime.openai

import android.util.Log
import com.example.angi.data.settings.SettingsRepository
import com.example.angi.domain.conversation.Message
import com.example.angi.domain.inference.GenerationEvent
import com.example.angi.domain.inference.GenerationMetrics
import com.example.angi.domain.inference.GenerationRequest
import com.example.angi.domain.inference.InferenceEngine
import com.example.angi.domain.inference.RuntimeInfo
import com.example.angi.domain.inference.RuntimeState
import com.example.angi.domain.models.ModelDescriptor
import com.example.angi.domain.tools.ToolCall
import com.example.angi.domain.tools.ToolDefinition
import com.example.angi.domain.tools.ToolParameter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.UUID
import java.util.concurrent.TimeUnit

class OpenAiCompatibleInferenceEngine(
    private val settingsRepository: SettingsRepository,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()
) : InferenceEngine {

    @Volatile
    private var activeCall: Call? = null

    suspend fun listModels(): Result<List<String>> = withContext(Dispatchers.IO) {
        val settings = settingsRepository.settings.value
        runCatching {
            val baseUrl = normalizeBaseUrl(settings.externalApiBaseUrl)
            require(settings.externalApiKey.isNotBlank()) { "API key is required" }

            val request = Request.Builder()
                .url("$baseUrl/models")
                .header("Authorization", "Bearer ${settings.externalApiKey}")
                .header("Accept", "application/json")
                .get()
                .build()

            val call = client.newCall(request)
            currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                if (cause != null) call.cancel()
            }
            call.execute().use { response ->
                val responseText = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw IllegalStateException(
                        "Model discovery failed: HTTP ${response.code}${responseText.takeIf { it.isNotBlank() }?.let { ": ${it.take(300)}" }.orEmpty()}"
                    )
                }
                parseModelIds(responseText).also {
                    require(it.isNotEmpty()) { "Endpoint returned no models" }
                }
            }
        }.also { result ->
            (result.exceptionOrNull() as? CancellationException)?.let { throw it }
            if (result.exceptionOrNull() is java.io.IOException && currentCoroutineContext()[Job]?.isCancelled == true) {
                throw CancellationException("Model discovery cancelled")
            }
        }
    }

    override suspend fun loadModel(model: ModelDescriptor): Result<Unit> = Result.success(Unit)

    override fun generate(request: GenerationRequest): Flow<GenerationEvent> = channelFlow {
        val settings = settingsRepository.settings.value
        val modelId = settings.externalModelId.trim()
        val startTime = System.currentTimeMillis()

        val baseUrl = runCatching { normalizeBaseUrl(settings.externalApiBaseUrl) }.getOrElse { error ->
            send(GenerationEvent.Error(error, "External provider URL is invalid: ${error.message}"))
            return@channelFlow
        }

        if (settings.externalApiKey.isBlank()) {
            val error = IllegalStateException("External provider API key is missing")
            send(GenerationEvent.Error(error, error.message ?: "External provider API key is missing"))
            return@channelFlow
        }
        if (modelId.isBlank()) {
            val error = IllegalStateException("No external model selected")
            send(GenerationEvent.Error(error, error.message ?: "No external model selected"))
            return@channelFlow
        }

        val payload = buildChatPayload(request, modelId)
        val httpRequest = Request.Builder()
            .url("$baseUrl/chat/completions")
            .header("Authorization", "Bearer ${settings.externalApiKey}")
            .header("Accept", "text/event-stream, application/json")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val call = client.newCall(httpRequest)
        activeCall = call
        currentCoroutineContext()[Job]?.invokeOnCompletion {
            if (it != null) call.cancel()
        }

        var emittedCompletion = false
        // Per-index accumulation: providers stream parallel tool calls as
        // interleaved fragments keyed by `index`. ConversationService currently
        // executes a single ToolRequest per generation, so only the first
        // (lowest-index) call is emitted; extras are recorded truthfully below.
        // Follow-up (runtime agent): loop over List<ToolCall> here.
        val streamedToolCalls = sortedMapOf<Int, StreamedToolCallBuilder>()

        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    val responseText = response.body?.string().orEmpty()
                    val error = IllegalStateException(
                        "External provider returned HTTP ${response.code}${responseText.takeIf { it.isNotBlank() }?.let { ": ${it.take(500)}" }.orEmpty()}"
                    )
                    send(GenerationEvent.Error(error, error.message ?: "External provider request failed"))
                    return@use
                }

                val body = response.body
                if (body == null) {
                    val error = IllegalStateException("External provider returned an empty response")
                    send(GenerationEvent.Error(error, error.message ?: "External provider returned an empty response"))
                    return@use
                }

                val contentType = response.header("Content-Type").orEmpty()
                if (contentType.contains("text/event-stream", ignoreCase = true)) {
                    val source = body.source()
                    while (true) {
                        val line = source.readUtf8Line() ?: break
                        if (!line.startsWith("data:")) continue
                        val data = line.removePrefix("data:").trim()
                        if (data.isBlank()) continue
                        if (data == "[DONE]") {
                            emittedCompletion = true
                            break
                        }

                        val chunk = runCatching { JSONObject(data) }.getOrNull() ?: continue
                        val choices = chunk.optJSONArray("choices") ?: continue
                        if (choices.length() == 0) continue
                        val choice = choices.optJSONObject(0) ?: continue
                        val delta = choice.optJSONObject("delta") ?: continue

                        val content = delta.optString("content", "")
                        if (content.isNotEmpty()) {
                            send(GenerationEvent.Token(content))
                        }

                        val toolCalls = delta.optJSONArray("tool_calls")
                        if (toolCalls != null) {
                            for (position in 0 until toolCalls.length()) {
                                val streamedCall = toolCalls.optJSONObject(position) ?: continue
                                val index = if (streamedCall.has("index")) streamedCall.optInt("index", position) else position
                                streamedToolCalls.getOrPut(index) { StreamedToolCallBuilder() }.absorb(streamedCall)
                            }
                        }
                    }
                } else {
                    val json = JSONObject(body.string())
                    val choices = json.optJSONArray("choices")
                    val choice = choices?.optJSONObject(0)
                    val message = choice?.optJSONObject("message")
                    val content = message?.optString("content", "").orEmpty()
                    if (content.isNotEmpty()) {
                        send(GenerationEvent.Token(content))
                    }

                    val toolCalls = message?.optJSONArray("tool_calls")
                    if (toolCalls != null) {
                        for (position in 0 until toolCalls.length()) {
                            val call = toolCalls.optJSONObject(position) ?: continue
                            streamedToolCalls.getOrPut(position) { StreamedToolCallBuilder() }.absorb(call)
                        }
                    }
                    emittedCompletion = true
                }

                val toolCalls = streamedToolCalls.values.mapNotNull { it.toToolCall() }
                if (toolCalls.isNotEmpty()) {
                    send(GenerationEvent.ToolRequest(toolCalls.first()))
                    if (toolCalls.size > 1) {
                        // Truthful record: extras are dropped, not silently executed
                        // or merged. Full parallel execution is ConversationService's
                        // follow-up (GenerationEvent.ToolRequest carries one call).
                        Log.w(
                            "OpenAiCompatible",
                            "Dropped ${toolCalls.size - 1} extra parallel tool call(s) beyond first " +
                                "'${toolCalls.first().name}': ${toolCalls.drop(1).joinToString { it.name }}"
                        )
                    }
                }
                val hasToolCall = toolCalls.isNotEmpty()

                val totalMs = (System.currentTimeMillis() - startTime).toDouble()
                send(
                    GenerationEvent.Metrics(
                        GenerationMetrics(
                            totalTimeMs = totalMs,
                            backend = "OPENAI_COMPATIBLE",
                            computeUnit = "REMOTE",
                            stopReason = if (hasToolCall) "tool_calls" else "stop"
                        )
                    )
                )
                if (emittedCompletion || hasToolCall) {
                    send(GenerationEvent.Completed)
                }
            }
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            if (call.isCanceled()) {
                // Our own cancellation, not a provider failure.
                throw CancellationException("External provider call cancelled").apply { initCause(t) }
            }
            send(GenerationEvent.Error(t, "External provider error: ${t.localizedMessage ?: t.javaClass.simpleName}"))
        } finally {
            if (activeCall === call) activeCall = null
        }
    }.flowOn(Dispatchers.IO)

    override suspend fun cancel() {
        activeCall?.cancel()
    }

    override suspend fun unload() {
        cancel()
    }

    override fun runtimeInfo(): RuntimeInfo {
        val settings = settingsRepository.settings.value
        val configured = settings.externalApiBaseUrl.isNotBlank() &&
            settings.externalApiKey.isNotBlank() &&
            settings.externalModelId.isNotBlank()

        return RuntimeInfo(
            engineName = "External OpenAI-Compatible Provider",
            backend = "OPENAI_COMPATIBLE",
            computeUnit = "REMOTE",
            isModelLoaded = configured,
            loadedModelId = settings.externalModelId.takeIf { it.isNotBlank() },
            detectedChipset = "Remote endpoint",
            isSnapdragonHexagonSupported = false,
            sdkVersion = "OpenAI-compatible v1",
            isSdkInitialized = settings.externalApiBaseUrl.isNotBlank() && settings.externalApiKey.isNotBlank(),
            runtimeState = if (configured) RuntimeState.MODEL_LOADED else RuntimeState.READY,
            lastError = null
        )
    }

    override suspend fun applyChatTemplate(
        messages: List<Message>,
        availableTools: List<ToolDefinition>,
        systemInstruction: String?
    ): Result<String> = Result.success("")

    private fun buildChatPayload(request: GenerationRequest, modelId: String): JSONObject {
        val payload = JSONObject()
            .put("model", modelId)
            .put("stream", true)
            .put("temperature", request.temperature)
            .put("top_p", request.topP)
            .put("max_tokens", request.maxTokens)

        val messagesJson = JSONArray()
        val context = request.chatContext
        if (context == null) {
            request.systemPrompt?.takeIf { it.isNotBlank() }?.let {
                messagesJson.put(JSONObject().put("role", "system").put("content", it))
            }
            messagesJson.put(JSONObject().put("role", "user").put("content", request.prompt))
        } else {
            context.systemInstruction?.takeIf { it.isNotBlank() }?.let {
                messagesJson.put(JSONObject().put("role", "system").put("content", it))
            }
            context.messages.forEach { message ->
                when (message) {
                    is Message.User -> {
                        messagesJson.put(JSONObject().put("role", "user").put("content", message.text))
                    }
                    is Message.Assistant -> {
                        val obj = JSONObject().put("role", "assistant")
                        if (message.text.isNotBlank()) {
                            obj.put("content", message.text)
                        } else {
                            obj.put("content", JSONObject.NULL)
                        }
                        message.toolCall?.let { call ->
                            obj.put(
                                "tool_calls",
                                JSONArray().put(
                                    JSONObject()
                                        .put("id", call.id)
                                        .put("type", "function")
                                        .put(
                                            "function",
                                            JSONObject()
                                                .put("name", call.name)
                                                .put("arguments", mapToJson(call.arguments).toString())
                                        )
                                )
                            )
                        }
                        messagesJson.put(obj)
                    }
                    is Message.Tool -> {
                        val content = buildString {
                            append(message.result.output)
                            message.result.error?.let { append("\nError: ").append(it) }
                        }
                        messagesJson.put(
                            JSONObject()
                                .put("role", "tool")
                                .put("tool_call_id", message.result.callId)
                                .put("content", content)
                        )
                    }
                }
            }
        }
        payload.put("messages", messagesJson)

        val tools = context?.availableTools.orEmpty()
        if (tools.isNotEmpty()) {
            val toolsJson = JSONArray()
            tools.forEach { toolsJson.put(toolDefinitionToJson(it)) }
            payload.put("tools", toolsJson)
            payload.put("tool_choice", "auto")
        }

        return payload
    }

    // internal (not private) so tests can cover the complete serialized definition.
    internal fun toolDefinitionToJson(definition: ToolDefinition): JSONObject {
        val properties = JSONObject()
        definition.parameters.forEach { (name, parameter) ->
            val type = openAiType(parameter)
            val property = JSONObject()
                .put("type", type)
                .put("description", parameter.description)
            // Advertise composite params correctly instead of flattening to string.
            // OpenAI rejects array schemas without `items` (invalid_function_parameters),
            // which would break every request merely for having such a tool enabled;
            // ToolParameter carries no item type, so advertise string items.
            when (type) {
                "object" -> property.put("additionalProperties", true)
                "array" -> property.put("items", JSONObject().put("type", "string"))
            }
            properties.put(name, property)
        }

        val parameters = JSONObject()
            .put("type", "object")
            .put("properties", properties)
            .put("additionalProperties", false)

        if (definition.requiredParameters.isNotEmpty()) {
            parameters.put("required", JSONArray(definition.requiredParameters))
        }

        return JSONObject()
            .put("type", "function")
            .put(
                "function",
                JSONObject()
                    .put("name", definition.name)
                    .put("description", definition.description)
                    .put("parameters", parameters)
            )
    }

    private fun openAiType(parameter: ToolParameter): String = openAiTypeForType(parameter.type)

    private fun parseToolArguments(raw: String): Map<String, Any?> = parseToolArgumentsOrEmpty(raw)

    private fun jsonObjectToMap(obj: JSONObject): Map<String, Any?> {
        val result = linkedMapOf<String, Any?>()
        obj.keys().forEach { key ->
            result[key] = jsonToValue(obj.get(key))
        }
        return result
    }

    private fun jsonToValue(value: Any?): Any? = when (value) {
        null, JSONObject.NULL -> null
        is JSONObject -> jsonObjectToMap(value)
        is JSONArray -> List(value.length()) { index -> jsonToValue(value.get(index)) }
        else -> value
    }

    private fun mapToJson(map: Map<String, Any?>): JSONObject {
        val obj = JSONObject()
        map.forEach { (key, value) -> obj.put(key, toJsonValue(value)) }
        return obj
    }

    private fun toJsonValue(value: Any?): Any = when (value) {
        null -> JSONObject.NULL
        is Map<*, *> -> {
            val obj = JSONObject()
            value.forEach { (key, nested) ->
                if (key != null) obj.put(key.toString(), toJsonValue(nested))
            }
            obj
        }
        is Iterable<*> -> JSONArray().apply { value.forEach { put(toJsonValue(it)) } }
        is Array<*> -> JSONArray().apply { value.forEach { put(toJsonValue(it)) } }
        else -> value
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun openAiTypeForType(type: String): String = when (type.lowercase()) {
            "integer", "int" -> "integer"
            "number", "float", "double" -> "number"
            "boolean", "bool" -> "boolean"
            "object", "json" -> "object"
            "array" -> "array"
            else -> "string"
        }

        /**
         * Malformed tool-argument JSON must not abort the whole generation:
         * recover with empty arguments so ToolExecutor validation emits
         * INVALID_ARGUMENTS and the agent loop can recover with guidance.
         */
        fun parseToolArgumentsOrEmpty(raw: String): Map<String, Any?> {
            if (raw.isBlank()) return emptyMap()
            return runCatching {
                val obj = JSONObject(raw)
                val result = linkedMapOf<String, Any?>()
                obj.keys().forEach { key -> result[key] = jsonToValue(obj.get(key)) }
                result
            }.getOrElse { emptyMap() }
        }

        private fun jsonToValue(value: Any?): Any? = when (value) {
            null, JSONObject.NULL -> null
            is JSONObject -> {
                val result = linkedMapOf<String, Any?>()
                value.keys().forEach { key -> result[key] = jsonToValue(value.get(key)) }
                result
            }
            is JSONArray -> List(value.length()) { index -> jsonToValue(value.get(index)) }
            else -> value
        }

        fun normalizeBaseUrl(input: String): String {
            val trimmed = input.trim().trimEnd('/')
            require(trimmed.isNotBlank()) { "Base URL is required" }

            val uri = URI(trimmed)
            require(uri.scheme.equals("http", true) || uri.scheme.equals("https", true)) {
                "Base URL must use http or https"
            }
            require(!uri.host.isNullOrBlank()) { "Base URL must include a host" }
            require(uri.query == null && uri.fragment == null) { "Base URL must not contain query parameters or fragments" }

            val existingPath = uri.path.orEmpty().trimEnd('/')
            // Some providers expose versioned paths such as /api/paas/v4 (GLM).
            // Never turn /v4 into /v4/v1; only append /v1 to unversioned paths.
            val normalizedPath = if (Regex("(^|.*/)v[0-9]+$", RegexOption.IGNORE_CASE).containsMatchIn(existingPath)) {
                existingPath
            } else {
                "$existingPath/v1"
            }.ifBlank { "/v1" }

            return URI(
                uri.scheme.lowercase(),
                uri.userInfo,
                uri.host,
                uri.port,
                if (normalizedPath.startsWith('/')) normalizedPath else "/$normalizedPath",
                null,
                null
            ).toString().trimEnd('/')
        }

        fun parseModelIds(responseBody: String): List<String> {
            val root = JSONObject(responseBody)
            val data = root.optJSONArray("data") ?: return emptyList()
            return buildList {
                for (index in 0 until data.length()) {
                    val id = data.optJSONObject(index)?.optString("id", "")?.trim().orEmpty()
                    if (id.isNotEmpty()) add(id)
                }
            }.distinct()
        }
    }
}

/**
 * Accumulates one streamed tool call. Providers fragment `id`, function
 * `name` and `arguments` across chunks — every fragment is appended
 * (earlier code kept only the first id fragment).
 *
 * Top-level (not nested in the companion) so callers and tests can
 * reference it directly as `StreamedToolCallBuilder`.
 */
internal class StreamedToolCallBuilder {
    val id = StringBuilder()
    val name = StringBuilder()
    val arguments = StringBuilder()

    fun absorb(call: JSONObject) {
        id.append(call.optString("id", ""))
        val function = call.optJSONObject("function") ?: return
        name.append(function.optString("name", ""))
        arguments.append(function.optString("arguments", ""))
    }

    fun toToolCall(): ToolCall? {
        if (name.isEmpty()) return null
        return ToolCall(
            id = id.toString().ifBlank { "call_${UUID.randomUUID()}" },
            name = name.toString(),
            arguments = OpenAiCompatibleInferenceEngine.parseToolArgumentsOrEmpty(arguments.toString())
        )
    }
}
