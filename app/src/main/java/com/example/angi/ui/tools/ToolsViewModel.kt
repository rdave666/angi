package com.example.angi.ui.tools

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.AngiApp
import com.example.angi.domain.tools.RegisteredTool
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
            val result = toolExecutor.execute(
                toolName = name,
                arguments = sampleArguments(definition),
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

    private fun sampleArguments(definition: ToolDefinition?): Map<String, Any?> {
        if (definition == null) return emptyMap()
        return definition.requiredParameters.associateWith { param ->
            val type = definition.parameters[param]?.type?.lowercase().orEmpty()
            when {
                type == "integer" || type == "int" -> 1
                type == "number" || type == "float" || type == "double" -> 1.0
                type == "boolean" || type == "bool" -> true
                param.contains("url", ignoreCase = true) -> "https://example.com"
                param == "text" || param.contains("message", ignoreCase = true) ||
                    param.contains("content", ignoreCase = true) -> "ANGI diagnostic test message."
                param.contains("path", ignoreCase = true) || param == "file" || param == "filename" ->
                    "/workspace/angi_diagnostic_test.txt"
                param.contains("package", ignoreCase = true) -> "com.example.angi"
                else -> "angi-diagnostic-test"
            }
        }
    }
}
