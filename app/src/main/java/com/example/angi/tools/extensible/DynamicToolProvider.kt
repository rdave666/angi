package com.example.angi.tools.extensible

import com.example.angi.domain.tools.AngiTool
import com.example.angi.domain.tools.ToolCategory
import com.example.angi.domain.tools.ToolDefinition
import com.example.angi.domain.tools.ToolExecutionContext
import com.example.angi.domain.tools.ToolOrigin
import com.example.angi.domain.tools.ToolRegistry
import com.example.angi.domain.tools.ToolResult
import com.example.angi.domain.tools.validateToolArguments
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Bridges persisted [CustomToolSpec] definitions into ANGI's [ToolRegistry].
 *
 * HTTP execution enforces the host allowlist both before dispatch and inside an
 * OkHttp interceptor, disables redirects, bounds response bodies to 32 KB and
 * applies the spec's timeout. Shell templates never execute locally; they
 * delegate to the supplied shellBridge or truthfully report unavailability.
 */
class DynamicToolProvider(
    private val repository: CustomToolRepository,
    private val httpClient: OkHttpClient = OkHttpClient(),
    private val shellBridge: suspend (command: String, context: ToolExecutionContext) -> ToolResult? = { _, _ -> null }
) {
    private val registeredDynamicNames = LinkedHashSet<String>()

    /** Tool name -> owning skill id, for tools registered via [syncSkillInto]. */
    private val skillManagedNames = LinkedHashMap<String, String>()

    /** Registers/updates enabled valid custom specs and removes stale dynamic tools. */
    @Synchronized
    fun syncInto(registry: ToolRegistry): List<String> {
        val active = repository.load()
            .filter { it.enabled && CustomToolValidator.validate(it) == null }
            .distinctBy { it.name }
        val desired = active.map { it.name }.toSet()
        for (stale in registeredDynamicNames - desired) {
            removeDynamicTool(registry, stale)
        }
        registeredDynamicNames.clear()
        for (spec in active) {
            if (registry.register(DynamicTool(spec), ToolOrigin.CUSTOM)) {
                registeredDynamicNames.add(spec.name)
            }
        }
        return registeredDynamicNames.sorted()
    }

    @Synchronized
    fun registeredDynamicNames(): List<String> = registeredDynamicNames.sorted()

    private fun removeDynamicTool(registry: ToolRegistry, name: String) {
        // Origin-guarded: never remove a built-in or skill tool that happens
        // to share the name.
        registry.unregister(name, ToolOrigin.CUSTOM)
    }

    /**
     * Registers/updates the bundled tools of one skill (origin SKILL, owned by
     * [skillId]) and removes that skill's stale tools. A skill whose tools
     * collide with a built-in or custom tool loses those names (registry
     * conflict rule) but keeps the rest.
     */
    @Synchronized
    fun syncSkillInto(registry: ToolRegistry, skillId: String, specs: List<CustomToolSpec>): List<String> {
        val active = specs
            .filter { it.enabled && CustomToolValidator.validate(it) == null }
            .distinctBy { it.name }
        val desired = active.map { it.name }.toSet()
        val stale = skillManagedNames.entries
            .filter { entry -> entry.value == skillId && entry.key !in desired }
            .map { entry -> entry.key }
        for (name in stale) {
            registry.unregister(name, ToolOrigin.SKILL, skillId)
            skillManagedNames.remove(name)
        }
        val registered = mutableListOf<String>()
        for (spec in active) {
            if (registry.register(DynamicTool(spec), ToolOrigin.SKILL, ownerSkillId = skillId)) {
                skillManagedNames[spec.name] = skillId
                registered += spec.name
            }
        }
        return registered.sorted()
    }

    /** Removes every tool owned by [skillId] (skill disabled or deleted). */
    @Synchronized
    fun removeSkillTools(registry: ToolRegistry, skillId: String) {
        val owned = skillManagedNames.entries.filter { (_, owner) -> owner == skillId }.map { it.key }
        for (name in owned) {
            registry.unregister(name, ToolOrigin.SKILL, skillId)
            skillManagedNames.remove(name)
        }
    }

    @Synchronized
    fun skillToolNames(skillId: String): List<String> =
        skillManagedNames.entries.filter { (_, owner) -> owner == skillId }.map { it.key }.sorted()

    /** Snapshot of skill ids that currently own at least one registered tool. */
    @Synchronized
    fun skillOwnerIdsSnapshot(): Set<String> = skillManagedNames.values.toSet()

    private inner class DynamicTool(private val spec: CustomToolSpec) : AngiTool {
        override val definition: ToolDefinition = ToolDefinition(
            name = spec.name,
            description = spec.description,
            parameters = spec.parameters,
            requiredParameters = spec.requiredParameters,
            requiresUserConfirmation = spec.requiresUserConfirmation || spec.kind == CustomToolKind.SHELL_TEMPLATE,
            category = if (spec.kind == CustomToolKind.SHELL_TEMPLATE) ToolCategory.SYSTEM else ToolCategory.NETWORK
        )

        override suspend fun execute(arguments: Map<String, Any?>): ToolResult =
            execute(arguments, ToolExecutionContext("default"))

        override suspend fun execute(
            arguments: Map<String, Any?>,
            context: ToolExecutionContext
        ): ToolResult {
            val validation = validateToolArguments(definition, arguments)
            if (!validation.isValid) {
                return failure("INVALID_ARGUMENTS", "Argument validation failed: ${validation.error}")
            }
            return when (spec.kind) {
                CustomToolKind.HTTP_REQUEST -> executeHttp(validation.sanitizedArguments)
                CustomToolKind.SHELL_TEMPLATE -> executeShell(validation.sanitizedArguments, context)
            }
        }

        private suspend fun executeHttp(arguments: Map<String, Any?>): ToolResult = withContext(Dispatchers.IO) {
            val urlString = CustomToolValidator.renderHttpUrl(spec, arguments)
                ?: return@withContext failure("INVALID_ARGUMENTS", "Failed to render URL for '${spec.name}'")
            val httpUrl = urlString.toHttpUrlOrNull()
                ?: return@withContext failure("INVALID_URL", "Rendered URL is not a valid HTTP URL")
            val allowed = spec.allowedHosts.map { it.lowercase(Locale.US) }.toSet()
            if (httpUrl.username.isNotEmpty() || httpUrl.password.isNotEmpty() ||
                httpUrl.host.lowercase(Locale.US) !in allowed
            ) {
                return@withContext failure("HOST_NOT_ALLOWED", "Host '${httpUrl.host}' is not allowed for '${spec.name}'")
            }

            val method = spec.method.uppercase(Locale.US)
            val body = if (method == "POST" || method == "PUT" || method == "PATCH") {
                "".toRequestBody("text/plain".toMediaType())
            } else {
                null
            }
            val request = Request.Builder()
                .url(httpUrl)
                .method(method, body)
                .header("User-Agent", "ANGI-CustomTool/1.0")
                .build()

            val client = httpClient.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .connectTimeout(spec.timeoutSeconds.toLong(), TimeUnit.SECONDS)
                .readTimeout(spec.timeoutSeconds.toLong(), TimeUnit.SECONDS)
                .writeTimeout(spec.timeoutSeconds.toLong(), TimeUnit.SECONDS)
                .addInterceptor(HostGuardInterceptor(allowed))
                .build()

            // Blocking execute() ignores coroutine cancellation: cancel the OkHttp
            // call when the owning job completes with a cause (cancellation).
            val call = client.newCall(request)
            currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                if (cause != null) call.cancel()
            }
            try {
                call.execute().use { response ->
                    val (bodyText, truncated) = readBoundedBody(response)
                    if (response.code in 300..399) {
                        failure(
                            "REDIRECT_BLOCKED",
                            "HTTP ${response.code} redirect received; redirects are not followed for custom tools"
                        )
                    } else if (!response.isSuccessful) {
                        failure("HTTP_ERROR", "HTTP ${response.code} ${response.message}: $bodyText")
                    } else {
                        ToolResult(
                            callId = definition.name,
                            toolName = definition.name,
                            isSuccess = true,
                            output = if (truncated) "$bodyText\n[truncated: response body exceeded 32 KB]" else bodyText
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // A call we cancelled because our coroutine was cancelled surfaces
                // as IOException("Canceled"); that is cancellation, not a network error.
                if (call.isCanceled()) throw CancellationException("HTTP tool call cancelled").apply { initCause(e) }
                when {
                    e is SecurityException && e.message?.startsWith("HOST_NOT_ALLOWED") == true ->
                        failure("HOST_NOT_ALLOWED", e.message ?: "Host not allowed")
                    e is SocketTimeoutException ->
                        failure("TIMEOUT", "Request timed out after ${spec.timeoutSeconds}s: ${e.localizedMessage}")
                    e is IOException ->
                        failure("NETWORK_ERROR", "Network request failed: ${e.localizedMessage}")
                    else ->
                        failure("EXECUTION_ERROR", "HTTP tool failed: ${e.localizedMessage}")
                }
            }
        }

        private suspend fun executeShell(
            arguments: Map<String, Any?>,
            execContext: ToolExecutionContext
        ): ToolResult {
            val command = CustomToolValidator.renderShellCommand(spec, arguments)
                ?: return failure("INVALID_ARGUMENTS", "Failed to render shell command for '${spec.name}'")
            val bridge = shellBridge
                ?: return failure("SHELL_BRIDGE_UNAVAILABLE", "Shell bridge unavailable")
            val result = try {
                bridge(command, execContext)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                return failure("SHELL_BRIDGE_ERROR", "Shell bridge failed: ${e.localizedMessage}")
            } ?: return failure("SHELL_BRIDGE_UNAVAILABLE", "Shell bridge unavailable")
            // Normalize identity: bridges must not leak a placeholder call/tool name.
            return result.copy(callId = definition.name, toolName = definition.name)
        }

        private fun failure(error: String, output: String): ToolResult = ToolResult(
            callId = definition.name,
            toolName = definition.name,
            isSuccess = false,
            output = output,
            error = error
        )
    }

    private class HostGuardInterceptor(private val allowed: Set<String>) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val url = chain.request().url
            if (url.username.isNotEmpty() || url.password.isNotEmpty() ||
                url.host.lowercase(Locale.US) !in allowed
            ) {
                throw SecurityException("HOST_NOT_ALLOWED: ${url.host}")
            }
            return chain.proceed(chain.request())
        }
    }

    private companion object {
        private const val MAX_BODY_BYTES = 32L * 1024L

        private fun readBoundedBody(response: Response): Pair<String, Boolean> {
            val source = response.body?.source() ?: return "" to false
            source.request(MAX_BODY_BYTES + 1L)
            val buffer = source.buffer
            val toRead = minOf(buffer.size, MAX_BODY_BYTES)
            val text = String(buffer.readByteArray(toRead), Charsets.UTF_8)
            return text to (buffer.size > 0L)
        }
    }
}
