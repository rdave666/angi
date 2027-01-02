package com.example.angi.domain.agent

/**
 * Explicit, inspectable objective plan and verifiable execution evidence.
 * Nothing here fabricates success: every [ExecutionEvidence] entry is derived
 * from a real tool result returned by ToolExecutor.
 */
data class ExecutionEvidence(
    val toolName: String,
    val arguments: Map<String, Any?>,
    val isSuccess: Boolean,
    val summary: String,
    val timestamp: Long = System.currentTimeMillis()
)

enum class StepStatus { PENDING, IN_PROGRESS, COMPLETED, FAILED, SKIPPED }

data class PlanStep(
    val id: String,
    val title: String,
    val status: StepStatus = StepStatus.PENDING,
    val evidence: List<ExecutionEvidence> = emptyList()
)

enum class PlanStatus { ACTIVE, COMPLETED, BLOCKED, ABORTED }

data class ObjectivePlan(
    val objective: String,
    val steps: List<PlanStep>,
    val createdAt: Long = System.currentTimeMillis(),
    val status: PlanStatus = PlanStatus.ACTIVE
) {
    val completedSteps: Int get() = steps.count { it.status == StepStatus.COMPLETED }
    val totalSteps: Int get() = steps.size
    val evidence: List<ExecutionEvidence> get() = steps.flatMap { it.evidence }
    val successfulEvidence: List<ExecutionEvidence> get() = evidence.filter { it.isSuccess }

    fun formatForPrompt(): String = buildString {
        append("Active objective: ").append(objective).append('\n')
        append("Plan status: ").append(status.name).append('\n')
        steps.forEachIndexed { index, step ->
            append(index + 1).append(". [").append(step.status.name).append("] ")
                .append(step.title)
            if (step.evidence.isNotEmpty()) {
                append(" (").append(step.evidence.count { it.isSuccess }).append(" verified tool result(s)")
                val lastError = step.evidence.lastOrNull { !it.isSuccess }?.summary
                if (lastError != null) append(", last failure: ").append(lastError.take(180))
                append(')')
            }
            append('\n')
        }
        append("Advance one step at a time using real tools. Do not claim completion without successful tool evidence.")
    }
}

data class TaskOutcome(
    val objective: String,
    val isVerified: Boolean,
    val evidence: List<ExecutionEvidence>,
    val failures: List<String>,
    val stepsCompleted: Int,
    val stepsTotal: Int,
    val summary: String,
    val timestamp: Long = System.currentTimeMillis()
) {
    val successCount: Int get() = evidence.count { it.isSuccess }
    val failureCount: Int get() = evidence.count { !it.isSuccess }

    fun formatForUi(): String = buildString {
        append(if (isVerified) "VERIFIED" else "UNVERIFIED")
        append(" · ").append(stepsCompleted).append('/').append(stepsTotal).append(" steps")
        append(" · ").append(successCount).append(" successful tool result(s)")
        if (failureCount > 0) append(" · ").append(failureCount).append(" failure(s)")
        if (summary.isNotBlank()) append("\n").append(summary)
    }
}

data class ContextStats(
    val estimatedTokens: Int,
    val budgetTokens: Int,
    val droppedMessages: Int,
    val compactedToolOutputs: Int,
    val recalledMemories: Int,
    val planIncluded: Boolean
)

data class PendingToolConfirmation(
    val conversationId: String,
    val toolName: String,
    val arguments: Map<String, Any?>,
    val toolCallId: String,
    val pendingHistory: List<com.example.angi.domain.conversation.Message>,
    val pendingPlan: ObjectivePlan?,
    val toolStepCount: Int,
    /** Failures/signatures accumulated before confirmation, carried into resume. */
    val failures: List<String> = emptyList(),
    val failureSignatures: List<String> = emptyList(),
    /** Reflection passes already spent; resume must not reset this to a hardcoded value. */
    val reflectionCount: Int = 0,
    /** Original user text, pinned for memory-recall/skill gating across loop iterations and resume. */
    val originalUserText: String = "",
    /** Inference routing captured at send time; null means re-derive from settings on resume. */
    val useExternal: Boolean? = null,
    val externalModelId: String? = null,
    val localModelId: String? = null
)
