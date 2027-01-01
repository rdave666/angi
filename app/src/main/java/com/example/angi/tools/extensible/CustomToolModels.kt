package com.example.angi.tools.extensible

import com.example.angi.domain.tools.ToolParameter
import java.net.URI
import java.net.URLEncoder
import java.util.Locale

enum class CustomToolKind { HTTP_REQUEST, SHELL_TEMPLATE }

/**
 * User-defined tool definition. Credentials (API keys, tokens) must never be
 * embedded in urlTemplate, allowedHosts, or commandTemplate; manifests are
 * plain files and are exported verbatim.
 */
data class CustomToolSpec(
    val name: String,
    val description: String,
    val kind: CustomToolKind,
    val parameters: Map<String, ToolParameter> = emptyMap(),
    val requiredParameters: List<String> = emptyList(),
    val urlTemplate: String? = null,
    val method: String = "GET",
    val allowedHosts: List<String> = emptyList(),
    val commandTemplate: String? = null,
    val requiresUserConfirmation: Boolean = false,
    val timeoutSeconds: Int = 20,
    val enabled: Boolean = true
)

object CustomToolValidator {

    private val NAME_REGEX = Regex("^[a-z][a-z0-9_]{2,39}$")
    private val PARAM_NAME_REGEX = Regex("^[a-zA-Z_][a-zA-Z0-9_]{0,39}$")
    private val HOST_REGEX = Regex("^[A-Za-z0-9.-]+$")
    private val PLACEHOLDER_REGEX = Regex("\\{([^{}]*)\\}")
    private val ALLOWED_METHODS = setOf("GET", "POST", "PUT", "DELETE", "PATCH")
    private val SHELL_FORBIDDEN = listOf(";", "&&", "||", "|", ">", "<", "`", "$(", "\${", "&", "\n", "\r")

    /** Names owned by ANGI's built-in Android/Linux tools; custom tools cannot shadow them. */
    private val RESERVED_NAMES = setOf(
        "share_text", "device_info", "web_fetch", "open_url",
        "linux_exec", "linux_process_status", "linux_process_output", "linux_process_kill",
        "linux_read_file", "linux_write_file", "linux_list_directory",
        "android_read_file", "android_write_file", "android_list_directory",
        "battery_status", "connectivity_status", "clipboard_write", "clipboard_read",
        "post_notification", "open_settings", "launch_app", "list_installed_apps",
        "speak_text", "toast_message"
    )

    /** Returns a human-readable validation error, or null when the spec is valid. */
    fun validate(spec: CustomToolSpec): String? {
        if (!NAME_REGEX.matches(spec.name)) {
            return "Invalid tool name '${spec.name}': must match ^[a-z][a-z0-9_]{2,39}$"
        }
        if (spec.name in RESERVED_NAMES) {
            return "Tool name '${spec.name}' is reserved by a built-in ANGI tool"
        }
        if (spec.description.isBlank()) {
            return "Tool '${spec.name}' requires a non-blank description"
        }
        for (key in spec.parameters.keys) {
            if (!PARAM_NAME_REGEX.matches(key)) {
                return "Invalid parameter name '$key' in tool '${spec.name}'"
            }
        }
        for (required in spec.requiredParameters) {
            if (required !in spec.parameters) {
                return "Required parameter '$required' is not declared in tool '${spec.name}'"
            }
        }
        if (spec.timeoutSeconds !in 1..120) {
            return "Tool '${spec.name}' timeoutSeconds must be in 1..120"
        }
        if (spec.method.uppercase(Locale.US) !in ALLOWED_METHODS) {
            return "Tool '${spec.name}' method '${spec.method}' is not in GET/POST/PUT/DELETE/PATCH"
        }
        for (host in spec.allowedHosts) {
            if (!HOST_REGEX.matches(host) || host.length > 253 || host.startsWith(".") || host.endsWith(".") || host.contains("..")) {
                return "Invalid allowed host '$host' in tool '${spec.name}'"
            }
        }

        return when (spec.kind) {
            CustomToolKind.HTTP_REQUEST -> validateHttp(spec)
            CustomToolKind.SHELL_TEMPLATE -> validateShell(spec)
        }
    }

    /** Returns the first validation error across a manifest, including duplicate names. */
    fun validateManifest(specs: List<CustomToolSpec>): String? {
        val seen = HashSet<String>()
        for (spec in specs) {
            validate(spec)?.let { return it }
            if (!seen.add(spec.name)) {
                return "Duplicate custom tool name '${spec.name}'"
            }
        }
        return null
    }

