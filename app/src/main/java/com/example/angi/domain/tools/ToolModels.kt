package com.example.angi.domain.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

data class ToolDefinition(
    val name: String,
    val description: String,
    val parameters: Map<String, ToolParameter>,
    val requiredParameters: List<String> = emptyList(),
    val requiresUserConfirmation: Boolean = false,
    val category: ToolCategory = ToolCategory.DEVICE
)

enum class ToolCategory {
    DEVICE,
    SYSTEM,
    NETWORK,
    FILESYSTEM
}

data class ToolParameter(
    val type: String,
    val description: String
)

data class ToolCall(
    val id: String,
    val name: String,
    val arguments: Map<String, Any?>
)

data class ToolResult(
    val callId: String,
    val toolName: String,
    val isSuccess: Boolean,
    val output: String,
    val error: String? = null,
    val requiresConfirmation: Boolean = false
)

data class ToolValidationResult(
    val isValid: Boolean,
    val error: String? = null,
    val sanitizedArguments: Map<String, Any?> = emptyMap()
)

private const val MAX_COMPOSITE_NODES = 1_000
private const val MAX_COMPOSITE_DEPTH = 8
private const val MAX_COMPOSITE_CHARS = 500_000

/** True when a Map/Iterable/Array value recursively exceeds node, depth or text-size caps. */
private fun compositeExceedsCaps(value: Any?, depth: Int = 0, budget: IntArray = intArrayOf(0, 0)): Boolean {
    if (depth > MAX_COMPOSITE_DEPTH) return true
    budget[0]++
    if (budget[0] > MAX_COMPOSITE_NODES) return true
    return when (value) {
        null -> false
        is String -> {
            budget[1] += value.length
            budget[1] > MAX_COMPOSITE_CHARS
        }
        is Map<*, *> -> value.entries.any { (k, v) ->
            budget[1] += k.toString().length
            compositeExceedsCaps(v, depth + 1, budget)
        }
        is Iterable<*> -> value.any { compositeExceedsCaps(it, depth + 1, budget) }
        is Array<*> -> value.any { compositeExceedsCaps(it, depth + 1, budget) }
        else -> false
    }
}

private fun isComposite(value: Any?): Boolean =
    value is Map<*, *> || value is Iterable<*> || value is Array<*>

/** Real JSON writer for tool arguments: preserves numbers/booleans/null and nested objects/arrays. */
fun argumentsToJsonObject(arguments: Map<String, Any?>): JSONObject {
    val obj = JSONObject()
    arguments.forEach { (key, value) -> obj.put(key, argumentToJsonValue(value)) }
    return obj
}

fun argumentToJsonValue(value: Any?): Any = when (value) {
    null -> JSONObject.NULL
    is Map<*, *> -> JSONObject().apply {
        value.forEach { (k, v) -> if (k != null) put(k.toString(), argumentToJsonValue(v)) }
    }
    is Iterable<*> -> JSONArray().apply { value.forEach { put(argumentToJsonValue(it)) } }
    is Array<*> -> JSONArray().apply { value.forEach { put(argumentToJsonValue(it)) } }
    is Number, is Boolean, is String -> value
    else -> value.toString()
}

fun validateToolArguments(definition: ToolDefinition, arguments: Map<String, Any?>): ToolValidationResult {
    // 1. Check required parameters
    for (required in definition.requiredParameters) {
        val value = arguments[required]
        if (value == null || (value is String && value.isBlank())) {
            return ToolValidationResult(
                isValid = false,
                error = "Missing required parameter: '$required'"
            )
        }
    }

    // 2. Check for unknown parameters
    for (key in arguments.keys) {
        if (!definition.parameters.containsKey(key)) {
            return ToolValidationResult(
                isValid = false,
                error = "Unknown parameter '$key' for tool '${definition.name}'"
            )
        }
    }

    // 3. Validate parameter types and limits
    val sanitized = mutableMapOf<String, Any?>()
    for ((key, value) in arguments) {
        val paramDef = definition.parameters[key] ?: continue
        if (value == null) {
            sanitized[key] = null
            continue
        }

        when (paramDef.type.lowercase()) {
            "string" -> {
                // Never coerce a Map/collection to its toString() text for a string parameter.
                if (isComposite(value)) {
                    return ToolValidationResult(
                        isValid = false,
                        error = "Parameter '$key' must be a string, got ${value.javaClass.simpleName}"
                    )
                }
                val str = value.toString()
                if (str.length > 500_000) {
                    return ToolValidationResult(
                        isValid = false,
                        error = "Parameter '$key' exceeds maximum character limit (500,000)"
                    )
                }
                if (key.contains("url", ignoreCase = true)) {
                    if (!str.startsWith("http://", ignoreCase = true) && !str.startsWith("https://", ignoreCase = true)) {
                        return ToolValidationResult(
                            isValid = false,
                            error = "Parameter '$key' must be a valid HTTP or HTTPS URL"
                        )
                    }
                }
                sanitized[key] = str
            }
            "number", "integer", "int", "float", "double" -> {
                if (value is Number) {
                    sanitized[key] = value
                } else {
                    val num = value.toString().toDoubleOrNull()
                    if (num == null) {
                        return ToolValidationResult(
                            isValid = false,
                            error = "Parameter '$key' must be a valid number, got '$value'"
                        )
                    }
                    sanitized[key] = num
                }
            }
            "boolean", "bool" -> {
                if (value is Boolean) {
                    sanitized[key] = value
                } else {
                    val str = value.toString().trim().lowercase()
                    if (str == "true" || str == "false") {
                        sanitized[key] = str.toBoolean()
                    } else {
                        return ToolValidationResult(
                            isValid = false,
                            error = "Parameter '$key' must be a boolean, got '$value'"
                        )
                    }
                }
            }
            "object", "array", "json" -> {
                val expectedArray = paramDef.type.equals("array", ignoreCase = true)
                if (expectedArray && !(value is Iterable<*> || value is Array<*>)) {
                    return ToolValidationResult(
                        isValid = false,
                        error = "Parameter '$key' must be an array"
                    )
                }
                if (!expectedArray && paramDef.type.equals("object", ignoreCase = true) && value !is Map<*, *>) {
                    return ToolValidationResult(
                        isValid = false,
                        error = "Parameter '$key' must be an object"
                    )
                }
                if (compositeExceedsCaps(value)) {
                    return ToolValidationResult(
                        isValid = false,
                        error = "Parameter '$key' exceeds maximum size/depth limits"
                    )
                }
                sanitized[key] = value
            }
            else -> {
                if (isComposite(value) && compositeExceedsCaps(value)) {
                    return ToolValidationResult(
                        isValid = false,
                        error = "Parameter '$key' exceeds maximum size/depth limits"
                    )
                }
                sanitized[key] = value
            }
        }
    }

    return ToolValidationResult(isValid = true, sanitizedArguments = sanitized)
}

