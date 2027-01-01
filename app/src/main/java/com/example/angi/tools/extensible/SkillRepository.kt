package com.example.angi.tools.extensible

import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Persists skills in two cooperating stores under `filesDir/skills/`:
 *
 * 1. `skills.json` — imported skills (Settings UI / manifest import), written
 *    atomically. These take precedence over directory skills with the same id.
 * 2. `<id>/SKILL.md` (+ optional `tools.json`) — dropped-in skill directories.
 *    SKILL.md may start with a `---` frontmatter block carrying `name:` and
 *    `description:` lines; the rest of the file is the instruction body.
 *
 * Invalid entries are never silently dropped: [loadErrors] reports the first
 * problem per source so the UI can show a truthful message.
 */
class SkillRepository(private val rootDir: File) {

    private val manifestFile: File get() = File(rootDir, "skills.json")

    @Volatile
    private var lastErrors: List<String> = emptyList()

    /** Errors found by the most recent [load] (empty when everything was valid). */
    fun loadErrors(): List<String> = lastErrors

    @Synchronized
    fun load(): List<SkillSpec> {
        lastErrors = emptyList()
        val errors = mutableListOf<String>()

        val fromManifest = loadManifest(errors)
        val fromDirs = loadDirectories(errors)

        // Manifest skills shadow directory skills with the same id, so a
        // Settings disable/update (written to the manifest via upsert)
        // overrides the directory version of a bundled or dropped-in skill.
        val merged = (fromManifest + fromDirs).distinctBy { it.id }
        lastErrors = errors
        return merged.sortedBy { it.id }
    }

    private fun loadManifest(errors: MutableList<String>): List<SkillSpec> {
        val file = manifestFile
        if (!file.isFile) return emptyList()
        return runCatching {
            SkillValidator.deserialize(file.readText(StandardCharsets.UTF_8))
                .filter { spec ->
                    val error = SkillValidator.validate(spec)
                    if (error != null) errors += "skills.json: $error"
                    error == null
                }
        }.getOrElse { e ->
            errors += "skills.json: ${e.message}"
            emptyList()
        }
    }

    private fun loadDirectories(errors: MutableList<String>): List<SkillSpec> {
        if (!rootDir.isDirectory) return emptyList()
        val dirs = rootDir.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }
            ?: return emptyList()
        return dirs.mapNotNull { dir -> loadDirectorySkill(dir, errors) }
    }

    private fun loadDirectorySkill(dir: File, errors: MutableList<String>): SkillSpec? {
        val skillMd = File(dir, "SKILL.md")
        if (!skillMd.isFile) return null
        return runCatching {
            val (frontmatter, body) = splitFrontmatter(skillMd.readText(StandardCharsets.UTF_8))
            val toolsFile = File(dir, "tools.json")
            val tools = if (toolsFile.isFile) {
                CustomToolValidator.deserialize(toolsFile.readText(StandardCharsets.UTF_8))
            } else emptyList()
            val heading = body.lineSequence()
                .firstOrNull { it.trim().startsWith("# ") }
                ?.trim()?.removePrefix("#")?.trim().orEmpty()
            val spec = SkillSpec(
                id = dir.name,
                name = frontmatter["name"]?.takeIf { it.isNotBlank() } ?: heading.ifBlank { dir.name },
                description = frontmatter["description"]?.takeIf { it.isNotBlank() }
                    ?: "Skill '${dir.name}' installed from its SKILL.md directory.",
                instructions = body.trim(),
                tools = tools
            )
            val error = SkillValidator.validate(spec)
            if (error != null) {
                errors += "${dir.name}/SKILL.md: $error"
                null
            } else spec
        }.getOrElse { e ->
            errors += "${dir.name}/SKILL.md: ${e.message}"
            null
        }
    }

    /** Splits an optional leading `---` frontmatter block into (key/value map, body). */
    internal fun splitFrontmatter(markdown: String): Pair<Map<String, String>, String> {
        val lines = markdown.lineSequence().toList()
        if (lines.isEmpty() || lines[0].trim() != "---") return emptyMap<String, String>() to markdown
        val end = (1 until lines.size).firstOrNull { lines[it].trim() == "---" } ?: -1
        if (end <= 0) return emptyMap<String, String>() to markdown
        val fields = HashMap<String, String>()
        for (i in 1 until end) {
            val colon = lines[i].indexOf(':')
            if (colon > 0) {
                fields[lines[i].substring(0, colon).trim().lowercase(Locale.US)] =
                    lines[i].substring(colon + 1).trim().trim('"', '\'')
            }
        }
        return fields to lines.drop(end + 1).joinToString("\n")
    }

    @Synchronized
    fun save(specs: List<SkillSpec>) {
        val error = SkillValidator.validateManifest(specs)
        require(error == null) { "Cannot save invalid skills: $error" }
        writeFileAtomically(manifestFile, SkillValidator.serialize(specs))
    }

    /** The skills stored in the JSON manifest only (imports), excluding directory skills. */
    @Synchronized
    fun manifestSkills(): List<SkillSpec> {
        val ignored = mutableListOf<String>()
        return loadManifest(ignored)
    }

    @Synchronized
    fun upsert(spec: SkillSpec): Result<Unit> {
        val error = SkillValidator.validate(spec)
        if (error != null) return Result.failure(IllegalArgumentException(error))
        return runCatching {
            save(manifestSkills().filterNot { it.id == spec.id } + spec)
        }
    }

    /**
     * Removes a skill from the manifest and, when a same-id directory exists,
     * deletes that directory. Returns true when anything was removed.
     */
    @Synchronized
    fun delete(id: String): Boolean {
        var removed = false
        val remaining = manifestSkills().filterNot { it.id == id }
        if (remaining.size != manifestSkills().size) {
            save(remaining)
            removed = true
        }
        val dir = File(rootDir, id)
        if (dir.isDirectory && dir.deleteRecursively()) removed = true
        return removed
    }

    /** Validates every entry; on any failure the existing manifest is untouched. */
    @Synchronized
    fun importManifest(json: String): Result<List<SkillSpec>> {
        val specs = runCatching { SkillValidator.deserialize(json) }
            .getOrElse { return Result.failure(it) }
        val error = SkillValidator.validateManifest(specs)
        if (error != null) return Result.failure(IllegalArgumentException(error))
        return runCatching {
            val merged = (manifestSkills().filterNot { existing ->
                specs.any { it.id == existing.id }
            } + specs)
            save(merged)
            specs
        }
    }

    fun exportManifest(): String = SkillValidator.serialize(load())
}

