package com.example.angi.tools.extensible

import java.util.Locale

/**
 * A user-installable skill: an instruction bundle (markdown body, in the
 * spirit of SKILL.md) plus zero or more bundled custom tools.
 *
 * Two install routes, both landing in [SkillRepository]:
 * 1. JSON import (Settings UI or manifest file):
 *    `{"skills":[{...}]}` or a bare array / single object. Each entry has
 *    id, name, description, instructions, triggerKeywords, alwaysActive,
 *    enabled, and `tools` (custom-tool specs in the CustomToolSpec format).
 * 2. Directory drop: `filesDir/skills/<id>/SKILL.md` with optional YAML-ish
 *    frontmatter (name:/description:) and an optional sibling `tools.json`
 *    manifest using the custom-tool format.
 *
 * Skills never execute code by themselves: instructions only enter the system
 * prompt, and bundled tools go through the same validation, host allowlists,
 * capability policy and confirmation rules as imported custom tools.
 */
data class SkillSpec(
    val id: String,
    val name: String,
    val description: String,
    val instructions: String = "",
    val triggerKeywords: List<String> = emptyList(),
    /** When true (or when no keywords are declared) instructions are always in the system prompt. */
    val alwaysActive: Boolean = false,
    val tools: List<CustomToolSpec> = emptyList(),
    val enabled: Boolean = true
) {
    /** Enabled spec whose tools are all valid; the only form allowed to register tools. */
    val registerableTools: List<CustomToolSpec>
        get() = if (enabled) tools.filter { CustomToolValidator.validate(it) == null } else emptyList()
}

object SkillValidator {

    private val ID_REGEX = Regex("^[a-z][a-z0-9_]{1,39}$")
    private val KEYWORD_REGEX = Regex("^[a-z0-9][a-z0-9 _-]{0,39}$")

    const val MAX_INSTRUCTIONS_CHARS = 12_000
    const val MAX_KEYWORDS = 32
    const val MAX_TOOLS_PER_SKILL = 16

    /** Returns a human-readable validation error, or null when the spec is valid. */
    fun validate(spec: SkillSpec): String? {
        if (!ID_REGEX.matches(spec.id)) {
            return "Invalid skill id '${spec.id}': must match ^[a-z][a-z0-9_]{1,39}$"
        }
        if (spec.name.isBlank() || spec.name.length > 80) {
            return "Skill '${spec.id}' requires a non-blank name of at most 80 characters"
        }
        if (spec.description.isBlank() || spec.description.length > 500) {
            return "Skill '${spec.id}' requires a non-blank description of at most 500 characters"
        }
        if (spec.instructions.length > MAX_INSTRUCTIONS_CHARS) {
            return "Skill '${spec.id}' instructions exceed $MAX_INSTRUCTIONS_CHARS characters"
        }
        if (spec.triggerKeywords.size > MAX_KEYWORDS) {
            return "Skill '${spec.id}' declares too many trigger keywords (max $MAX_KEYWORDS)"
        }
        for (keyword in spec.triggerKeywords) {
            if (!KEYWORD_REGEX.matches(keyword.lowercase(Locale.US))) {
                return "Skill '${spec.id}' has invalid trigger keyword '$keyword'"
            }
        }
        if (spec.tools.size > MAX_TOOLS_PER_SKILL) {
            return "Skill '${spec.id}' bundles too many tools (max $MAX_TOOLS_PER_SKILL)"
        }
        CustomToolValidator.validateManifest(spec.tools)?.let { toolError ->
            return "Skill '${spec.id}' bundles an invalid tool: $toolError"
        }
        return null
    }

    /** Returns the first validation error across a skill manifest, including duplicate ids. */
    fun validateManifest(specs: List<SkillSpec>): String? {
        val seen = HashSet<String>()
        for (spec in specs) {
            validate(spec)?.let { return it }
            if (!seen.add(spec.id)) {
                return "Duplicate skill id '${spec.id}'"
            }
        }
        return null
    }

    /** True when this skill's instructions belong in the prompt for [userText]. */
    fun isActiveFor(spec: SkillSpec, userText: String): Boolean {
        if (!spec.enabled) return false
        if (spec.alwaysActive || spec.triggerKeywords.isEmpty()) return true
        val haystack = userText.lowercase(Locale.US)
        return spec.triggerKeywords.any { keyword ->
            haystack.contains(keyword.lowercase(Locale.US))
        }
    }

    /** Pure-Kotlin JSON writer; tool specs are serialized in the custom-tool format. */
    fun serialize(specs: List<SkillSpec>): String = CustomToolValidator.writeJson(
        specs.map { spec ->
            linkedMapOf<String, Any?>(
                "id" to spec.id,
                "name" to spec.name,
                "description" to spec.description,
                "instructions" to spec.instructions,
                "triggerKeywords" to spec.triggerKeywords,
                "alwaysActive" to spec.alwaysActive,
                "enabled" to spec.enabled,
                "tools" to spec.tools.map { tool ->
                    linkedMapOf<String, Any?>(
                        "name" to tool.name,
                        "description" to tool.description,
                        "kind" to tool.kind.name,
                        "parameters" to tool.parameters.mapValues { (_, p) ->
                            linkedMapOf<String, Any?>("type" to p.type, "description" to p.description)
                        },
                        "requiredParameters" to tool.requiredParameters,
                        "urlTemplate" to tool.urlTemplate,
                        "method" to tool.method,
                        "allowedHosts" to tool.allowedHosts,
                        "commandTemplate" to tool.commandTemplate,
                        "requiresUserConfirmation" to tool.requiresUserConfirmation,
                        "timeoutSeconds" to tool.timeoutSeconds,
                        "enabled" to tool.enabled
                    )
                }
            )
        }
    )

    /**
     * Parses a skill manifest without validating rules: a bare array, an
     * object with a "skills" array, or a single skill object.
     */
    fun deserialize(json: String): List<SkillSpec> {
        val parsed = CustomToolValidator.JsonParser(json).parse()
        val array: List<*> = when (parsed) {
            is List<*> -> parsed
            is Map<*, *> -> when {
                parsed.containsKey("skills") -> parsed["skills"] as? List<*>
                    ?: throw IllegalArgumentException("Manifest 'skills' must be an array")
                parsed.containsKey("id") -> listOf(parsed)
                else -> throw IllegalArgumentException(
                    "Skill manifest object must contain a 'skills' array or be a single skill with an 'id'"
                )
            }
            else -> throw IllegalArgumentException("Skill manifest root must be a JSON array or object")
        }
        return array.mapIndexed { index, entry ->
            val obj = entry as? Map<*, *>
                ?: throw IllegalArgumentException("Skill entry $index must be a JSON object")
            fun stringField(key: String, default: String = ""): String =
                (obj[key] as? String) ?: default
            fun boolField(key: String, default: Boolean = false): Boolean =
                obj[key] as? Boolean ?: default

            val toolsJson = CustomToolValidator.writeJson(obj["tools"] ?: emptyList<Any?>())
            val tools = runCatching { CustomToolValidator.deserialize(toolsJson) }.getOrElse {
                throw IllegalArgumentException("Skill entry $index has invalid bundled tools: ${it.message}")
            }
            SkillSpec(
                id = stringField("id"),
                name = stringField("name"),
                description = stringField("description"),
                instructions = stringField("instructions"),
                triggerKeywords = (obj["triggerKeywords"] as? List<*>)
                    ?.mapNotNull { it as? String } ?: emptyList(),
                alwaysActive = boolField("alwaysActive"),
                tools = tools,
                enabled = boolField("enabled", true)
            )
        }
    }
}
