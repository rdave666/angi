package com.example.angi.domain.agent

import com.example.angi.domain.tools.ToolCall

/**
 * Tolerant, bounded parser for tool calls produced by local GGUF models.
 * Supports fenced ```tool_code / ```json blocks and single-line JSON objects.
 * Pure Kotlin so it is unit-testable without Android framework mocks.
 */
object LocalToolCallParser {

    fun parse(text: String, availableToolNames: Set<String>): ToolCall? {
        if (text.isBlank() || availableToolNames.isEmpty()) return null
        val candidates = mutableListOf<String>()
        Regex("```(?:tool_code|json)?\\s*([\\s\\S]*?)```", RegexOption.IGNORE_CASE)
            .findAll(text).forEach { match -> candidates.add(match.groupValues[1].trim()) }
        Regex("\\{\\s*\"tool\"\\s*:\\s*\"[^\"]+\"[\\s\\S]{0,4000}?\\}", RegexOption.IGNORE_CASE)
            .findAll(text).forEach { match -> candidates.add(match.value) }
        for (candidate in candidates) {
            var parsed = parseObject(candidate)
            if (parsed == null) {
                // The candidate regex may truncate a single-line JSON object; parse from the full text.
                parsed = parseObject(text)
            }
            if (parsed == null) continue
            val name = parsed["tool"] as? String ?: continue
            if (name !in availableToolNames) continue
            val args = (parsed["arguments"] as? Map<*, *>)?.mapKeys { it.key.toString() }.orEmpty()
            return ToolCall(
                id = "call_${System.currentTimeMillis()}_${name}",
                name = name,
                arguments = args
            )
        }
        return null
    }

    /** Minimal JSON object parser supporting strings, numbers, booleans, null, objects and arrays. */
    private fun parseObject(input: String): Map<String, Any?>? {
        val start = input.indexOf('{')
        if (start < 0) return null
        val parser = JsonReader(input, start)
        return parser.readValue() as? Map<String, Any?>
    }

    private class JsonReader(private val src: String, private var pos: Int) {
        fun readValue(): Any? {
            skipWhitespace()
            if (pos >= src.length) return null
            return when (src[pos]) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> readString()
                't' -> readLiteral("true", true)
                'f' -> readLiteral("false", false)
                'n' -> readLiteral("null", null)
                else -> readNumber()
            }
        }

        private fun readObject(): Map<String, Any?>? {
            pos++ // {
            val result = linkedMapOf<String, Any?>()
            skipWhitespace()
            if (pos < src.length && src[pos] == '}') { pos++; return result }
            while (pos < src.length) {
                skipWhitespace()
                if (pos >= src.length || src[pos] != '"') return null
                val key = readString() ?: return null
                skipWhitespace()
                if (pos >= src.length || src[pos] != ':') return null
                pos++
                val value = readValue()
                result[key] = value
                skipWhitespace()
                if (pos < src.length && src[pos] == ',') { pos++; continue }
                if (pos < src.length && src[pos] == '}') { pos++; return result }
                return null
            }
            return null
        }

        private fun readArray(): List<Any?>? {
            pos++ // [
            val result = mutableListOf<Any?>()
            skipWhitespace()
            if (pos < src.length && src[pos] == ']') { pos++; return result }
            while (pos < src.length) {
                result.add(readValue())
                skipWhitespace()
                if (pos < src.length && src[pos] == ',') { pos++; continue }
                if (pos < src.length && src[pos] == ']') { pos++; return result }
                return null
            }
            return null
        }

        private fun readString(): String? {
            if (pos >= src.length || src[pos] != '"') return null
            pos++
            val sb = StringBuilder()
            while (pos < src.length) {
                val ch = src[pos++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= src.length) return null
                        val esc = src[pos++]
                        when (esc) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'u' -> {
                                if (pos + 4 > src.length) return null
                                val hex = src.substring(pos, pos + 4)
                                pos += 4
                                sb.append(hex.toIntOrNull(16)?.toChar() ?: '?')
                            }
                            else -> sb.append(esc)
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            return null
        }

        private fun readLiteral(literal: String, value: Any?): Any? {
            if (src.startsWith(literal, pos)) {
                pos += literal.length
                return value
            }
            pos++
            return null
        }

        private fun readNumber(): Any? {
            val start = pos
            while (pos < src.length && (src[pos].isDigit() || src[pos] == '-' || src[pos] == '.' || src[pos] == 'e' || src[pos] == 'E' || src[pos] == '+' || src[pos] == ',' || src[pos] == '}' || src[pos] == ']')) {
                if (src[pos] == ',' || src[pos] == '}' || src[pos] == ']') break
                pos++
            }
            val raw = src.substring(start, pos)
            return raw.toDoubleOrNull()
        }

        private fun skipWhitespace() {
            while (pos < src.length && src[pos].isWhitespace()) pos++
        }
    }
}
