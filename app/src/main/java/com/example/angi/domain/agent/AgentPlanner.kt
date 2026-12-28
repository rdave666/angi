package com.example.angi.domain.agent

import java.util.UUID

/**
 * Builds and advances an explicit plan for a user objective.
 * Planning is deterministic by default so it works with small on-device models,
 * and can be refined from a model-produced JSON step list when available.
 */
class AgentPlanner {

    fun createPlan(objective: String, availableToolNames: List<String> = emptyList()): ObjectivePlan {
        val normalized = objective.trim()
        val hasLinux = "linux_exec" in availableToolNames
        val lower = normalized.lowercase()
        val titles = when {
            "install" in lower && ("kali" in lower || "tool" in lower || "package" in lower) -> listOf(
                "Check Linux sandbox status and installation state",
                "Install or configure the requested Linux environment with required authorization",
                "Verify the installed environment and report concrete results"
            )
            "create" in lower || "write" in lower || "build" in lower || "script" in lower || "file" in lower -> listOf(
                "Inspect the current workspace and existing files",
                if (hasLinux) "Create or modify the requested artifact using Linux tools" else "Use available tools to perform the requested change",
                "Read back and verify the resulting artifact"
            )
            "find" in lower || "search" in lower || "fetch" in lower || "check" in lower || "analyze" in lower || "inspect" in lower -> listOf(
                "Gather the required information with the appropriate tool",
                "Analyze the observed tool output against the objective",
                "Report verified findings with evidence"
            )
            "device" in lower || "battery" in lower || "network" in lower || "clipboard" in lower || "notification" in lower -> listOf(
                "Query real Android system state with device tools",
                "Interpret the observed values and answer the objective"
            )
            else -> listOf(
                "Clarify and gather context needed for the objective",
                "Independently select and execute the tools that achieve the objective",
                "Verify the observed results and report truthfully"
            )
        }
        return ObjectivePlan(
            objective = normalized,
            steps = titles.mapIndexed { index, title ->
                PlanStep(
                    id = "step_${index + 1}_${UUID.randomUUID().toString().take(6)}",
                    title = title,
                    status = if (index == 0) StepStatus.IN_PROGRESS else StepStatus.PENDING
                )
            }
        )
    }

