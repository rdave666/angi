package com.example.angi.tools

import com.example.angi.domain.tools.AngiTool
import com.example.angi.domain.tools.CapabilityGroup
import com.example.angi.domain.tools.ToolDefinition
import com.example.angi.domain.tools.ToolOrigin
import com.example.angi.domain.tools.ToolParameter
import com.example.angi.domain.tools.ToolRegistry
import com.example.angi.domain.tools.ToolResult
import com.example.angi.tools.extensible.CustomToolKind
import com.example.angi.tools.extensible.CustomToolRepository
import com.example.angi.tools.extensible.CustomToolSpec
import com.example.angi.tools.extensible.DynamicToolProvider
import com.example.angi.tools.extensible.SkillCatalog
import com.example.angi.tools.extensible.SkillRepository
import com.example.angi.tools.extensible.SkillSpec
import com.example.angi.tools.extensible.SkillValidator
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SkillAndRegistryTest {

    private class DummyTool(
        override val definition: ToolDefinition,
        private val output: String = "ok"
    ) : AngiTool {
        override suspend fun execute(arguments: Map<String, Any?>): ToolResult =
            ToolResult(definition.name, definition.name, true, output)
    }

    private fun dummy(name: String, confirm: Boolean = false) = DummyTool(
        ToolDefinition(
            name = name,
            description = "$name tool",
            parameters = emptyMap(),
            requiresUserConfirmation = confirm
        )
    )

    private fun httpTool(name: String) = CustomToolSpec(
        name = name,
        description = "Lookup tool $name",
        kind = CustomToolKind.HTTP_REQUEST,
        parameters = mapOf("item" to ToolParameter("string", "Item")),
        requiredParameters = listOf("item"),
        urlTemplate = "https://api.example.com/items/{item}",
        allowedHosts = listOf("api.example.com")
    )

    private fun skill(
        id: String = "repo_helper",
        tools: List<CustomToolSpec> = listOf(httpTool("repo_lookup")),
        keywords: List<String> = listOf("repository"),
        alwaysActive: Boolean = false,
        enabled: Boolean = true
    ) = SkillSpec(
        id = id,
        name = "Repo Helper",
        description = "Helps with repositories",
        instructions = "Always fetch then summarize.",
        triggerKeywords = keywords,
        alwaysActive = alwaysActive,
        tools = tools,
        enabled = enabled
    )

    // ---- ToolRegistry ----

    @Test
    fun `registry snapshots are sorted and thread-safe under parallel registration`() {
        val registry = ToolRegistry()
        val pool = Executors.newFixedThreadPool(8)
        val futures = (0 until 64).map { i ->
            pool.submit { registry.register(dummy("tool_%02d".format(i))) }
        }
        futures.forEach { it.get(10, TimeUnit.SECONDS) }
        pool.shutdown()
        val names = registry.getAllDefinitions().map { it.name }
        assertEquals(64, names.size)
        assertEquals(names.sorted(), names)
        assertEquals(64, registry.snapshot().size)
    }

    @Test
    fun `custom and skill tools cannot shadow built-ins and origins are guarded`() {
        val registry = ToolRegistry()
        registry.register(dummy("linux_exec"))
        assertFalse(registry.register(dummy("linux_exec"), ToolOrigin.CUSTOM))
        assertFalse(registry.register(dummy("linux_exec"), ToolOrigin.SKILL, ownerSkillId = "s1"))
        assertEquals(ToolOrigin.BUILTIN, registry.getRegistered("linux_exec")!!.origin)

        assertTrue(registry.register(dummy("repo_lookup"), ToolOrigin.SKILL, ownerSkillId = "repo_helper"))
        // CUSTOM cannot steal a SKILL-owned name, and vice versa.
        assertFalse(registry.register(dummy("repo_lookup"), ToolOrigin.CUSTOM))
        // Same-origin update replaces.
        assertTrue(registry.register(dummy("repo_lookup"), ToolOrigin.SKILL, ownerSkillId = "repo_helper"))
        // Guarded unregister: wrong owner cannot remove.
        assertFalse(registry.unregister("repo_lookup", ToolOrigin.SKILL, ownerSkillId = "other"))
        assertTrue(registry.unregister("repo_lookup", ToolOrigin.SKILL, ownerSkillId = "repo_helper"))
        assertNull(registry.getRegistered("repo_lookup"))
    }

    @Test
    fun `registry flow publishes snapshots on mutation`() = runBlocking {
        val registry = ToolRegistry()
        registry.register(dummy("b_tool"))
        assertEquals(listOf("b_tool"), registry.toolsFlow.first().map { it.name })
        registry.unregister("b_tool")
        assertTrue(registry.toolsFlow.first().isEmpty())
    }

    // ---- Skill validation / serialization ----

    @Test
    fun `skill validator enforces id keywords size and bundled tool rules`() {
        assertNull(SkillValidator.validate(skill()))
        assertTrue(SkillValidator.validate(skill(id = "Bad Id"))!!.contains("id"))
        assertTrue(SkillValidator.validate(skill(id = "a"))!!.contains("id"))
        assertTrue(SkillValidator.validate(skill(keywords = listOf("bad;keyword")))!!.contains("keyword"))
        assertTrue(
            SkillValidator.validate(skill().copy(instructions = "x".repeat(SkillValidator.MAX_INSTRUCTIONS_CHARS + 1)))!!
                .contains("instructions")
        )
        // Bundled tool shadowing a built-in is rejected.
        assertTrue(
            SkillValidator.validate(skill(tools = listOf(httpTool("linux_exec"))))!!.contains("reserved")
        )
        // Duplicate bundled tool names are rejected.
        assertTrue(
            SkillValidator.validate(skill(tools = listOf(httpTool("dup_tool"), httpTool("dup_tool")))) != null
        )
    }

    @Test
    fun `skill manifest round trips including bundled tools`() {
        val original = skill()
        val json = SkillValidator.serialize(listOf(original))
        val parsed = SkillValidator.deserialize(json)
        assertEquals(listOf(original), parsed)
        // Single-object and wrapped forms parse too.
        val single = SkillValidator.serialize(listOf(original)).removePrefix("[").removeSuffix("]")
        assertEquals(listOf(original), SkillValidator.deserialize(single))
        val wrapped = """{"skills":$json}"""
        assertEquals(listOf(original), SkillValidator.deserialize(wrapped))
    }

    // ---- SkillRepository ----

    private fun tempRoot(tag: String): File =
        File(System.getProperty("java.io.tmpdir"), "angi-skills-$tag-${System.nanoTime()}")

    @Test
    fun `repository imports toggles deletes and reports invalid entries truthfully`() {
        val root = tempRoot("repo")
        val repo = SkillRepository(root)
        assertTrue(repo.load().isEmpty())
        assertTrue(repo.loadErrors().isEmpty())

        val good = skill()
        assertTrue(repo.upsert(good).isSuccess)
        assertEquals(listOf(good), repo.load())

        // Invalid import is rejected atomically.
        val bad = SkillValidator.serialize(listOf(skill(id = "BAD ID")))
        assertTrue(repo.importManifest(bad).isFailure)
        assertEquals(listOf(good), repo.load())

        assertTrue(repo.upsert(good.copy(enabled = false)).isSuccess)
        assertFalse(repo.load().single().enabled)
        assertTrue(repo.load().single().registerableTools.isEmpty())

        assertTrue(repo.delete(good.id))
        assertFalse(repo.delete(good.id))
        assertTrue(repo.load().isEmpty())
        root.deleteRecursively()
    }

    @Test
    fun `repository scans SKILL-md directories with frontmatter and tools`() {
        val root = tempRoot("dir")
        val skillDir = File(root, "github_repo_explorer").apply { mkdirs() }
        File(skillDir, "SKILL.md").writeText(
            """
            ---
            name: GitHub Repo Explorer
            description: Look up public GitHub repositories.
            ---

            # GitHub Repo Explorer

            Use the bundled lookup tool, then summarize only returned facts.
            """.trimIndent()
        )
        File(skillDir, "tools.json").writeText(
            """
            [{"name":"github_repo_lookup","description":"Fetch repo metadata","kind":"HTTP_REQUEST",
              "parameters":{"owner":{"type":"string","description":"Owner"},"repo":{"type":"string","description":"Repo"}},
              "requiredParameters":["owner","repo"],
              "urlTemplate":"https://api.github.com/repos/{owner}/{repo}","method":"GET",
              "allowedHosts":["api.github.com"]}]
            """.trimIndent()
        )
        val brokenDir = File(root, "broken_skill").apply { mkdirs() }
        File(brokenDir, "SKILL.md").writeText("# Broken\nNo description source issues here.\n")

        val repo = SkillRepository(root)
        val loaded = repo.load()
        assertEquals(listOf("broken_skill", "github_repo_explorer"), loaded.map { it.id })
        val explorer = loaded.single { it.id == "github_repo_explorer" }
        assertEquals("GitHub Repo Explorer", explorer.name)
        assertEquals("Look up public GitHub repositories.", explorer.description)
        assertTrue(explorer.instructions.contains("bundled lookup tool"))
        assertEquals(listOf("github_repo_lookup"), explorer.tools.map { it.name })
        assertTrue(repo.loadErrors().isEmpty())
        root.deleteRecursively()
    }

    @Test
    fun `catalog activates instructions by keyword alwaysActive and empty keywords`() {
        val root = tempRoot("catalog")
        val repo = SkillRepository(root)
        repo.save(
            listOf(
                skill(id = "kw_skill", keywords = listOf("repository")),
                skill(id = "always_skill", keywords = listOf("zzz"), alwaysActive = true),
                skill(id = "open_skill", keywords = emptyList()),
                skill(id = "off_skill", keywords = emptyList(), alwaysActive = true, enabled = false)
            )
        )
        val catalog = SkillCatalog(repo)
        val hit = catalog.instructionsBlock("tell me about this repository", skillsEnabled = true)
        assertTrue(hit.contains("kw_skill"))
        assertTrue(hit.contains("always_skill"))
        assertTrue(hit.contains("open_skill"))
        assertFalse(hit.contains("off_skill"))

        val miss = catalog.instructionsBlock("hello there", skillsEnabled = true)
        assertFalse(miss.contains("kw_skill"))
        assertTrue(miss.contains("always_skill"))

        assertEquals("", catalog.instructionsBlock("repository", skillsEnabled = false))
        root.deleteRecursively()
    }

    // ---- Skill tool registration through DynamicToolProvider ----

    @Test
    fun `provider registers skill tools removes them on disable and never shadows built-ins`() {
        val registry = ToolRegistry()
        registry.register(dummy("linux_exec"))
        val customRepo = CustomToolRepository(File(tempRoot("prov"), "tools.json"))
        val provider = DynamicToolProvider(customRepo)

        val registered = provider.syncSkillInto(
            registry, "repo_helper",
            listOf(httpTool("repo_lookup"), httpTool("linux_exec"))
        )
        assertEquals(listOf("repo_lookup"), registered)
        val entry = registry.getRegistered("repo_lookup")!!
        assertEquals(ToolOrigin.SKILL, entry.origin)
        assertEquals("repo_helper", entry.ownerSkillId)
        assertEquals(CapabilityGroup.CORE, entry.group)
        // Built-in untouched.
        assertEquals(ToolOrigin.BUILTIN, registry.getRegistered("linux_exec")!!.origin)

        // Re-sync with no tools removes the skill's tools.
        provider.syncSkillInto(registry, "repo_helper", emptyList())
        assertNull(registry.getRegistered("repo_lookup"))
        assertEquals(emptyList<String>(), provider.skillToolNames("repo_helper"))
    }

    // ---- Codex review regressions (PR #12) ----

    @Test
    fun `a different skill cannot steal another skill's tool registration`() {
        val registry = ToolRegistry()
        assertTrue(registry.register(dummy("repo_lookup"), ToolOrigin.SKILL, ownerSkillId = "repo_helper"))
        // Same owner may update.
        assertTrue(registry.register(dummy("repo_lookup"), ToolOrigin.SKILL, ownerSkillId = "repo_helper"))
        // A different skill bundling the same name loses; first owner keeps it.
        assertFalse(registry.register(dummy("repo_lookup"), ToolOrigin.SKILL, ownerSkillId = "other_skill"))
        assertEquals("repo_helper", registry.getRegistered("repo_lookup")!!.ownerSkillId)
    }

    @Test
    fun `manifest disable override wins over directory skill`() {
        val root = tempRoot("override")
        val dir = File(root, "bundled_skill").apply { mkdirs() }
        File(dir, "SKILL.md").writeText("# Bundled\nBundled instructions.\n")
        val repo = SkillRepository(root)
        assertTrue(repo.load().single().enabled)
        // Settings disable writes a manifest override via upsert (as setSkillEnabled does).
        val loaded = repo.load().single()
        assertTrue(repo.upsert(loaded.copy(enabled = false)).isSuccess)
        assertFalse(repo.load().single().enabled)
        root.deleteRecursively()
    }

    @Test
    fun `catalog block never exceeds the caller's char budget`() {
        val root = tempRoot("budget")
        val repo = SkillRepository(root)
        repo.save(
            listOf(
                skill(id = "big_one", keywords = emptyList(), alwaysActive = true)
                    .copy(instructions = "x".repeat(3_000)),
                skill(id = "big_two", keywords = emptyList(), alwaysActive = true)
                    .copy(instructions = "y".repeat(3_000))
            )
        )
        val block = SkillCatalog(repo).instructionsBlock("hi", skillsEnabled = true, maxChars = 600)
        assertTrue(block.length <= 600)
        root.deleteRecursively()
    }
}