data class ToolExecutionContext(
    val conversationId: String
)

/**
 * A tool implementation must override at least one [execute] overload.
 * Overriding the one-argument overload is the simple route (context ignored);
 * tools that need the conversation-scoped context override the two-argument
 * overload (the way LinuxExecTool and dynamic tools do). The default
 * implementations delegate to each other, so overriding the two-argument
 * overload alone works when callers use it (ToolExecutor always does).
 */
interface AngiTool {
    val definition: ToolDefinition
    suspend fun execute(arguments: Map<String, Any?>): ToolResult = execute(arguments, ToolExecutionContext("default"))
    suspend fun execute(arguments: Map<String, Any?>, context: ToolExecutionContext): ToolResult = execute(arguments)
}

/** Where a registered tool came from. Drives capability policy and UI labelling. */
enum class ToolOrigin { BUILTIN, CUSTOM, SKILL }

/** Coarse capability group a built-in tool belongs to (master switches in Settings). */
enum class CapabilityGroup { CORE, LINUX, ANDROID_SYSTEM, ANDROID_FILES }

data class RegisteredTool(
    val tool: AngiTool,
    val origin: ToolOrigin = ToolOrigin.BUILTIN,
    val group: CapabilityGroup = CapabilityGroup.CORE,
    val ownerSkillId: String? = null
) {
    val definition: ToolDefinition get() = tool.definition
    val name: String get() = tool.definition.name
}

interface CapabilityPolicy {
    fun isToolEnabled(toolName: String): Boolean
    fun canExecuteWithoutPrompt(toolName: String): Boolean
    fun setToolEnabled(toolName: String, enabled: Boolean)
}

/**
 * Single source of truth for every executable capability: built-in Android/Linux
 * tools, user-imported custom tools, and tools bundled by skills.
 *
 * Thread-safe: all reads return immutable snapshots taken under the lock, and
 * [toolsFlow] emits a fresh snapshot on every mutation so UI stays live.
 *
 * Conflict rule: a CUSTOM or SKILL tool may never shadow a BUILTIN tool of the
 * same name (returns false, existing entry kept). Same-origin re-registration
 * replaces (dynamic-tool updates); cross-origin CUSTOM<->SKILL replacement is
 * also refused so two user sources cannot silently steal each other's name.
 */
class ToolRegistry {
    private val lock = Any()
    private val tools = LinkedHashMap<String, RegisteredTool>()

    private val _toolsFlow = kotlinx.coroutines.flow.MutableStateFlow<List<RegisteredTool>>(emptyList())
    /** Live snapshot of all registered tools, sorted by name. */
    val toolsFlow: kotlinx.coroutines.flow.StateFlow<List<RegisteredTool>> = _toolsFlow.asStateFlow()

    fun register(tool: AngiTool) {
        register(tool, ToolOrigin.BUILTIN, CapabilityGroup.CORE, null)
    }

