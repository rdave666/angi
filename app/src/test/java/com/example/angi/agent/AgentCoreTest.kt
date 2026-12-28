package com.example.angi.agent

import com.example.angi.domain.agent.AgentPlanner
import com.example.angi.domain.agent.ExecutionEvidence
import com.example.angi.domain.agent.FailureCategory
import com.example.angi.domain.agent.FailureRecovery
import com.example.angi.domain.agent.LocalToolCallParser
import com.example.angi.domain.agent.PlanStatus
import com.example.angi.domain.agent.StepStatus
import com.example.angi.domain.tools.ToolCall
import com.example.angi.domain.tools.ToolDefinition
import com.example.angi.domain.tools.ToolParameter
import com.example.angi.domain.tools.ToolResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentCoreTest {

    private val planner = AgentPlanner()

    @Test
    fun `planner creates bounded actionable plan for objective`() {
        val plan = planner.createPlan("write a python script in /workspace and verify it", listOf("linux_exec", "linux_write_file"))
        assertEquals(3, plan.steps.size)
        assertEquals(StepStatus.IN_PROGRESS, plan.steps.first().status)
        assertEquals(StepStatus.PENDING, plan.steps.last().status)
        assertTrue(plan.formatForPrompt().contains("write a python script"))
    }

    @Test
    fun `planner parses model proposed steps without org json`() {
        val raw = """
            Here is my plan:
            ```json
            {"steps": ["Inspect /workspace", "Create output file", "Verify file contents"]}
            ```
        """.trimIndent()
        val plan = planner.parseProposedPlan(raw, "create a report")
        assertNotNull(plan)
        assertEquals(3, plan!!.steps.size)
        assertEquals("Inspect /workspace", plan.steps.first().title)
    }

    @Test
    fun `evidence advances plan to completed and verified outcome`() {
        var plan = planner.createPlan("create and verify a file", listOf("linux_write_file", "linux_read_file"))
        repeat(plan.steps.size) {
            plan = planner.recordEvidence(
                plan,
                ExecutionEvidence("linux_write_file", mapOf("path" to "/workspace/a.txt"), true, "ok")
            )
        }
        assertEquals(PlanStatus.COMPLETED, plan.status)
        assertEquals(plan.steps.size, plan.completedSteps)
        val outcome = planner.buildOutcome(plan, "Created and verified /workspace/a.txt", emptyList())
        assertTrue(outcome.isVerified)
        assertEquals(plan.steps.size, outcome.successCount)
    }

    @Test
    fun `failed plan never produces verified outcome`() {
        var plan = planner.createPlan("install kali toolkit", listOf("linux_exec"))
        plan = planner.markBlocked(plan, "authorization missing")
        val outcome = planner.buildOutcome(plan, "I could not install it", listOf("authorization missing"))
        assertFalse(outcome.isVerified)
        assertEquals(PlanStatus.BLOCKED, plan.status)
        assertTrue(outcome.formatForUi().startsWith("UNVERIFIED"))
    }

    @Test
    fun `invalid argument failure produces adaptation guidance`() {
        val definition = ToolDefinition(
            name = "linux_exec",
            description = "run command",
            parameters = mapOf("command" to ToolParameter("string", "shell command")),
            requiredParameters = listOf("command")
        )
        val call = ToolCall("c1", "linux_exec", emptyMap())
        val result = ToolResult("c1", "linux_exec", false, "Missing required parameter: 'command'", "INVALID_ARGUMENTS")
        val advice = FailureRecovery.advise(result, call, definition, 1, emptyList())
        assertEquals(FailureCategory.INVALID_ARGUMENTS, advice.category)
        assertTrue(advice.shouldRetry)
        assertTrue(advice.guidance.contains("Required parameters: command"))
    }

    @Test
    fun `environment unavailable and repeated failures block retries`() {
        val call = ToolCall("c2", "linux_exec", mapOf("command" to "apt update"))
        val result = ToolResult("c2", "linux_exec", false, "PRoot rootfs is not installed", "ENV_UNAVAILABLE")
        val envAdvice = FailureRecovery.advise(result, call, null, 1, emptyList())
        assertEquals(FailureCategory.ENVIRONMENT_UNAVAILABLE, envAdvice.category)
        assertFalse(envAdvice.shouldRetry)
        assertTrue(envAdvice.guidance.contains("do not fabricate output"))

        val generic = ToolResult("c3", "linux_exec", false, "exit 127", "EXEC_ERROR")
        val repeated = FailureRecovery.advise(generic, call, null, 1, listOf(envAdvice.signature, "${call.name}|EXECUTION_ERROR|command=apt update"))
        assertFalse(repeated.shouldRetry)
    }

    @Test
    fun `local tool call parser handles fenced and plain json tool calls`() {
        val fenced = """
            I will inspect the workspace first.
            ```tool_code
            {"tool": "linux_exec", "arguments": {"command": "ls -la /workspace"}}
            ```
        """.trimIndent()
        val call = LocalToolCallParser.parse(fenced, setOf("linux_exec", "linux_read_file"))
        assertNotNull(call)
        assertEquals("linux_exec", call!!.name)
        assertEquals("ls -la /workspace", call.arguments["command"])

        val escaped = """{"tool": "linux_write_file", "arguments": {"path": "/workspace/a\"b.txt", "content": "line\n2"}}"""
        val escapedCall = LocalToolCallParser.parse(escaped, setOf("linux_write_file"))
        assertNotNull(escapedCall)
        assertEquals("/workspace/a\"b.txt", escapedCall!!.arguments["path"])
        assertEquals("line\n2", escapedCall.arguments["content"])

        assertNull(LocalToolCallParser.parse("""{"tool": "unknown_tool", "arguments": {}}""", setOf("linux_exec")))
    }
}
