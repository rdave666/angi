package com.example.angi.domain.context

import com.example.angi.domain.conversation.Message
import com.example.angi.domain.memory.MemoryEntry
import com.example.angi.domain.memory.MemoryService
import kotlin.math.ceil
import kotlin.math.min

data class ContextBudget(
    val maxTokens: Int = 2048,
    val reserveForGeneration: Int = 512,
    val maxToolOutputChars: Int = 1200,
    val recentMessageFloor: Int = 4
)

data class ContextWindowResult(
    val messages: List<Message>,
    val estimatedTokens: Int,
    val droppedCount: Int,
    val compactedToolOutputs: Int,
    val includedMemoryIds: List<String>,
    val planIncluded: Boolean
)

/**
 * Deterministic context assembly: compacts tool output, preserves the last user message and
 * recent tool failures, and fits the remaining history into the configured generation budget.
 */
class ContextManager(val budget: ContextBudget = ContextBudget()) {
    companion object {
        private const val MIN_TOOL_CHARS = 80
        private const val MAX_MEMORIES_IN_PROMPT = 16
        private const val MAX_MEMORY_TOKENS = 512
        private const val MAX_PLAN_CHARS = 2000
        private const val MAX_TOOL_NAMES = 40

        private val ERROR_MARKERS = listOf(
            "error", "exception", "failed", "failure", "fatal", "denied", "traceback",
            "exit code", "panic"
        )
    }

    /**
     * Deterministic heuristic estimate: ceil(characters / 3.5), minimum 1 token for
     * non-empty text. Approximates typical English/code tokenization without a tokenizer.
     */
    fun estimateTokens(text: String): Int =
        if (text.isEmpty()) 0 else ceil(text.length / 3.5).toInt().coerceAtLeast(1)

    suspend fun prepare(
        messages: List<Message>,
        systemInstruction: String,
        memories: List<MemoryEntry>,
        planText: String? = null
    ): ContextWindowResult {
        val plan = planText?.takeIf { it.isNotBlank() }
        val promptCeiling = budget.maxTokens - budget.reserveForGeneration
        val systemTokens = estimateTokens(systemInstruction)
        val planTokens = plan?.let { estimateTokens(it) } ?: 0
        val afterFixedText = (promptCeiling - systemTokens - planTokens).coerceAtLeast(0)
        val memoryTokenCap = min(afterFixedText / 2, MAX_MEMORY_TOKENS)

        val includedMemories = mutableListOf<MemoryEntry>()
        for (memory in memories.take(MAX_MEMORIES_IN_PROMPT)) {
            val expanded = includedMemories + memory
            val expandedTokens = estimateTokens(MemoryService.formatBlock(expanded))
            if (expandedTokens > memoryTokenCap) break
            includedMemories.add(memory)
        }
        val memoryTokens = estimateTokens(MemoryService.formatBlock(includedMemories))
        val fixedTokens = systemTokens + memoryTokens + planTokens
        val messageAllowance = (promptCeiling - fixedTokens).coerceAtLeast(0)

        var toolChars = budget.maxToolOutputChars.coerceAtLeast(MIN_TOOL_CHARS)
        val compactedIds = mutableSetOf<String>()
        var working = compactTools(messages, toolChars, compactedIds)

        var rounds = 0
        while (totalTokens(working) > messageAllowance && working.isNotEmpty() && rounds < 500) {
            rounds++
            val protected = criticalIndexes(working)
            val droppable = working.indices.firstOrNull {
                it !in protected && !pairedWithProtected(working, it, protected)
            }
            if (droppable != null) {
                val toDrop = dropGroup(working, droppable, protected)
                working = working.filterIndexed { index, _ -> index !in toDrop }
                continue
            }
            // Only critical/floor messages remain: shrink tool output before considering drops.
            val smaller = toolChars / 2
            if (smaller >= MIN_TOOL_CHARS && smaller < toolChars) {
                toolChars = smaller
                working = compactTools(working, toolChars, compactedIds)
                continue
            }
            // Last resort when even the protected core exceeds the budget.
            // Drop a leading tool pair together rather than splitting it.
            val first = working.firstOrNull()
            val second = working.getOrNull(1)
            working = if (first is Message.Assistant && first.toolCall != null &&
                second is Message.Tool && second.result.callId == first.toolCall.id
            ) {
                working.drop(2)
            } else {
                working.drop(1)
            }
        }

        return ContextWindowResult(
            messages = working,
            estimatedTokens = fixedTokens + totalTokens(working),
            droppedCount = messages.size - working.size,
            compactedToolOutputs = working.count { it.id in compactedIds },
            includedMemoryIds = includedMemories.map { it.id },
            planIncluded = plan != null
        )
    }

    fun buildSystemPrompt(
        base: String,
        memories: List<MemoryEntry>,
        planText: String?,
        toolNames: List<String>
    ): String = buildString {
        append(base.trim())
        val names = toolNames.filter { it.isNotBlank() }.take(MAX_TOOL_NAMES)
        if (names.isNotEmpty()) {
            append("\n\nAvailable tools: ").append(names.joinToString(", "))
        }
        val memoryBlock = MemoryService.formatBlock(memories)
        if (memoryBlock.isNotEmpty()) {
            append("\n\n").append(memoryBlock)
        }
        val plan = planText?.trim()
        if (!plan.isNullOrBlank()) {
            append("\n\nActive objective / plan:\n")
            append(plan.take(MAX_PLAN_CHARS))
            append("\nFollow the active plan; verify results before claiming completion.")
        }
    }

