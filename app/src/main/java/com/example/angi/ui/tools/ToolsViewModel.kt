package com.example.angi.ui.tools

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.AngiApp
import com.example.angi.domain.tools.RegisteredTool
import com.example.angi.domain.saf.SafCapability
import com.example.angi.domain.tools.ToolDefinition
import com.example.angi.domain.tools.ToolExecutor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

data class ToolItemState(
    val definition: ToolDefinition,
    val isEnabled: Boolean,
    val origin: com.example.angi.domain.tools.ToolOrigin = com.example.angi.domain.tools.ToolOrigin.BUILTIN,
    val ownerSkillId: String? = null,
    val requiresConfirmation: Boolean = false,
    val canExecuteWithoutPrompt: Boolean = true
)

data class ToolsUiState(
    val tools: List<ToolItemState> = emptyList(),
    val testOutput: String? = null
)

class ToolsViewModel : ViewModel() {

    private val toolRegistry = AngiApp.instance.toolRegistry
    private val settingsRepo = AngiApp.instance.settingsRepository
    private val toolExecutor = AngiApp.instance.toolExecutor
    private val safRegistry = AngiApp.instance.androidSharedResourceRegistry

    private val _uiState = MutableStateFlow(ToolsUiState())
    val uiState: StateFlow<ToolsUiState> = _uiState.asStateFlow()

    init {
        // Live registry: custom/skill tools appear here the moment they are
        // synced, and per-tool toggles reflect persisted policy immediately.
        viewModelScope.launch {
            combine(toolRegistry.toolsFlow, settingsRepo.settings) { registered, _ -> registered }
                .collect { registered ->
                    _uiState.value = _uiState.value.copy(tools = registered.map { it.toItemState() })
                }
        }
    }

    private fun RegisteredTool.toItemState(): ToolItemState = ToolItemState(
        definition = definition,
        isEnabled = settingsRepo.isToolEnabled(definition.name),
        origin = origin,
        ownerSkillId = ownerSkillId,
        requiresConfirmation = definition.requiresUserConfirmation ||
            !settingsRepo.canExecuteWithoutPrompt(definition.name),
        canExecuteWithoutPrompt = settingsRepo.canExecuteWithoutPrompt(definition.name)
    )

    fun refreshTools() {
        _uiState.value = _uiState.value.copy(
            tools = toolRegistry.snapshot().map { it.toItemState() }
        )
    }

    fun toggleTool(name: String, enabled: Boolean) {
        settingsRepo.setToolEnabled(name, enabled)
        refreshTools()
    }

    /**
     * Diagnostic execution. The person tapped "Test", so that tap is the
     * confirmation: the run is executed with confirmed=true (confirmation-
     * gated tools previously always failed here) using harmless sample
     * arguments generated from the declared parameters.
     */
    fun testTool(name: String) {
        val definition = toolRegistry.getRegistered(name)?.definition
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(testOutput = "Executing $name...")
            val arguments = sampleArguments(name, definition)
            if (arguments == null) {
                // SAF tools need a real user-granted folder; never invent a
                // resourceId (that produced the misleading
                // "angi-diagnostic-test is not registered / access denied").
                _uiState.value = _uiState.value.copy(
                    testOutput = "Skipped — not a tool failure: $name needs a user-granted " +
                        "shared folder (SAF), but none is registered yet. Grant one in " +
                        "Diagnostics (shared folders / SAF), then tap Test again."
                )
                return@launch
            }
            val result = toolExecutor.execute(
                toolName = name,
                arguments = arguments,
                confirmed = true
            )
            _uiState.value = _uiState.value.copy(
                testOutput = if (result.isSuccess) {
                    "Success:\n${result.output}"
                } else {
                    "Failed (${result.error ?: "error"}):\n${result.output}"
                }
            )
        }
    }

    /**
     * Sample arguments for a diagnostic run, or null when the tool needs a
     * SAF resourceId but no shared folder is registered yet. For SAF tools
     * a real granted resource is used (a writable one for writes) and paths
     * stay relative to that folder.
     */
    private suspend fun sampleArguments(toolName: String, definition: ToolDefinition?): Map<String, Any?>? {
        if (definition == null) return emptyMap()
        val diagnosticResourceId = if ("resourceId" in definition.parameters) {
            val resources = runCatching { safRegistry.getAll() }.getOrDefault(emptyList())
            val chosen = if (toolName == "android_write_file") {
                resources.firstOrNull { it.capability != SafCapability.READ } ?: resources.firstOrNull()
            } else {
                resources.firstOrNull()
            }
            chosen?.resourceId ?: return null
        } else {
            null
        }
        // Unique per run for SAF writes: a fixed name could overwrite a
        // pre-existing user file with that name in the granted folder.
        val samplePath = if (toolName.startsWith("android_")) {
            "angi_diagnostic_test_" + java.util.UUID.randomUUID().toString().take(8) + ".txt"
        } else {
            "/workspace/angi_diagnostic_test.txt"
        }
        return definition.requiredParameters.associateWith { param ->
            val type = definition.parameters[param]?.type?.lowercase().orEmpty()
            when {
                type == "integer" || type == "int" -> 1
                type == "number" || type == "float" || type == "double" -> 1.0
                type == "boolean" || type == "bool" -> true
                param == "resourceId" -> diagnosticResourceId.orEmpty()
                param.contains("url", ignoreCase = true) -> "https://example.com"
                param == "text" || param.contains("message", ignoreCase = true) ||
                    param.contains("content", ignoreCase = true) -> "ANGI diagnostic test message."
                param.contains("path", ignoreCase = true) || param == "file" || param == "filename" ->
                    samplePath
                param.contains("package", ignoreCase = true) -> "com.example.angi"
                else -> "angi-diagnostic-test"
            }
        }
    }
}
