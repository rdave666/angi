package com.example.angi.context

import com.example.angi.domain.conversation.Message
import com.example.angi.domain.context.ContextBudget
import com.example.angi.domain.context.ContextManager
import com.example.angi.domain.memory.MemoryEntry
import com.example.angi.domain.memory.MemoryKind
import com.example.angi.domain.memory.MemoryService
import com.example.angi.domain.tools.ToolCall
import com.example.angi.domain.tools.ToolResult
import kotlinx.coroutines.runBlocking
import kotlin.math.min
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private fun user(id: String, text: String) = Message.User(id, "conv", 0L, text)

private fun assistant(id: String, text: String = "", toolCall: ToolCall? = null) =
    Message.Assistant(id, "conv", 0L, text, toolCall = toolCall)

private fun tool(
    id: String,
    output: String,
    isSuccess: Boolean = true,
    error: String? = null,
    callId: String = "call-$id"
) = Message.Tool(id, "conv", 0L, ToolResult(callId, "linux_exec", isSuccess, output, error))

private fun memory(id: String, content: String) =
    MemoryEntry(
        id = id,
        key = "key-$id",
        content = content,
        kind = MemoryKind.FACT,
        importance = 5,
        createdAt = 0L,
        updatedAt = 0L
    )

class ContextManagerTest {
    @Test
    fun toolOutputCompactionPreservesErrorLinesAndBoundsLength() = runBlocking {
        val manager = ContextManager(ContextBudget(maxToolOutputChars = 400))
        val output = buildString {
            append("START ".repeat(60)).append('\n')
            append("ERROR: failed to resolve dependency libQnnHtp.so\n")
            append("body ".repeat(60)).append('\n')
            append("END ".repeat(60))
        }
        val messages = listOf(tool("t1", output), user("u1", "what happened?"))

        val result = manager.prepare(messages, "You are ANGI", emptyList())
        val kept = result.messages.first() as Message.Tool

        assertTrue(kept.result.output.contains("[... truncated"))
        assertTrue(kept.result.output.contains("ERROR: failed to resolve dependency libQnnHtp.so"))
        assertTrue(kept.result.output.startsWith("START "))
        assertTrue(kept.result.output.length <= 400)
        assertEquals(1, result.compactedToolOutputs)
        assertEquals(0, result.droppedCount)
    }

    @Test
    fun oldestMessagesDroppedFirstInOrder() = runBlocking {
        val manager = ContextManager(ContextBudget(maxTokens = 200, reserveForGeneration = 100, recentMessageFloor = 2))
        val messages = (1..8).map { user("u$it", "Message number $it with enough content to consume tokens") }

        val result = manager.prepare(messages, "System", emptyList())

        assertTrue(result.droppedCount > 0)
        assertEquals("u8", (result.messages.last() as Message.User).id)
        assertEquals(result.messages.map { it.id }, result.messages.map { it.id }.sortedBy { it.substring(1).toInt() })
        assertTrue(result.estimatedTokens <= 300)
    }

    @Test
    fun lastUserMessageIsAlwaysPreserved() = runBlocking {
        val manager = ContextManager(ContextBudget(maxTokens = 107, reserveForGeneration = 100, recentMessageFloor = 1))
        val messages = listOf(
            user("u1", "x".repeat(300)),
            user("u2", "old user text"),
            user("u3", "Final user request")
        )

        val result = manager.prepare(messages, "", emptyList())

        assertEquals(listOf("u3"), result.messages.map { it.id })
        assertEquals(2, result.droppedCount)
    }

    @Test
    fun mostRecentToolFailureResultIsPreserved() = runBlocking {
        val manager = ContextManager(ContextBudget(maxTokens = 260, reserveForGeneration = 120, recentMessageFloor = 1))
        val messages = listOf(
            user("u1", "a".repeat(400)),
            tool("t-old", "b".repeat(400)),
            tool("t-err", "failure details", isSuccess = false, error = "EXIT_1"),
            assistant("a1", "I will retry"),
            user("u2", "Final question")
        )

        val result = manager.prepare(messages, "", emptyList())

        assertTrue(result.messages.any { it.id == "t-err" })
        assertTrue(result.messages.any { it.id == "u2" })
        assertFalse(result.messages.any { it.id == "u1" })
    }