    private fun validateHttp(spec: CustomToolSpec): String? {
        val template = spec.urlTemplate?.takeIf { it.isNotBlank() }
            ?: return "HTTP tool '${spec.name}' requires urlTemplate"
        val placeholderError = checkPlaceholders(template, spec)
        if (placeholderError != null) return placeholderError
        if (spec.allowedHosts.isEmpty()) {
            return "HTTP tool '${spec.name}' requires a non-empty allowedHosts list"
        }
        val uri = probeUri(template) ?: return "HTTP tool '${spec.name}' has an invalid URL template"
        val scheme = uri.scheme?.lowercase(Locale.US)
        if (scheme != "http" && scheme != "https") {
            return "HTTP tool '${spec.name}' urlTemplate must use http:// or https://"
        }
        if (uri.userInfo != null) {
            return "HTTP tool '${spec.name}' urlTemplate must not contain userinfo credentials"
        }
        val host = uri.host ?: return "HTTP tool '${spec.name}' urlTemplate has no host"
        if (host.lowercase(Locale.US) !in spec.allowedHosts.map { it.lowercase(Locale.US) }) {
            return "HTTP tool '${spec.name}' host '$host' is not in allowedHosts"
        }
        return null
    }

    private fun validateShell(spec: CustomToolSpec): String? {
        val template = spec.commandTemplate?.takeIf { it.isNotBlank() }
            ?: return "Shell tool '${spec.name}' requires commandTemplate"
        val placeholderError = checkPlaceholders(template, spec)
        if (placeholderError != null) return placeholderError
        val withoutPlaceholders = template.replace(PLACEHOLDER_REGEX, "")
        if (withoutPlaceholders.any { it == '{' || it == '}' }) {
            return "Shell tool '${spec.name}' has an unmatched '{' or '}'"
        }
        for (token in SHELL_FORBIDDEN) {
            if (withoutPlaceholders.contains(token)) {
                return "Shell tool '${spec.name}' commandTemplate contains forbidden chaining/expansion '$token'"
            }
        }
        if (withoutPlaceholders.contains('$')) {
            return "Shell tool '${spec.name}' commandTemplate contains forbidden '\$' expansion outside placeholders"
        }
        return null
    }

    private fun checkPlaceholders(template: String, spec: CustomToolSpec): String? {
        if (Regex("\\{\\}").containsMatchIn(template)) {
            return "Tool '${spec.name}' has a malformed placeholder in its template"
        }
        val stripped = template.replace(PLACEHOLDER_REGEX, "")
        if (stripped.any { it == '{' || it == '}' }) {
            return "Tool '${spec.name}' has a malformed placeholder in its template"
        }
        for (match in PLACEHOLDER_REGEX.findAll(template)) {
            val key = match.groupValues[1]
            if (!PARAM_NAME_REGEX.matches(key)) {
                return "Tool '${spec.name}' has invalid placeholder '{$key}'"
            }
            if (key !in spec.parameters) {
                return "Tool '${spec.name}' placeholder '{$key}' is not a declared parameter"
            }
        }
        return null
    }

    private fun probeUri(template: String): URI? = runCatching {
        URI.create(template.replace(PLACEHOLDER_REGEX) { "PLACEHOLDER" })
    }.getOrNull()

    /**
     * Renders a validated HTTP urlTemplate with strict URL-encoding of each
     * {placeholder}. Returns null if validation or argument binding fails.
     */
    fun renderHttpUrl(spec: CustomToolSpec, arguments: Map<String, Any?>): String? {
        if (spec.kind != CustomToolKind.HTTP_REQUEST || validate(spec) != null) return null
        val template = spec.urlTemplate ?: return null
        val rendered = renderPlaceholders(template, spec, arguments) { value ->
            URLEncoder.encode(value, "UTF-8").replace("+", "%20")
        } ?: return null
        val uri = runCatching { URI.create(rendered) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.US)
        if (scheme != "http" && scheme != "https") return null
        if (uri.userInfo != null) return null
        val host = uri.host?.lowercase(Locale.US) ?: return null
        if (host !in spec.allowedHosts.map { it.lowercase(Locale.US) }) return null
        return rendered
    }

    /**
     * Renders a validated shell commandTemplate with POSIX single-quote escaping
     * ("'" -> "'\\''") for each {placeholder}. Returns null if validation or
     * argument binding fails.
     */
    fun renderShellCommand(spec: CustomToolSpec, arguments: Map<String, Any?>): String? {
        if (spec.kind != CustomToolKind.SHELL_TEMPLATE || validate(spec) != null) return null
        val template = spec.commandTemplate ?: return null
        return renderPlaceholders(template, spec, arguments) { value ->
            "'" + value.replace("'", "'\\''") + "'"
        }
    }

