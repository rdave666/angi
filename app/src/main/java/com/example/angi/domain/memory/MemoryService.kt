package com.example.angi.domain.memory

import com.example.angi.data.db.MemoryDao
import com.example.angi.data.db.MemoryEntity
import kotlin.math.exp
import kotlin.math.min
import java.util.UUID
import kotlin.math.ln

/**
 * Pure-Kotlin persistent memory engine. No Android or org.json dependencies so it is
 * directly unit-testable on the JVM; [MemoryDao] is the only storage boundary.
 */
class MemoryService(
    private val dao: MemoryDao,
    private val maxMemories: Int = 200
) {
    companion object {
        private const val DAY_MS = 86_400_000L
        private const val MAX_CONTENT_LENGTH = 400
        private const val MAX_USER_EXTRACTIONS = 4
        private const val MAX_ASSISTANT_EXTRACTIONS = 3
        private const val MAX_LLM_ITEMS = 20
        private const val MAX_PROMPT_ENTRIES = 16
        private const val MAX_PROMPT_CONTENT_LENGTH = 180

        private val STOPWORDS = setOf(
            "the", "a", "an", "and", "or", "but", "is", "are", "was", "were", "be", "been",
            "being", "to", "of", "in", "on", "at", "for", "with", "by", "from", "as", "it",
            "its", "this", "that", "these", "those", "i", "me", "my", "we", "our", "you",
            "your", "he", "she", "they", "them", "his", "her", "their", "do", "does", "did",
            "can", "could", "should", "would", "will", "shall", "may", "might", "must",
            "have", "has", "had", "not", "no", "so", "if", "then", "than", "into", "about",
            "over", "under", "out", "up", "down", "off", "again", "very", "just", "also",
            "please", "what", "which", "who", "when", "where", "why", "how", "there", "here",
            "all", "any", "some", "each", "more", "most", "other", "such", "only", "own",
            "same", "too", "tell", "give", "show", "make", "let"
        )

        private val TOKEN_REGEX = Regex("[a-z0-9]+")
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val PUNCTUATION_REGEX = Regex("[^\\p{L}\\p{N}\\s]")
        private val SENTENCE_SPLIT = Regex("(?<=[.!?])\\s+|\\n+")
        private val MEMORY_PREFIX = Regex(
            "^(?:please\\s+)?(?:(?:remember|note|keep in mind|don't forget|do not forget)\\s+)(?:that\\s+)?",
            RegexOption.IGNORE_CASE
        )
        private val LESSON_PREFIX = Regex(
            "^(?:(?:verified|learned|result)\\s*:\\s*|(?:verified|learned)\\s+(?:that\\s+)?)",
            RegexOption.IGNORE_CASE
        )

        private val QUESTION_STARTS = setOf(
            "what", "which", "who", "whom", "whose", "when", "where", "why", "how", "is",
            "are", "was", "were", "do", "does", "did", "can", "could", "should", "would",
            "will", "shall", "may", "might", "have", "has", "had", "tell", "explain",
            "describe", "define", "summarize", "list"
        )
        private val COMMAND_VERBS = setOf(
            "run", "execute", "exec", "ls", "cd", "cat", "grep", "find", "mkdir", "rm",
            "cp", "mv", "echo", "git", "python", "python3", "bash", "sh", "sudo", "apt",
            "install", "uninstall", "download", "fetch", "curl", "wget", "check", "test",
            "build", "compile", "open", "close", "start", "stop", "restart", "send",
            "read", "write", "edit", "delete", "remove", "create", "fix", "search", "print"
        )

        internal fun normalizeKey(raw: String): String =
            PUNCTUATION_REGEX.replace(raw.lowercase(), " ")
                .trim()
                .let { WHITESPACE_REGEX.replace(it, " ") }

        internal fun tokenize(text: String): List<String> {
            val matches = TOKEN_REGEX.findAll(text.lowercase())
                .map { it.value }
                .filter { it.length >= 3 && it !in STOPWORDS }
            return matches.distinct().toList()
        }

        private fun cleanStatement(raw: String): String =
            WHITESPACE_REGEX.replace(raw.trim(), " ")
                .trimEnd('.', '!', ',', ';', ':')
                .take(MAX_CONTENT_LENGTH)
                .trim()

        private fun recencyFactor(updatedAt: Long, now: Long): Double {
            val ageDays = (now - updatedAt).coerceAtLeast(0L) / DAY_MS.toDouble()
            return exp(-ageDays / 30.0)
        }

        /** Builds the bounded memory block used by both [formatForPrompt] and ContextManager. */
        fun formatBlock(entries: List<MemoryEntry>): String {
            if (entries.isEmpty()) return ""
            val lines = entries.take(MAX_PROMPT_ENTRIES).map { entry ->
                val content = WHITESPACE_REGEX.replace(entry.content.trim(), " ")
                    .take(MAX_PROMPT_CONTENT_LENGTH)
                "- [${entry.kind.name}] $content"
            }
            return buildString {
                append("Persistent memory (verified/stated by user):\n")
                append(lines.joinToString("\n"))
                append("\nDo not invent memories; only use the entries listed.")
            }
        }
    }

    /** Inserts or upserts by normalized dedupe key, then enforces the [maxMemories] cap. */
    suspend fun remember(candidate: MemoryCandidate, conversationId: String? = null): MemoryEntry {
        val content = cleanStatement(candidate.content)
        require(content.isNotBlank()) { "Memory content must not be blank" }
        val key = normalizeKey(candidate.key?.takeIf { it.isNotBlank() } ?: content)
        require(key.isNotBlank()) { "Memory key must not be blank" }
        val importance = candidate.importance.coerceIn(1, 10)
        val now = System.currentTimeMillis()
        val existing = dao.getByKey(key)

        val entry = if (existing != null) {
            val previous = MemoryEntry.fromEntity(existing)
            previous.copy(
                key = key,
                content = content,
                kind = candidate.kind,
                importance = importance,
                sourceConversationId = conversationId ?: previous.sourceConversationId,
                updatedAt = now
            )
        } else {
            MemoryEntry(
                id = UUID.randomUUID().toString(),
                key = key,
                content = content,
                kind = candidate.kind,
                importance = importance,
                sourceConversationId = conversationId,
                createdAt = now,
                updatedAt = now,
                useCount = 0,
                lastUsedAt = 0L
            )
        }

        if (existing != null) dao.update(entry.toEntity()) else dao.insert(entry.toEntity())
        enforceCap(protectedId = entry.id)
        return entry
    }

    /** Deterministically extracts durable user facts, preferences, rules and objectives. */
    suspend fun extractFromUserText(text: String, conversationId: String? = null): List<MemoryEntry> {
        val normalized = WHITESPACE_REGEX.replace(text.trim(), " ")
        if (normalized.isBlank()) return emptyList()

        val candidates = LinkedHashMap<String, MemoryCandidate>()
        for (rawSentence in normalized.split(SENTENCE_SPLIT)) {
            val sentence = rawSentence.trim()
            if (sentence.isBlank()) continue

            val memoryPrefix = MEMORY_PREFIX.find(sentence)
            if (memoryPrefix != null) {
                val remainder = sentence.substring(memoryPrefix.range.last + 1).trim()
                val value = cleanStatement(remainder)
                if (value.length >= 2) {
                    val parsed = parseDurableSentence(value)
                    val candidate = parsed?.copy(importance = 8)
                        ?: MemoryCandidate(content = value, kind = MemoryKind.FACT, importance = 7)
                    candidates.putIfAbsent(normalizeKey(candidate.key ?: candidate.content), candidate)
                }
                continue
            }

            if (isQuestionOrCommand(sentence)) continue
            val candidate = parseDurableSentence(sentence) ?: continue
            candidates.putIfAbsent(normalizeKey(candidate.key ?: candidate.content), candidate)
            if (candidates.size >= MAX_USER_EXTRACTIONS) break
        }

        return candidates.values.take(MAX_USER_EXTRACTIONS).map { remember(it, conversationId) }
    }

    /** Extracts verified lessons/results only when the assistant text explicitly marks them. */
    suspend fun extractFromAssistantText(text: String, conversationId: String? = null): List<MemoryEntry> {
        if (text.isBlank()) return emptyList()
        val candidates = LinkedHashMap<String, MemoryCandidate>()
        for (rawSentence in text.split(SENTENCE_SPLIT)) {
            val sentence = rawSentence.trim()
            val lower = sentence.lowercase()
            if (!lower.contains("verified") && !lower.contains("learned") && !lower.contains("result:")) {
                continue
            }
            val value = cleanStatement(LESSON_PREFIX.replace(sentence, ""))
            if (value.length < 3 || value.lowercase() in setOf("verified", "learned", "result", "true", "yes")) {
                continue
            }
            val candidate = MemoryCandidate(
                content = value,
                kind = MemoryKind.LESSON,
                importance = 6,
                key = "lesson $value"
            )
            candidates.putIfAbsent(normalizeKey(candidate.key ?: value), candidate)
            if (candidates.size >= MAX_ASSISTANT_EXTRACTIONS) break
        }
        return candidates.values.map { remember(it, conversationId) }
    }

    /** Tolerant minimal JSON-array parser for optional LLM-produced memory candidates. */
    suspend fun applyLlmExtraction(rawJsonArray: String, conversationId: String? = null): List<MemoryEntry> {
        if (rawJsonArray.isBlank()) return emptyList()
        val saved = LinkedHashMap<String, MemoryEntry>()
        for (element in splitJsonArrayElements(rawJsonArray).take(MAX_LLM_ITEMS)) {
            val fields = runCatching {
                val trimmed = element.trim()
                if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
                    parseJsonFields(trimmed.substring(1, trimmed.length - 1))
                } else {
                    emptyMap()
                }
            }.getOrDefault(emptyMap())
            val content = cleanStatement(fields["content"] ?: continue)
            if (content.length < 3) continue
            val kind = fields["kind"]?.let { raw ->
                runCatching { MemoryKind.valueOf(raw.trim().uppercase()) }.getOrNull()
            } ?: MemoryKind.FACT
            val importance = (fields["importance"]?.trim()?.toDoubleOrNull() ?: 5.0)
                .toInt().coerceIn(1, 10)
            val key = fields["key"]?.takeIf { it.isNotBlank() }
            val entry = remember(MemoryCandidate(content, kind, importance, key), conversationId)
            saved[entry.key] = entry
        }
        return saved.values.toList()
    }

    /**
     * Scores stored memories by token overlap, importance, exponential recency decay and usage,
     * then bumps useCount/lastUsedAt for the returned entries. Ordering is deterministic.
     */
    suspend fun recall(query: String, limit: Int = 8, minImportance: Int = 1): MemoryRecallResult {
        val queryTokens = tokenize(query)
        val cap = limit.coerceAtLeast(0)
        if (cap == 0 || queryTokens.isEmpty()) return MemoryRecallResult(emptyList(), emptyList())

        val now = System.currentTimeMillis()
        val scored = dao.getAll()
            .map { MemoryEntry.fromEntity(it) }
            .filter { it.importance >= minImportance }
            .mapNotNull { entry ->
                val entryTokens = tokenize("${entry.key} ${entry.content}").toSet()
                val overlap = queryTokens.filter { it in entryTokens }
                if (overlap.isEmpty()) return@mapNotNull null
                val overlapRatio = overlap.size.toDouble() / queryTokens.size
                val importanceScore = (entry.importance / 10.0) * 2.0
                val recencyScore = recencyFactor(entry.updatedAt, now)
                val usageScore = 1.0 + ln(1.0 + entry.useCount.coerceAtLeast(0).toDouble()) * 0.05
                val score = overlapRatio * 4.0 + importanceScore + recencyScore + usageScore * 0.25
                Triple(entry, score, overlap.toSet())
            }
            .sortedWith(
                compareByDescending<Triple<MemoryEntry, Double, Set<String>>> { it.second }
                    .thenByDescending { it.first.importance }
                    .thenByDescending { it.first.updatedAt }
                    .thenBy { it.first.id }
            )
            .take(cap)

        val updated = scored.map { (entry, _, _) ->
            val bumped = entry.copy(useCount = entry.useCount + 1, lastUsedAt = now)
            dao.update(bumped.toEntity())
            bumped
        }
        val matched = queryTokens.filter { token -> updated.any { (_, _, overlaps) -> token in overlaps } }
        return MemoryRecallResult(updated, matched)
    }

    suspend fun getAllMemories(): List<MemoryEntry> = dao.getAll().map { MemoryEntry.fromEntity(it) }

    suspend fun deleteMemory(id: String) = dao.deleteById(id)

    suspend fun clearAll() = dao.deleteAll()

    suspend fun deleteForConversation(id: String) = dao.deleteByConversation(id)

    suspend fun addLesson(content: String, conversationId: String? = null): MemoryEntry =
        remember(MemoryCandidate(content, MemoryKind.LESSON, 6), conversationId)

    /** Compact, bounded prompt block. Empty list produces an empty string. */
    fun formatForPrompt(entries: List<MemoryEntry>): String = formatBlock(entries)

    private suspend fun enforceCap(protectedId: String? = null) {
        val cap = maxMemories.coerceAtLeast(1)
        val all = dao.getAll()
        val excess = all.size - cap
        if (excess <= 0) return
        val now = System.currentTimeMillis()
        val ranked = all.sortedWith(
            compareBy<MemoryEntity> { entity ->
                val entry = MemoryEntry.fromEntity(entity)
                entry.importance * recencyFactor(entry.updatedAt, now)
            }.thenBy { it.updatedAt }.thenBy { it.id }
        )
        val candidates = ranked.filter { it.id != protectedId } + ranked.filter { it.id == protectedId }
        candidates.take(excess).forEach { dao.delete(it) }
    }

    private fun isQuestionOrCommand(sentence: String): Boolean {
        val lower = sentence.trim().lowercase()
        if (lower.endsWith("?")) return true
        val firstWord = lower.substringBefore(' ')
        return firstWord in QUESTION_STARTS || firstWord in COMMAND_VERBS ||
            lower.startsWith("can you ") || lower.startsWith("could you ") ||
            lower.startsWith("would you ") || lower.startsWith("will you ")
    }

    private fun parseDurableSentence(sentence: String): MemoryCandidate? {
        val trimmed = sentence.trim()
        CallMeRegex.find(trimmed)?.let { m ->
            val value = cleanStatement(m.groupValues[1])
            if (value.length >= 2) {
                return MemoryCandidate("User's name is $value", MemoryKind.FACT, 7, "user name")
            }
        }
        NameIsRegex.find(trimmed)?.let { m ->
            val value = cleanStatement(m.groupValues[1])
            if (value.length >= 2) {
                return MemoryCandidate("User's name is $value", MemoryKind.FACT, 7, "user name")
            }
        }
        ObjectiveRegex.find(trimmed)?.let { m ->
            val value = cleanStatement(m.groupValues[1])
            if (value.length >= 3) {
                return MemoryCandidate(
                    "Objective: $value",
                    MemoryKind.OBJECTIVE,
                    7,
                    "objective $value"
                )
            }
        }
        WorkingOnRegex.find(trimmed)?.let { m ->
            val value = cleanStatement(m.groupValues[1]).removePrefix("to ")
            if (value.length >= 3) {
                return MemoryCandidate(
                    "Objective: $value",
                    MemoryKind.OBJECTIVE,
                    7,
                    "objective $value"
                )
            }
        }
        PreferRegex.find(trimmed)?.let { m ->
            val value = cleanStatement(m.groupValues[1])
            if (value.length >= 2) {
                return MemoryCandidate("I prefer $value", MemoryKind.PREFERENCE, 6, "preference $value")
            }
        }
        DislikeRegex.find(trimmed)?.let { m ->
            val value = cleanStatement(m.groupValues[1])
            if (value.length >= 2) {
                return MemoryCandidate("I avoid $value", MemoryKind.PREFERENCE, 6, "preference avoid $value")
            }
        }
        AlwaysNeverRegex.find(trimmed)?.let { m ->
            val mode = m.groupValues[1].lowercase()
            val value = cleanStatement(m.groupValues[2])
            if (value.length >= 2) {
                val capitalized = mode.replaceFirstChar { it.uppercase() }
                return MemoryCandidate(
                    "$capitalized $value",
                    MemoryKind.PREFERENCE,
                    7,
                    "rule $mode $value"
                )
            }
        }
        FromNowOnRegex.find(trimmed)?.let { m ->
            val value = cleanStatement(m.groupValues[1])
            if (value.length >= 2) {
                return MemoryCandidate(
                    "From now on, $value",
                    MemoryKind.PREFERENCE,
                    7,
                    "rule $value"
                )
            }
        }
        MyPropertyRegex.find(trimmed)?.let { m ->
            val subject = cleanStatement(m.groupValues[1])
            val value = cleanStatement(m.groupValues[2])
            if (subject.length >= 2 && value.length >= 2) {
                return MemoryCandidate(
                    "My $subject is $value",
                    MemoryKind.FACT,
                    5,
                    "my $subject"
                )
            }
        }
        return null
    }

    private fun splitJsonArrayElements(raw: String): List<String> {
        val start = raw.indexOf('[')
        if (start < 0) return emptyList()
        val elements = mutableListOf<String>()
        var depth = 0
        var inString = false
        var escaped = false
        var elementStart = -1
        for (i in start until raw.length) {
            val c = raw[i]
            if (inString) {
                if (escaped) escaped = false
                else when (c) {
                    '\\' -> escaped = true
                    '"' -> inString = false
                }
                continue
            }
            when (c) {
                '"' -> inString = true
                '[' -> depth++
                '{' -> {
                    if (depth == 1 && elementStart < 0) elementStart = i
                    depth++
                }
                '}' -> {
                    depth--
                    if (depth == 1 && elementStart >= 0) {
                        elements.add(raw.substring(elementStart, i + 1))
                        elementStart = -1
                    }
                }
                ']' -> {
                    depth--
                    if (depth == 0) {
                        if (elementStart >= 0) elements.add(raw.substring(elementStart, i))
                        return elements
                    }
                }
                ',' -> if (depth == 1 && elementStart >= 0) {
                    elements.add(raw.substring(elementStart, i))
                    elementStart = -1
                }
            }
        }
        return elements
    }

    private fun parseJsonFields(objectText: String): Map<String, String> {
        val fields = mutableMapOf<String, String>()
        var i = 0
        while (i < objectText.length) {
            while (i < objectText.length && (objectText[i].isWhitespace() || objectText[i] == ',')) i++
            if (i >= objectText.length || objectText[i] != '"') {
                i = skipToNextJsonField(objectText, i)
                continue
            }
            val keyRead = readJsonString(objectText, i) ?: break
            val key = keyRead.first.lowercase()
            i = keyRead.second
            while (i < objectText.length && objectText[i].isWhitespace()) i++
            if (i >= objectText.length || objectText[i] != ':') {
                i = skipToNextJsonField(objectText, i)
                continue
            }
            i++
            while (i < objectText.length && objectText[i].isWhitespace()) i++
            val valueStart = i
            if (i < objectText.length && objectText[i] == '"') {
                val valueRead = readJsonString(objectText, i) ?: break
                fields[key] = valueRead.first
                i = valueRead.second
            } else {
                var nested = 0
                var inString = false
                var escaped = false
                while (i < objectText.length) {
                    val c = objectText[i]
                    if (inString) {
                        if (escaped) escaped = false
                        else when (c) {
                            '\\' -> escaped = true
                            '"' -> inString = false
                        }
                    } else when (c) {
                        '"' -> inString = true
                        '{', '[' -> nested++
                        '}', ']' -> if (nested == 0) break else nested--
                        ',' -> if (nested == 0) break
                    }
                    i++
                }
                fields[key] = objectText.substring(valueStart, i).trim()
            }
        }
        return fields
    }

    private fun skipToNextJsonField(text: String, from: Int): Int {
        var i = from
        var nested = 0
        var inString = false
        var escaped = false
        while (i < text.length) {
            val c = text[i]
            if (inString) {
                if (escaped) escaped = false
                else when (c) {
                    '\\' -> escaped = true
                    '"' -> inString = false
                }
            } else when (c) {
                '"' -> inString = true
                '{', '[' -> nested++
                '}', ']' -> if (nested > 0) nested--
                ',' -> if (nested == 0) return i + 1
            }
            i++
        }
        return i
    }

    private fun readJsonString(text: String, start: Int): Pair<String, Int>? {
        if (start >= text.length || text[start] != '"') return null
        var i = start + 1
        val sb = StringBuilder()
        while (i < text.length) {
            val c = text[i]
            if (c == '"') return sb.toString() to i + 1
            if (c == '\\') {
                if (i + 1 >= text.length) return null
                val next = text[i + 1]
                when (next) {
                    '"' -> sb.append('"')
                    '\\' -> sb.append('\\')
                    '/' -> sb.append('/')
                    'b' -> sb.append('\b')
                    'f' -> sb.append('\u000C')
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    'u' -> {
                        val hex = text.substring(i + 2, min(i + 6, text.length))
                        val code = hex.toIntOrNull(16)
                        if (code != null) sb.append(code.toChar()) else sb.append("\\u").append(hex)
                        i += 2 + hex.length
                        continue
                    }
                    else -> sb.append('\\').append(next)
                }
                i += 2
            } else {
                sb.append(c)
                i++
            }
        }
        return null
    }
}