    /**
     * Registers [tool]. Returns false (and keeps the existing entry) when a
     * built-in would be shadowed by a non-built-in, or when CUSTOM and SKILL
     * tools collide. Returns true when registered/replaced.
     */
    fun register(
        tool: AngiTool,
        origin: ToolOrigin,
        group: CapabilityGroup = CapabilityGroup.CORE,
        ownerSkillId: String? = null
    ): Boolean {
        val entry = RegisteredTool(tool, origin, group, ownerSkillId)
        synchronized(lock) {
            val existing = tools[entry.name]
            if (existing != null && existing.origin != origin) {
                if (existing.origin == ToolOrigin.BUILTIN || origin == ToolOrigin.BUILTIN) return false
                return false // CUSTOM vs SKILL collision: first source wins, truthfully.
            }
            if (existing != null && origin == ToolOrigin.SKILL &&
                existing.ownerSkillId != ownerSkillId
            ) {
                // Two skills bundling the same tool name: first owner wins; a
                // later skill must not silently steal the earlier skill's tool.
                return false
            }
            tools[entry.name] = entry
            publishLocked()
            return true
        }
    }

    fun unregister(name: String) {
        synchronized(lock) {
            if (tools.remove(name) != null) publishLocked()
        }
    }

    /** Removes only if the registered origin (and skill owner, when given) matches. */
    fun unregister(name: String, origin: ToolOrigin, ownerSkillId: String? = null): Boolean {
        synchronized(lock) {
            val existing = tools[name] ?: return false
            if (existing.origin != origin) return false
            if (ownerSkillId != null && existing.ownerSkillId != ownerSkillId) return false
            tools.remove(name)
            publishLocked()
            return true
        }
    }

    fun getTool(name: String): AngiTool? = synchronized(lock) { tools[name]?.tool }

    fun getRegistered(name: String): RegisteredTool? = synchronized(lock) { tools[name] }

    fun contains(name: String): Boolean = synchronized(lock) { tools.containsKey(name) }

    /** Immutable snapshot sorted by tool name (deterministic prompt/UI order). */
    fun snapshot(): List<RegisteredTool> = synchronized(lock) {
        tools.values.sortedBy { it.name }
    }

    fun getAllDefinitions(): List<ToolDefinition> = snapshot().map { it.definition }

    fun getAllTools(): List<AngiTool> = snapshot().map { it.tool }

    private fun publishLocked() {
        _toolsFlow.value = tools.values.sortedBy { it.name }
    }
}

class ToolExecutor(
    private val registry: ToolRegistry,
    private val policy: CapabilityPolicy
) {
    /**
     * [callId] is optional for compatibility: callers that know the model's
     * tool_call id (ConversationService) should pass it so every return path —
     * including validation/confirmation/policy failures and successful results
     * whose tool used a placeholder id — is stamped with it. Default keeps the
     * legacy toolName stamp. CancellationException is never swallowed into a
     * ToolResult; it propagates so the owning generation actually stops.
     * Follow-up (runtime agent): ConversationService call sites pass
     * `callId = toolCall.id` / `pending.toolCallId` and can drop their `.copy`.
     */
    suspend fun execute(
        toolName: String,
        arguments: Map<String, Any?>,
        confirmed: Boolean = false,
        context: ToolExecutionContext = ToolExecutionContext("default"),
        callId: String? = null
    ): ToolResult {
        val effectiveCallId = callId?.takeIf { it.isNotBlank() } ?: toolName
        fun stamp(result: ToolResult): ToolResult =
            if (callId.isNullOrBlank()) result else result.copy(callId = effectiveCallId)

        currentCoroutineContext().ensureActive()

        // Step 1: Does tool exist?
        val tool = registry.getTool(toolName) ?: return ToolResult(
            callId = effectiveCallId,
            toolName = toolName,
            isSuccess = false,
            output = "Tool '$toolName' not registered in ANGI.",
            error = "TOOL_NOT_FOUND"
        )

        // Step 2: Is tool enabled by policy?
        if (!policy.isToolEnabled(toolName)) {
            return ToolResult(
                callId = effectiveCallId,
                toolName = toolName,
                isSuccess = false,
                output = "Tool '$toolName' is disabled by ANGI capability policy.",
                error = "TOOL_DISABLED"
            )
        }

        // Step 3: Validate arguments
        val validation = validateToolArguments(tool.definition, arguments)
        if (!validation.isValid) {
            return ToolResult(
                callId = effectiveCallId,
                toolName = toolName,
                isSuccess = false,
                output = "Argument validation failed for '$toolName': ${validation.error}",
                error = "INVALID_ARGUMENTS"
            )
        }

        // Step 4: Is confirmation required?
        val confirmationRequired = tool.definition.requiresUserConfirmation || !policy.canExecuteWithoutPrompt(toolName)
        if (confirmationRequired && !confirmed) {
            return ToolResult(
                callId = effectiveCallId,
                toolName = toolName,
                isSuccess = false,
                output = "Tool '$toolName' requires user confirmation before execution.",
                error = "CONFIRMATION_REQUIRED",
                requiresConfirmation = true
            )
        }

        // Step 5: Execute tool
        return try {
            stamp(tool.execute(validation.sanitizedArguments, context))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            ToolResult(
                callId = effectiveCallId,
                toolName = toolName,
                isSuccess = false,
                output = "Error executing tool '$toolName': ${e.localizedMessage}",
                error = e.message
            )
        }
    }
}