    private fun totalTokens(messages: List<Message>): Int =
        messages.sumOf { estimateTokens(searchableText(it)) }

    private fun searchableText(message: Message): String = when (message) {
        is Message.User -> message.text
        is Message.Assistant -> buildString {
            append(message.text)
            message.toolCall?.let { call ->
                append(' ').append(call.name).append(' ').append(call.arguments.toString())
            }
        }
        is Message.Tool -> buildString {
            append(message.result.toolName).append(' ')
            append(message.result.output).append(' ')
            message.result.error?.let { append(it) }
        }
    }

    private fun compactTools(
        messages: List<Message>,
        maxChars: Int,
        compactedIds: MutableSet<String>
    ): List<Message> = messages.map { message ->
        if (message !is Message.Tool) return@map message
        val (output, changed) = compactOutput(message.result.output, maxChars)
        if (changed > 0) {
            compactedIds.add(message.id)
            message.copy(result = message.result.copy(output = output))
        } else {
            message
        }
    }

    /** Compacts long output to head + marker + tail while preserving error lines verbatim. */
    private fun compactOutput(output: String, maxChars: Int): Pair<String, Int> {
        if (output.length <= maxChars) return output to 0
        val errorLines = output.lineSequence()
            .filter { looksLikeErrorLine(it) }
            .map { it.take(200) }
            .distinct()
            .take(8)
            .toList()
        val errorPart = if (errorLines.isEmpty()) "" else
            "\n[preserved error lines]\n" + errorLines.joinToString("\n").take(maxChars / 3)
        val room = (maxChars - errorPart.length).coerceAtLeast(0)
        var headLen = (room * 0.45).toInt()
        var tailLen = room - headLen
        var result = output
        repeat(4) {
            val removed = (output.length - headLen - tailLen).coerceAtLeast(0)
            val marker = "[... truncated $removed chars ...]"
            val headTailCap = (maxChars - errorPart.length - marker.length).coerceAtLeast(0)
            val available = min(headLen + tailLen, headTailCap)
            headLen = available / 2
            tailLen = available - headLen
            result = buildString {
                append(output.take(headLen))
                append(marker)
                if (tailLen > 0) append(output.takeLast(tailLen))
                append(errorPart)
            }
        }
        if (result.length > maxChars) result = result.take(maxChars)
        return result to 1
    }

    private fun looksLikeErrorLine(line: String): Boolean {
        val lower = line.lowercase()
        return ERROR_MARKERS.any { lower.contains(it) }
    }

    private fun isToolFailure(message: Message): Boolean =
        message is Message.Tool && (!message.result.isSuccess || message.result.error != null)

    private fun criticalIndexes(messages: List<Message>): Set<Int> {
        val critical = mutableSetOf<Int>()
        messages.indexOfLast { it is Message.User }.takeIf { it >= 0 }?.let { critical.add(it) }
        messages.indices.filter { isToolFailure(messages[it]) }.forEach { critical.add(it) }
        val floorStart = (messages.size - budget.recentMessageFloor.coerceAtLeast(0)).coerceAtLeast(0)
        for (i in floorStart until messages.size) critical.add(i)
        return critical
    }

    /**
     * True when [index] is one half of a tool pair whose other half is protected
     * (critical). Such a message must never be dropped alone: dropping an
     * assistant call would orphan its critical tool result, and dropping a
     * harmless tool result would orphan a protected assistant call.
     */
    private fun pairedWithProtected(messages: List<Message>, index: Int, protected: Set<Int>): Boolean {
        val message = messages[index]
        return when (message) {
            is Message.Assistant -> {
                val callId = message.toolCall?.id
                callId != null && index + 1 < messages.size &&
                    (messages[index + 1] as? Message.Tool)?.result?.callId == callId &&
                    index + 1 in protected
            }
            is Message.Tool -> index - 1 >= 0 &&
                (messages[index - 1] as? Message.Assistant)?.toolCall?.id == message.result.callId &&
                index - 1 in protected
            else -> false
        }
    }

    /** Drops a tool-call assistant message together with its non-critical tool result (or vice versa). */
    private fun dropGroup(messages: List<Message>, index: Int, protected: Set<Int>): Set<Int> {
        // Defensive: never split a pair whose other half is critical.
        if (pairedWithProtected(messages, index, protected)) return emptySet()
        val drop = mutableSetOf(index)
        val message = messages[index]
        if (message is Message.Assistant) {
            val callId = message.toolCall?.id
            if (callId != null && index + 1 < messages.size) {
                val next = messages[index + 1]
                if (next is Message.Tool && next.result.callId == callId && index + 1 !in protected) {
                    drop.add(index + 1)
                }
            }
        } else if (message is Message.Tool && message.result.callId.isNotEmpty() && index - 1 >= 0) {
            val previous = messages[index - 1]
            if (previous is Message.Assistant && previous.toolCall?.id == message.result.callId &&
                index - 1 !in protected
            ) {
                drop.add(index - 1)
            }
        }
        return drop
    }
}