private val CallMeRegex = Regex("^call me\\s+(.+)$", RegexOption.IGNORE_CASE)
private val NameIsRegex = Regex("^(?:my name is|i am called|i'm called)\\s+(.+)$", RegexOption.IGNORE_CASE)
private val ObjectiveRegex = Regex(
    "^(?:(?:my )?goal|(?:my )?objective)\\s*(?::|is)\\s*(?:to\\s+)?(.+)$",
    RegexOption.IGNORE_CASE
)
private val WorkingOnRegex = Regex(
    "^(?:i(?:'m| am) (?:working on|building|developing|creating)|i want to)\\s+(.+)$",
    RegexOption.IGNORE_CASE
)
private val PreferRegex = Regex("^i (?:prefer|like|love|enjoy)\\s+(.+)$", RegexOption.IGNORE_CASE)
private val DislikeRegex = Regex(
    "^(?:i (?:do not|don't) (?:like|prefer)|i (?:dislike|hate|avoid))\\s+(.+)$",
    RegexOption.IGNORE_CASE
)
private val AlwaysNeverRegex = Regex("^(always|never)\\s+(.+)$", RegexOption.IGNORE_CASE)
private val FromNowOnRegex = Regex("^from now on,?\\s+(.+)$", RegexOption.IGNORE_CASE)
private val MyPropertyRegex = Regex(
    "^my\\s+([a-z][a-z0-9 _-]{0,40}?)\\s+(?:is|:)\\s+(.+)$",
    RegexOption.IGNORE_CASE
)