    @Test
    fun budgetRespectedWithSystemMemoriesAndPlan() = runBlocking {
        val budget = ContextBudget(
            maxTokens = 900,
            reserveForGeneration = 200,
            maxToolOutputChars = 300,
            recentMessageFloor = 2
        )
        val manager = ContextManager(budget)
        val messages = (1..12).map { user("u$it", "Turn $it: " + "detail ".repeat(30)) } +
            tool("t1", "x".repeat(3000))
        val memories = (1..6).map { memory("m$it", "Remembered fact number $it with extra detail") }

        val result = manager.prepare(
            messages,
            "You are ANGI, an autonomous assistant.",
            memories,
            "Objective: ship memory subsystem"
        )

        assertTrue(result.estimatedTokens <= budget.maxTokens - budget.reserveForGeneration)
        assertTrue(result.planIncluded)
        assertTrue(result.includedMemoryIds.isNotEmpty())
        assertTrue(result.includedMemoryIds.size <= memories.size)
        assertTrue(memories.map { it.id }.containsAll(result.includedMemoryIds))
        assertEquals(result.includedMemoryIds, result.includedMemoryIds.distinct())
    }

    @Test
    fun recentMessageFloorAndIncludedMemoryIdsAreTruthful() = runBlocking {
        val budget = ContextBudget(maxTokens = 600, reserveForGeneration = 100, recentMessageFloor = 4)
        val manager = ContextManager(budget)
        val messages = (1..10).map { user("u$it", "Message $it " + "word ".repeat(40)) }
        val hugeMemories = (1..5).map { memory("m$it", "z".repeat(700)) }

        val result = manager.prepare(messages, "System", hugeMemories)

        assertTrue(result.includedMemoryIds.isNotEmpty())
        assertTrue(result.includedMemoryIds.size < hugeMemories.size)
        assertFalse(result.includedMemoryIds.contains("m5"))
        val memoryTokenCap = min((500 - manager.estimateTokens("System")) / 2, 512)
        assertTrue(
            manager.estimateTokens(
                MemoryService.formatBlock(hugeMemories.filter { it.id in result.includedMemoryIds })
            ) <= memoryTokenCap
        )
        for (i in 7..10) assertTrue(result.messages.any { it.id == "u$i" })
        assertTrue(result.estimatedTokens <= 500)
    }

    @Test
    fun emptyInputsProduceEmptyResultAndDeterministicTokenEstimate() = runBlocking {
        val manager = ContextManager()
        val result = manager.prepare(emptyList(), "Only system", emptyList(), null)

        assertTrue(result.messages.isEmpty())
        assertEquals(0, result.droppedCount)
        assertEquals(0, result.compactedToolOutputs)
        assertTrue(result.includedMemoryIds.isEmpty())
        assertFalse(result.planIncluded)
        assertEquals(0, manager.estimateTokens(""))
        assertEquals(1, manager.estimateTokens("a"))
        assertEquals(3, manager.estimateTokens("abcdefgh"))
    }

    @Test
    fun buildSystemPromptAssemblesMemoryPlanAndToolBoundaries() {
        val manager = ContextManager()
        val prompt = manager.buildSystemPrompt(
            "Base instructions.",
            listOf(memory("m1", "User prefers dark mode")),
            "Objective: ship offline memory",
            listOf("linux_exec", "linux_read_file")
        )

        assertTrue(prompt.contains("Base instructions."))
        assertTrue(prompt.contains("Available tools: linux_exec, linux_read_file"))
        assertTrue(prompt.contains("Persistent memory (verified/stated by user):"))
        assertTrue(prompt.contains("Do not invent memories; only use the entries listed."))
        assertTrue(prompt.contains("Active objective / plan:"))
        assertTrue(prompt.contains("ship offline memory"))
        assertEquals("", manager.buildSystemPrompt("", emptyList(), null, emptyList()))
    }

    @Test
    fun prepareIsDeterministicForIdenticalInputs() = runBlocking {
        val manager = ContextManager(ContextBudget(maxTokens = 500, reserveForGeneration = 150))
        val messages = listOf(
            user("u1", "a".repeat(200)),
            tool("t1", "b".repeat(400)),
            assistant("a1", "working on it"),
            user("u2", "final question")
        )
        val memories = listOf(memory("m1", "Project is ANGI"))

        val first = manager.prepare(messages, "System", memories, "Plan: finish")
        val second = manager.prepare(messages, "System", memories, "Plan: finish")

        assertEquals(first, second)
    }

    @Test
    fun toolCallAssistantAndResultAreDroppedAsPair() = runBlocking {
        val manager = ContextManager(ContextBudget(maxTokens = 220, reserveForGeneration = 100, recentMessageFloor = 0))
        val call = ToolCall("c1", "linux_exec", mapOf("command" to "echo hi"))
        val messages = listOf(
            assistant("a1", "calling tool", call),
            tool("t1", "b".repeat(400), callId = "c1"),
            user("u2", "final question")
        )

        val result = manager.prepare(messages, "", emptyList())

        assertFalse(result.messages.any { it.id == "a1" })
        assertFalse(result.messages.any { it.id == "t1" })
        assertEquals(listOf("u2"), result.messages.map { it.id })
        assertEquals(2, result.droppedCount)
    }
}
