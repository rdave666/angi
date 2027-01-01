package com.example.angi.agent

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.angi.data.settings.SettingsRepository
import com.example.angi.domain.tools.AngiTool
import com.example.angi.domain.tools.ToolDefinition
import com.example.angi.domain.tools.ToolExecutor
import com.example.angi.domain.tools.ToolOrigin
import com.example.angi.domain.tools.ToolParameter
import com.example.angi.domain.tools.ToolRegistry
import com.example.angi.domain.tools.ToolResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Regression coverage for the "capability and tool registry not operational"
 * defects: custom tools whose names do not start with `custom_` were silently
 * disabled, per-tool toggles flipped whole groups, and HTTP custom tools
 * always demanded confirmation even when their spec said otherwise.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CapabilityRegistryPolicyTest {

    private class StubTool(
        name: String,
        confirm: Boolean = false,
        private val category: com.example.angi.domain.tools.ToolCategory =
            com.example.angi.domain.tools.ToolCategory.NETWORK
    ) : AngiTool {
        override val definition = ToolDefinition(
            name = name,
            description = "$name stub",
            parameters = mapOf("item" to ToolParameter("string", "Item")),
            requiredParameters = listOf("item"),
            requiresUserConfirmation = confirm,
            category = category
        )

        override suspend fun execute(arguments: Map<String, Any?>): ToolResult =
            ToolResult(definition.name, definition.name, true, "stubbed ${definition.name}")
    }

    private fun boundRepo(): Pair<SettingsRepository, ToolRegistry> {
        val context = ApplicationProvider.getApplicationContext<Context>()
        // Start from a clean disabled set so test order cannot leak state.
        val repo = SettingsRepository(context)
        repo.updateSettings(repo.settings.value.copy(disabledToolNames = emptySet(), isCustomToolsEnabled = true, isSkillsEnabled = true))
        val registry = ToolRegistry()
        repo.toolRegistryProvider = { registry }
        return repo to registry
    }

    @Test
    fun `non-custom-prefixed custom tool is enabled advertised and runnable without prompt`() = runBlocking {
        val (repo, registry) = boundRepo()
        registry.register(StubTool("weather_lookup"), ToolOrigin.CUSTOM)

        assertTrue(repo.isToolEnabled("weather_lookup"))
        assertTrue(repo.canExecuteWithoutPrompt("weather_lookup"))

        val executor = ToolExecutor(registry, repo)
        val result = executor.execute("weather_lookup", mapOf("item" to "paris"))
        assertTrue(result.output, result.isSuccess)
        assertEquals("stubbed weather_lookup", result.output)
    }

    @Test
    fun `per-tool toggle disables only that tool and persists`() {
        val (repo, registry) = boundRepo()
        registry.register(StubTool("weather_lookup"), ToolOrigin.CUSTOM)
        registry.register(StubTool("stock_lookup"), ToolOrigin.CUSTOM)

        repo.setToolEnabled("weather_lookup", false)
        assertFalse(repo.isToolEnabled("weather_lookup"))
        assertTrue(repo.isToolEnabled("stock_lookup"))

        // Reloaded repository (same prefs) keeps the opt-out.
        val context = ApplicationProvider.getApplicationContext<Context>()
        val reloaded = SettingsRepository(context)
        reloaded.toolRegistryProvider = { registry }
        assertFalse(reloaded.isToolEnabled("weather_lookup"))
        assertTrue(reloaded.isToolEnabled("stock_lookup"))

        // Disabling everything via the group switch still wins.
        reloaded.updateSettings(reloaded.settings.value.copy(isCustomToolsEnabled = false))
        assertFalse(reloaded.isToolEnabled("stock_lookup"))
    }

    @Test
    fun `skill tools honor the skills master switch and confirmation definitions`() {
        val (repo, registry) = boundRepo()
        registry.register(StubTool("repo_lookup"), ToolOrigin.SKILL, ownerSkillId = "repo_helper")
        registry.register(StubTool("repo_shell", confirm = true), ToolOrigin.SKILL, ownerSkillId = "repo_helper")

        assertTrue(repo.isToolEnabled("repo_lookup"))
        assertTrue(repo.canExecuteWithoutPrompt("repo_lookup"))
        // Definition-demanding tools always prompt, whatever the origin.
        assertFalse(repo.canExecuteWithoutPrompt("repo_shell"))

        repo.updateSettings(repo.settings.value.copy(isSkillsEnabled = false))
        assertFalse(repo.isToolEnabled("repo_lookup"))
        assertTrue(repo.settings.value.isCustomToolsEnabled) // untouched
    }

    @Test
    fun `executor refuses per-tool-disabled tools truthfully`() = runBlocking {
        val (repo, registry) = boundRepo()
        registry.register(StubTool("weather_lookup"), ToolOrigin.CUSTOM)
        repo.setToolEnabled("weather_lookup", false)

        val result = ToolExecutor(registry, repo)
            .execute("weather_lookup", mapOf("item" to "paris"))
        assertFalse(result.isSuccess)
        assertEquals("TOOL_DISABLED", result.error)
    }

    @Test
    fun `legacy per-tool flag false migrates into opt-out set and registry can re-enable`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        // Simulate a pre-registry install: web_fetch disabled via its old flag.
        context.getSharedPreferences("angi_settings", Context.MODE_PRIVATE).edit()
            .putBoolean("tool_web_fetch", false)
            .remove("tools_disabled")
            .putBoolean("tools_legacy_migrated_v1", false)
            .commit()
        val repo = SettingsRepository(context)
        try {
            assertFalse(repo.isToolEnabled("web_fetch")) // migrated into opt-out set
            assertTrue(repo.settings.value.isWebFetchEnabled) // legacy gate reset
            repo.setToolEnabled("web_fetch", true)
            assertTrue(repo.isToolEnabled("web_fetch"))
            repo.setToolEnabled("web_fetch", false)
            assertFalse(repo.isToolEnabled("web_fetch"))
        } finally {
            repo.updateSettings(
                repo.settings.value.copy(isWebFetchEnabled = true, disabledToolNames = emptySet())
            )
        }
    }

    @Test
    fun `builtin android-system group switch still gates its tools`() {
        val (repo, registry) = boundRepo()
        registry.register(
            StubTool("battery_status", category = com.example.angi.domain.tools.ToolCategory.DEVICE),
            ToolOrigin.BUILTIN
        )
        assertTrue(repo.isToolEnabled("battery_status"))
        repo.updateSettings(repo.settings.value.copy(isAndroidSystemToolsEnabled = false))
        assertFalse(repo.isToolEnabled("battery_status"))
    }
}