    private fun renderPlaceholders(
        template: String,
        spec: CustomToolSpec,
        arguments: Map<String, Any?>,
        escape: (String) -> String
    ): String? {
        var failed = false
        val result = template.replace(PLACEHOLDER_REGEX) { match ->
            val key = match.groupValues[1]
            val value = arguments[key]?.toString()
            if (key !in spec.parameters || value == null || value.contains('\u0000')) {
                failed = true
                return@replace match.value
            }
            escape(value)
        }
        return if (failed) null else result
    }

    /** Pure-Kotlin JSON manifest writer; never serializes credentials or unknown fields. */
    fun serialize(specs: List<CustomToolSpec>): String = writeJson(
        specs.map { spec ->
            linkedMapOf<String, Any?>(
                "name" to spec.name,
                "description" to spec.description,
                "kind" to spec.kind.name,
                "parameters" to spec.parameters.mapValues { (_, p) ->
                    linkedMapOf<String, Any?>("type" to p.type, "description" to p.description)
                },
                "requiredParameters" to spec.requiredParameters,
                "urlTemplate" to spec.urlTemplate,
                "method" to spec.method,
                "allowedHosts" to spec.allowedHosts,
                "commandTemplate" to spec.commandTemplate,
                "requiresUserConfirmation" to spec.requiresUserConfirmation,
                "timeoutSeconds" to spec.timeoutSeconds,
                "enabled" to spec.enabled
            )
        }
    )

    /** Parses a manifest array (or an object with a "tools" array) without validating rules. */
    fun deserialize(json: String): List<CustomToolSpec> {
        val parsed = JsonParser(json).parse()
        val array: List<*> = when (parsed) {
            is List<*> -> parsed
            is Map<*, *> -> (parsed["tools"] as? List<*>)
                ?: throw IllegalArgumentException("Manifest object must contain a 'tools' array")
            else -> throw IllegalArgumentException("Manifest root must be a JSON array")
        }
        return array.mapIndexed { index, entry ->
            val obj = entry as? Map<*, *>
                ?: throw IllegalArgumentException("Tool entry $index must be a JSON object")
            fun stringField(key: String, default: String = ""): String =
                (obj[key] as? String) ?: default
            fun boolField(key: String, default: Boolean = false): Boolean =
                obj[key] as? Boolean ?: default
            fun intField(key: String, default: Int): Int =
                (obj[key] as? Number)?.toInt() ?: default

            val kindName = stringField("kind")
            val kind = runCatching { CustomToolKind.valueOf(kindName) }.getOrElse {
                throw IllegalArgumentException("Invalid kind '$kindName' for tool entry $index")
            }
            @Suppress("UNCHECKED_CAST")
            val parameters = (obj["parameters"] as? Map<*, *>)?.mapNotNull { (key, value) ->
                val name = key as? String ?: return@mapNotNull null
                val paramObj = value as? Map<*, *> ?: return@mapNotNull null
                name to ToolParameter(
                    type = (paramObj["type"] as? String) ?: "string",
                    description = (paramObj["description"] as? String) ?: ""
                )
            }?.toMap() ?: emptyMap()

            CustomToolSpec(
                name = stringField("name"),
                description = stringField("description"),
                kind = kind,
                parameters = parameters,
                requiredParameters = (obj["requiredParameters"] as? List<*>)?.mapNotNull { it as? String } ?: emptyList(),
                urlTemplate = obj["urlTemplate"] as? String,
                method = stringField("method", "GET"),
                allowedHosts = (obj["allowedHosts"] as? List<*>)?.mapNotNull { it as? String } ?: emptyList(),
                commandTemplate = obj["commandTemplate"] as? String,
                requiresUserConfirmation = boolField("requiresUserConfirmation"),
                timeoutSeconds = intField("timeoutSeconds", 20),
                enabled = boolField("enabled", true)
            )
        }
    }

    /** Shared with SkillValidator (same package/module): minimal JSON writer. */
    internal fun writeJson(value: Any?): String = when (value) {
        null -> "null"
        is String -> quoteJson(value)
        is Boolean -> value.toString()
        is Number -> value.toString()
        is Map<*, *> -> value.entries.joinToString(",", "{", "}") { (k, v) ->
            quoteJson(k.toString()) + ":" + writeJson(v)
        }
        is Iterable<*> -> value.joinToString(",", "[", "]") { writeJson(it) }
        else -> quoteJson(value.toString())
    }

