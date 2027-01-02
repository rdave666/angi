package com.example.angi.ui.tools

import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.AngiApp
import com.example.angi.domain.saf.AndroidSharedResource
import com.example.angi.domain.saf.SafCapability
import com.example.angi.domain.tools.RegisteredTool
import com.example.angi.domain.tools.ToolDefinition
import com.example.angi.domain.tools.ToolExecutor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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

/**
 * Diagnostic arguments for `android_list_directory`: the granted folder's
 * root only (empty relativePath). A random sample subpath would always fail
 * with DIRECTORY_NOT_FOUND and say nothing about the grant itself.
 */
internal fun buildSafListDiagnosticArguments(resourceId: String): Map<String, Any?> =
    mapOf("resourceId" to resourceId, "relativePath" to "")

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
            if (name == "android_write_file" || name == "android_read_file") {
                testSafFileRoundTrip(name)
                return@launch
            }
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
            // Echo what was run so a failure report names tool + arguments,
            // not just a bare error string.
            val header = "Tool: $name\nArguments: $arguments\n"
            _uiState.value = _uiState.value.copy(
                testOutput = if (result.isSuccess) {
                    header + "Success:\n${result.output}"
                } else {
                    header + "Failed (${result.error ?: "error"}):\n${result.output}"
                }
            )
        }
    }

    private suspend fun chooseSafResource(preferWritable: Boolean): AndroidSharedResource? {
        val resources = runCatching { safRegistry.getAll() }.getOrDefault(emptyList())
        return if (preferWritable) {
            resources.firstOrNull { it.capability != SafCapability.READ } ?: resources.firstOrNull()
        } else {
            resources.firstOrNull()
        }
    }

    private suspend fun deleteDiagnosticFile(resource: AndroidSharedResource, fileName: String): Boolean =
        withContext(Dispatchers.IO) {
            runCatching {
                val root = DocumentFile.fromTreeUri(
                    AngiApp.instance.applicationContext, Uri.parse(resource.treeUriString)
                ) ?: return@runCatching false
                val file = root.findFile(fileName) ?: return@runCatching true
                file.delete()
            }.getOrDefault(false)
        }

    private suspend fun diagnosticFileExists(resource: AndroidSharedResource, fileName: String): Boolean =
        withContext(Dispatchers.IO) {
            runCatching {
                val root = DocumentFile.fromTreeUri(
                    AngiApp.instance.applicationContext, Uri.parse(resource.treeUriString)
                ) ?: return@runCatching false
                root.findFile(fileName)?.exists() == true
            }.getOrDefault(false)
        }

    /**
     * SAF write/read diagnostic as a real round-trip: write a uniquely named
     * file, optionally read it back, then delete exactly that file. A lone
     * read test would only ever prove the (nonexistent) sample file is
     * missing, and a lone write test used to leave test files behind.
     */
    private suspend fun testSafFileRoundTrip(requested: String) {
        // The round-trip prepares its sample file with android_write_file, so
        // it needs (a) a writable granted folder and (b) for read tests, the
        // writer tool itself enabled. Without those this is a skipped
        // round-trip — never report it as a reader/writer failure.
        val resources = runCatching { safRegistry.getAll() }.getOrDefault(emptyList())
        val writableResource = resources.firstOrNull { it.capability != SafCapability.READ }
        if (resources.isEmpty()) {
            setTestOutput(
                "Skipped — not a tool failure: $requested needs a user-granted " +
                    "shared folder (SAF), but none is registered yet. Grant one in " +
                    "Diagnostics (shared folders / SAF), then tap Test again."
            )
            return
        }
        if (writableResource == null) {
            setTestOutput(
                "Skipped round-trip — not a tool failure: the diagnostic needs a writable " +
                    "shared folder, but the registered folder(s) are read-only. android_read_file " +
                    "itself can still read existing files there from chat."
            )
            return
        }
        if (requested == "android_read_file" && !settingsRepo.isToolEnabled("android_write_file")) {
            setTestOutput(
                "Skipped round-trip — not a tool failure: android_write_file is disabled, so the " +
                    "diagnostic cannot prepare a sample file for android_read_file. Enable " +
                    "android_write_file to run the round-trip test; the reader itself was not invoked."
            )
            return
        }
        val resource = writableResource
        // Full UUID: a truncated/short name could collide with (and overwrite,
        // then delete) a pre-existing user file in the granted folder.
        val fileName = "angi_diagnostic_test_" + java.util.UUID.randomUUID().toString() + ".txt"
        if (diagnosticFileExists(resource, fileName)) {
            setTestOutput(
                "Skipped — not a tool failure: diagnostic file '$fileName' already exists in " +
                    "'${resource.displayName}'; refusing to overwrite or delete it. Tap Test again for a new name."
            )
            return
        }
        val content = "ANGI diagnostic test message."
        val writeArgs = mapOf<String, Any?>(
            "resourceId" to resource.resourceId,
            "relativePath" to fileName,
            "content" to content
        )
        var body = ""
        var cleaned = false
        try {
            val writeResult = toolExecutor.execute("android_write_file", writeArgs, confirmed = true)
            body = if (!writeResult.isSuccess) {
                if (requested == "android_read_file") {
                    "Skipped round-trip preparation (${writeResult.error ?: "error"}): " +
                        "android_read_file was not invoked. Preparation write failed: ${writeResult.output}"
                } else {
                    "Failed (${writeResult.error ?: "error"}): could not write diagnostic file: ${writeResult.output}"
                }
            } else if (requested == "android_write_file") {
                "Success: wrote diagnostic file '$fileName' to '${resource.displayName}'."
            } else {
                val readArgs = mapOf<String, Any?>(
                    "resourceId" to resource.resourceId,
                    "relativePath" to fileName
                )
                val readResult = toolExecutor.execute("android_read_file", readArgs, confirmed = true)
                if (readResult.isSuccess && readResult.output.contains(content)) {
                    "Success: wrote '$fileName', read it back verbatim, round-trip verified."
                } else {
                    "Failed (${readResult.error ?: "error"}): read-back mismatch: ${readResult.output}"
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            body = "Failed: diagnostic round-trip error: ${e.localizedMessage}"
        } finally {
            // Runs on every path out of the round-trip, including a failed or
            // partial write (which may have created the file) and cancellation:
            // deleting a name that was never created is a no-op success.
            cleaned = withContext(NonCancellable) { deleteDiagnosticFile(resource, fileName) }
        }
        body += if (cleaned) {
            "\nCleaned up: diagnostic file deleted."
        } else {
            "\nCleaned up: FAILED — delete '$fileName' in '${resource.displayName}' manually."
        }
        setTestOutput("Tool: $requested\nResource: ${resource.resourceId}\n$body")
    }

    private fun setTestOutput(text: String) {
        _uiState.value = _uiState.value.copy(testOutput = text)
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
        // SAF list diagnostic targets the granted root, never a random sample
        // subpath (which would always fail DIRECTORY_NOT_FOUND).
        if (toolName == "android_list_directory" && diagnosticResourceId != null) {
            return buildSafListDiagnosticArguments(diagnosticResourceId)
        }
        // Unique per run for SAF writes: a fixed name could overwrite a
        // pre-existing user file with that name in the granted folder.
        val samplePath = if (toolName.startsWith("android_")) {
            "angi_diagnostic_test_" + java.util.UUID.randomUUID().toString() + ".txt"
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
                param.contains("command", ignoreCase = true) -> "echo ANGI diagnostic test"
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