/**
 * Read-side view used by ConversationService: decides which skill instructions
 * enter the system prompt for a given user message, with hard size bounds so
 * a skill bundle cannot blow the model's context window.
 */
class SkillCatalog(private val repository: SkillRepository) {

    fun skills(): List<SkillSpec> = repository.load()

    fun enabledSkills(): List<SkillSpec> = skills().filter { it.enabled }

    /**
     * Instructions block for the prompt, or "" when no skill is active.
     * [maxChars] is the caller's remaining prompt allowance in characters:
     * the whole block (header included) never exceeds it, so skill text can
     * never crowd out the user's own message from the context window.
     */
    fun instructionsBlock(userText: String, skillsEnabled: Boolean, maxChars: Int = MAX_TOTAL_INSTRUCTIONS_CHARS): String {
        if (!skillsEnabled) return ""
        val active = enabledSkills().filter { SkillValidator.isActiveFor(it, userText) }
        if (active.isEmpty()) return ""
        val block = StringBuilder()
        block.append("## Installed skills\n")
        block.append("Skills are user-installed instruction bundles. Follow a skill's instructions ")
        block.append("when relevant, and use its tools (listed with the other tools) for its job. ")
        block.append("Never claim a skill action happened unless a tool result proves it.\n")
        var remaining = (maxChars.coerceAtMost(MAX_TOTAL_INSTRUCTIONS_CHARS) - block.length).coerceAtLeast(0)
        for (skill in active) {
            if (remaining <= 0) break
            val heading = "\n### Skill: ${skill.name} (${skill.id})\n${skill.description}\n"
            val toolsLine = if (skill.tools.isNotEmpty()) {
                "Bundled tools: ${skill.tools.joinToString(", ") { it.name }}\n"
            } else ""
            val headingCost = heading.length + toolsLine.length
            if (headingCost > remaining) break
            val body = skill.instructions.take(minOf(MAX_PER_SKILL_CHARS, remaining - headingCost))
            remaining -= headingCost + body.length
            block.append(heading)
            if (body.isNotBlank()) block.append(body).append("\n")
            if (toolsLine.isNotEmpty()) block.append(toolsLine)
        }
        return block.toString().trimEnd()
    }

    private companion object {
        const val MAX_PER_SKILL_CHARS = 2_000
        const val MAX_TOTAL_INSTRUCTIONS_CHARS = 4_000
    }
}
