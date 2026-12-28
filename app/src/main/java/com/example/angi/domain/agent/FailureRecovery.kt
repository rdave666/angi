package com.example.angi.domain.agent

import com.example.angi.domain.tools.ToolCall
import com.example.angi.domain.tools.ToolDefinition
import com.example.angi.domain.tools.ToolResult

enum class FailureCategory {
    INVALID_ARGUMENTS,
    TOOL_DISABLED,
    TOOL_NOT_FOUND,
    CONFIRMATION_REQUIRED,
    ENVIRONMENT_UNAVAILABLE,
    NETWORK,
    TIMEOUT,
    EXECUTION_ERROR,
    UNKNOWN
}

data class RecoveryAdvice(
    val category: FailureCategory,
    val shouldRetry: Boolean,
    val guidance: String,
    val signature: String
)

/**
 * Classifies real tool failures and produces bounded, truthful adaptation guidance
 * for the next reasoning step. Never turns a failure into a success.
 */
object FailureRecovery {

    fun classify(result: ToolResult): FailureCategory {
        val text = "${result.error.orEmpty()} ${result.output}".lowercase()
        return when (result.error) {
            "INVALID_ARGUMENTS" -> FailureCategory.INVALID_ARGUMENTS
            "TOOL_DISABLED" -> FailureCategory.TOOL_DISABLED
            "TOOL_NOT_FOUND" -> FailureCategory.TOOL_NOT_FOUND
            "CONFIRMATION_REQUIRED" -> FailureCategory.CONFIRMATION_REQUIRED
            else -> when {
                "rootfs" in text || "not installed" in text || "prоот" in text || "proot" in text ||
                    "no model loaded" in text || "sandbox" in text && "missing" in text ->
                    FailureCategory.ENVIRONMENT_UNAVAILABLE
                "timeout" in text || "timed out" in text -> FailureCategory.TIMEOUT
                "unknownhost" in text || "network" in text || "http " in text || "connect" in text ->
                    FailureCategory.NETWORK
                "exception" in text || "failed" in text || "error" in text -> FailureCategory.EXECUTION_ERROR
                else -> FailureCategory.UNKNOWN
            }
        }
    }

    fun advise(
        result: ToolResult,
        call: ToolCall,
        definition: ToolDefinition?,
        attemptCount: Int,
        priorSignatures: List<String>
    ): RecoveryAdvice {
        val category = classify(result)
        val signature = "${call.name}|${category.name}|${call.arguments.entries.sortedBy { it.key }.map { "${it.key}=${it.value}" }.joinToString(",")}"
        val repeated = priorSignatures.count { it == signature }
        val maxRetries = when (category) {
            FailureCategory.INVALID_ARGUMENTS, FailureCategory.NETWORK, FailureCategory.TIMEOUT -> 1
            FailureCategory.ENVIRONMENT_UNAVAILABLE -> 0
            FailureCategory.TOOL_DISABLED, FailureCategory.TOOL_NOT_FOUND, FailureCategory.CONFIRMATION_REQUIRED -> 0
            FailureCategory.EXECUTION_ERROR, FailureCategory.UNKNOWN -> 1
        }
        val shouldRetry = attemptCount < maxRetries && repeated == 0
        val guidance = buildString {
            append("Tool '").append(call.name).append("' failed (").append(category.name).append("): ")
            append(result.output.take(500))
            result.error?.let { append(" [").append(it).append(']') }
            when (category) {
                FailureCategory.INVALID_ARGUMENTS -> {
                    append("\nRequired parameters: ")
                    append(definition?.requiredParameters?.joinToString(", ") ?: "none")
                    definition?.parameters?.let { params ->
                        append("\nAllowed parameters: ")
                        append(params.entries.joinToString(", ") { (name, p) -> "$name (${p.type})" })
                    }
                    append("\nAdapt the arguments or choose another tool; do not repeat the invalid call.")
                }
                FailureCategory.TOOL_DISABLED -> append("\nThis tool is disabled by the user's permission policy. Choose an allowed tool or ask the user to enable it; never bypass policy.")
                FailureCategory.TOOL_NOT_FOUND -> append("\nSelect one of the registered tools only.")
                FailureCategory.CONFIRMATION_REQUIRED -> append("\nAsk the user to confirm or deny this action explicitly.")
                FailureCategory.ENVIRONMENT_UNAVAILABLE -> append("\nThe required local environment is not ready. Report this truthfully and ask the user to install it in Diagnostics; do not fabricate output.")
                FailureCategory.NETWORK -> append("\nCheck the endpoint/reachability or use an available local tool; do not invent remote content.")
                FailureCategory.TIMEOUT -> append("\nRetry once with a smaller/faster operation or report the timeout truthfully.")
                FailureCategory.EXECUTION_ERROR, FailureCategory.UNKNOWN -> append("\nInspect the error and adapt your command or approach, or report the failure honestly.")
            }
            if (!shouldRetry) {
                append("\nStop repeating this exact failing call. Report the failure truthfully or choose a different approach.")
            }
        }
        return RecoveryAdvice(category, shouldRetry, guidance, signature)
    }

    fun evidenceSummary(result: ToolResult): String =
        if (result.isSuccess) result.output.take(400)
        else "${result.error ?: "FAILED"}: ${result.output.take(400)}"
}