    /**
     * Tolerantly parses a model-proposed JSON plan without requiring org.json.
     * Accepts {"plan":["a","b"]}, {"steps":["a","b"]}, [{"title":"a"},...]
     * or a fenced ```json block. Returns null when no valid steps are present.
     */
    fun parseProposedPlan(raw: String, objective: String): ObjectivePlan? {
        val fenced = Regex("```(?:json)?\\s*([\\s\\S]*?)```", RegexOption.IGNORE_CASE)
            .find(raw)?.groupValues?.getOrNull(1) ?: raw
        val steps = mutableListOf<String>()
        val stringArray = Regex("\"(?:plan|steps)\"\\s*:\\s*\\[([\\s\\S]*?)\\]", RegexOption.IGNORE_CASE).find(fenced)
        if (stringArray != null) {
            val body = stringArray.groupValues[1]
            Regex("\"((?:\\\\.|[^\"\\\\])*)\"").findAll(body).forEach { match ->
                val decoded = decodeJsonString(match.groupValues[1])
                if (decoded.isNotBlank()) steps.add(decoded.trim())
            }
        } else {
            Regex("\\{\\s*\"title\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"", RegexOption.IGNORE_CASE)
                .findAll(fenced).forEach { match ->
                    val decoded = decodeJsonString(match.groupValues[1])
                    if (decoded.isNotBlank()) steps.add(decoded.trim())
                }
        }
        val unique = steps.map { it.take(160) }.distinct().take(6)
        if (unique.isEmpty()) return null
        return ObjectivePlan(
            objective = objective.trim(),
            steps = unique.mapIndexed { index, title ->
                PlanStep(
                    id = "step_${index + 1}_${UUID.randomUUID().toString().take(6)}",
                    title = title,
                    status = if (index == 0) StepStatus.IN_PROGRESS else StepStatus.PENDING
                )
            }
        )
    }

    fun recordEvidence(plan: ObjectivePlan, evidence: ExecutionEvidence): ObjectivePlan {
        val updatedSteps = plan.steps.toMutableList()
        val currentIndex = updatedSteps.indexOfFirst { it.status == StepStatus.IN_PROGRESS }
            .takeIf { it >= 0 } ?: updatedSteps.indexOfFirst { it.status == StepStatus.PENDING }
        if (currentIndex >= 0) {
            val step = updatedSteps[currentIndex]
            val nextStatus = if (evidence.isSuccess) StepStatus.COMPLETED else step.status
            updatedSteps[currentIndex] = step.copy(
                status = nextStatus,
                evidence = (step.evidence + evidence).takeLast(6)
            )
            if (evidence.isSuccess) {
                val nextPending = updatedSteps.indexOfFirst { it.status == StepStatus.PENDING }
                if (nextPending >= 0) {
                    updatedSteps[nextPending] = updatedSteps[nextPending].copy(status = StepStatus.IN_PROGRESS)
                }
            }
        }
        val allDone = updatedSteps.all { it.status == StepStatus.COMPLETED || it.status == StepStatus.SKIPPED }
        val status = when {
            allDone -> PlanStatus.COMPLETED
            updatedSteps.any { it.status == StepStatus.FAILED } && updatedSteps.none { it.status == StepStatus.IN_PROGRESS || it.status == StepStatus.PENDING } -> PlanStatus.BLOCKED
            else -> PlanStatus.ACTIVE
        }
        return plan.copy(steps = updatedSteps, status = status)
    }

    fun markBlocked(plan: ObjectivePlan, reason: String): ObjectivePlan {
        val updatedSteps = plan.steps.map { step ->
            when (step.status) {
                StepStatus.IN_PROGRESS -> step.copy(
                    status = StepStatus.FAILED,
                    evidence = (step.evidence + ExecutionEvidence(
                        toolName = "planner",
                        arguments = emptyMap(),
                        isSuccess = false,
                        summary = reason.take(300)
                    )).takeLast(6)
                )
                else -> step
            }
        }
        return plan.copy(steps = updatedSteps, status = PlanStatus.BLOCKED)
    }

    fun buildOutcome(
        plan: ObjectivePlan,
        finalAnswer: String,
        failures: List<String>,
        aborted: Boolean = false
    ): TaskOutcome {
        val evidence = plan.evidence
        val hasToolRequirement = plan.steps.any { step ->
            step.title.contains("tool", ignoreCase = true) ||
                step.title.contains("verify", ignoreCase = true) ||
                step.title.contains("install", ignoreCase = true) ||
                step.title.contains("create", ignoreCase = true) ||
                step.title.contains("write", ignoreCase = true)
        }
        val allStepsVerified = plan.steps.isNotEmpty() && plan.steps.all {
            it.status == StepStatus.COMPLETED || it.status == StepStatus.SKIPPED
        }
        val evidenceVerified = (!hasToolRequirement || evidence.any { it.isSuccess }) && failures.isEmpty()
        val isVerified = !aborted && plan.status != PlanStatus.BLOCKED &&
            allStepsVerified && evidenceVerified && finalAnswer.isNotBlank()
        val summary = when {
            aborted -> "Task stopped before completion: ${failures.lastOrNull() ?: "user stopped generation"}"
            plan.status == PlanStatus.BLOCKED -> "Task blocked: ${failures.lastOrNull() ?: "tool execution did not succeed"}"
            !isVerified -> "Task completed with caveats: ${failures.lastOrNull() ?: "not all planned steps produced verified evidence"}"
            else -> "Objective achieved with ${evidence.count { it.isSuccess }} verified tool result(s)."
        }
        return TaskOutcome(
            objective = plan.objective,
            isVerified = isVerified,
            evidence = evidence,
            failures = failures,
            stepsCompleted = plan.completedSteps,
            stepsTotal = plan.totalSteps,
            summary = summary
        )
    }

    private fun decodeJsonString(raw: String): String = raw
        .replace("\\\"", "\"")
        .replace("\\\\", "\\")
        .replace("\\n", "\n")
        .replace("\\t", "\t")
        .replace("\\r", "\r")
}