    internal fun quoteJson(raw: String): String = buildString {
        append('"')
        for (ch in raw) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                0x0C.toChar() -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> {
                    if (ch.code < 0x20) append("\\u%04x".format(Locale.US, ch.code))
                    else append(ch)
                }
            }
        }
        append('"')
    }

    /** Minimal recursive-descent JSON parser (pure Kotlin, no Android runtime dependency). */
    internal class JsonParser(private val input: String) {
        private var pos = 0

        fun parse(): Any? {
            skipWhitespace()
            val result = parseValue()
            skipWhitespace()
            if (pos != input.length) {
                throw IllegalArgumentException("Unexpected trailing JSON at position $pos")
            }
            return result
        }

        private fun parseValue(): Any? {
            skipWhitespace()
            if (pos >= input.length) throw IllegalArgumentException("Unexpected end of JSON")
            return when (input[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> expectLiteral("true", true)
                'f' -> expectLiteral("false", false)
                'n' -> expectLiteral("null", null)
                else -> parseNumber()
            }
        }

        private fun parseObject(): Map<String, Any?> {
            expect('{')
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (pos < input.length && input[pos] == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                val key = parseString()
                skipWhitespace()
                expect(':')
                map[key] = parseValue()
                skipWhitespace()
                if (pos >= input.length) throw IllegalArgumentException("Unterminated JSON object")
                when (input[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> throw IllegalArgumentException("Expected ',' or '}' at position $pos")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            expect('[')
            val list = ArrayList<Any?>()
            skipWhitespace()
            if (pos < input.length && input[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(parseValue())
                skipWhitespace()
                if (pos >= input.length) throw IllegalArgumentException("Unterminated JSON array")
                when (input[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> throw IllegalArgumentException("Expected ',' or ']' at position $pos")
                }
            }
        }

        private fun parseString(): String {
            expect('"')
            val sb = StringBuilder()
            while (pos < input.length) {
                val ch = input[pos++]
                when {
                    ch == '"' -> return sb.toString()
                    ch == '\\' -> {
                        if (pos >= input.length) throw IllegalArgumentException("Unterminated escape")
                        when (val esc = input[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append(0x0C.toChar())
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > input.length) throw IllegalArgumentException("Invalid unicode escape")
                                val hex = input.substring(pos, pos + 4)
                                val code = hex.toIntOrNull(16) ?: throw IllegalArgumentException("Invalid unicode escape '$hex'")
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> throw IllegalArgumentException("Invalid escape '\\$esc'")
                        }
                    }
                    ch.code < 0x20 -> throw IllegalArgumentException("Unescaped control character in string")
                    else -> sb.append(ch)
                }
            }
            throw IllegalArgumentException("Unterminated JSON string")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (pos < input.length && input[pos] == '-') pos++
            while (pos < input.length && input[pos].isDigit()) pos++
            var floating = false
            if (pos < input.length && input[pos] == '.') {
                floating = true
                pos++
                while (pos < input.length && input[pos].isDigit()) pos++
            }
            if (pos < input.length && (input[pos] == 'e' || input[pos] == 'E')) {
                floating = true
                pos++
                if (pos < input.length && (input[pos] == '+' || input[pos] == '-')) pos++
                while (pos < input.length && input[pos].isDigit()) pos++
            }
            val text = input.substring(start, pos)
            if (text.isEmpty() || text == "-") {
                throw IllegalArgumentException("Invalid number at position $start")
            }
            return if (floating) text.toDouble() else (text.toLongOrNull() ?: text.toDouble())
        }

        private fun expectLiteral(literal: String, value: Any?): Any? {
            if (!input.startsWith(literal, pos)) {
                throw IllegalArgumentException("Invalid JSON literal at position $pos")
            }
            pos += literal.length
            return value
        }

        private fun expect(char: Char) {
            if (pos >= input.length || input[pos] != char) {
                throw IllegalArgumentException("Expected '$char' at position $pos")
            }
            pos++
        }

        private fun skipWhitespace() {
            while (pos < input.length && input[pos].isWhitespace()) pos++
        }
    }
}

/** Convenience aliases for callers that prefer top-level functions. */
fun renderHttpUrl(spec: CustomToolSpec, arguments: Map<String, Any?>): String? =
    CustomToolValidator.renderHttpUrl(spec, arguments)

fun renderShellCommand(spec: CustomToolSpec, arguments: Map<String, Any?>): String? =
    CustomToolValidator.renderShellCommand(spec, arguments)
