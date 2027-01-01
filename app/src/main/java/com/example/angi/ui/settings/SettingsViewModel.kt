package com.example.angi.ui.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.AngiApp
import com.example.angi.api.ApiServerState
import com.example.angi.api.OpenAiApiService
import com.example.angi.data.settings.AngiSettings
import com.example.angi.data.settings.InferenceSource
import com.example.angi.domain.inference.RuntimeInfo
import com.example.angi.domain.memory.MemoryEntry
import com.example.angi.runtime.proot.KaliAuthorizationPolicy
import com.example.angi.runtime.proot.LinuxDistroId
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID

data class ExternalProviderState(
    val isLoading: Boolean = false,
    val models: List<String> = emptyList(),
    val error: String? = null,
    val lastRefreshEpochMs: Long? = null
)

class SettingsViewModel : ViewModel() {

    private val settingsRepo = AngiApp.instance.settingsRepository
    private val inferenceEngine = AngiApp.instance.inferenceEngine
    private val externalInferenceEngine = AngiApp.instance.externalInferenceEngine
    private val memoryService = AngiApp.instance.memoryService
    private val linuxSandboxManager = AngiApp.instance.linuxSandboxManager

    val settings: StateFlow<AngiSettings> = settingsRepo.settings
    val apiServerState: StateFlow<ApiServerState> = OpenAiApiService.serverState

    private val _runtimeInfo = MutableStateFlow(inferenceEngine.runtimeInfo())
    val runtimeInfo: StateFlow<RuntimeInfo> = _runtimeInfo.asStateFlow()

    private val _externalProviderState = MutableStateFlow(ExternalProviderState())
    val externalProviderState: StateFlow<ExternalProviderState> = _externalProviderState.asStateFlow()

    private val _memories = MutableStateFlow<List<MemoryEntry>>(emptyList())
    val memories: StateFlow<List<MemoryEntry>> = _memories.asStateFlow()

    private val _agentActionMessage = MutableStateFlow<String?>(null)
    val agentActionMessage: StateFlow<String?> = _agentActionMessage.asStateFlow()

    private val _isKaliToolkitInstalling = MutableStateFlow(false)
    val isKaliToolkitInstalling: StateFlow<Boolean> = _isKaliToolkitInstalling.asStateFlow()

    private val _customToolsRevision = MutableStateFlow(0)
    val customToolsRevision: StateFlow<Int> = _customToolsRevision.asStateFlow()

    private val _skillsRevision = MutableStateFlow(0)
    val skillsRevision: StateFlow<Int> = _skillsRevision.asStateFlow()

    fun customTools() = AngiApp.instance.customToolRepository.load()

    fun skills() = AngiApp.instance.skillRepository.load()

    fun importSkill(skillJson: String) {
        if (skillJson.isBlank()) {
            _agentActionMessage.value = "Paste a skill JSON manifest first."
            return
        }
        AngiApp.instance.skillRepository.importManifest(skillJson)
            .onSuccess { specs ->
                AngiApp.instance.syncSkills()
                _skillsRevision.value++
                _agentActionMessage.value = "Imported ${specs.size} skill(s): ${specs.joinToString { it.id }}"
            }
            .onFailure {
                _agentActionMessage.value = "Skill rejected: ${it.message}"
            }
    }

    fun setSkillEnabled(skillId: String, enabled: Boolean) {
        val repo = AngiApp.instance.skillRepository
        val current = repo.load().firstOrNull { it.id == skillId }
        if (current == null) {
            _agentActionMessage.value = "Skill '$skillId' not found."
            return
        }
        repo.upsert(current.copy(enabled = enabled))
            .onSuccess {
                AngiApp.instance.syncSkills()
                _skillsRevision.value++
                _agentActionMessage.value = "Skill '$skillId' ${if (enabled) "enabled" else "disabled"}."
            }
            .onFailure {
                _agentActionMessage.value = "Could not update skill '$skillId': ${it.message}"
            }
    }

    fun deleteSkill(skillId: String) {
        val removed = AngiApp.instance.skillRepository.delete(skillId)
        AngiApp.instance.syncSkills()
        _skillsRevision.value++
        _agentActionMessage.value = if (removed) {
            "Removed skill '$skillId'."
        } else {
            "Skill '$skillId' not found."
        }
    }

    fun importCustomTools(manifestJson: String) {
        AngiApp.instance.customToolRepository.importManifest(manifestJson)
            .onSuccess { specs ->
                AngiApp.instance.dynamicToolProvider.syncInto(AngiApp.instance.toolRegistry)
                _customToolsRevision.value++
                _agentActionMessage.value = "Imported ${specs.size} custom tool(s)."
            }
            .onFailure {
                _agentActionMessage.value = "Custom tool manifest rejected: ${it.message}"
            }
    }

    fun deleteCustomTool(name: String) {
        AngiApp.instance.customToolRepository.delete(name)
        AngiApp.instance.dynamicToolProvider.syncInto(AngiApp.instance.toolRegistry)
        _customToolsRevision.value++
        _agentActionMessage.value = "Removed custom tool '$name'."
    }

    init {
        viewModelScope.launch {
            while (isActive) {
                _runtimeInfo.value = inferenceEngine.runtimeInfo()
                delay(1500)
            }
        }

        val initial = settings.value
        if (initial.externalApiBaseUrl.isNotBlank() && initial.externalApiKey.isNotBlank()) {
            refreshExternalModels()
        }
        refreshMemories()
        linuxSandboxManager.authorizeKaliToolkit(settingsRepo.kaliAuthorization())
    }

    fun refreshMemories() {
        viewModelScope.launch {
            runCatching { _memories.value = memoryService.getAllMemories() }
        }
    }

    fun addMemory(content: String) {
        val trimmed = content.trim()
        if (trimmed.isBlank()) return
        viewModelScope.launch {
            runCatching {
                memoryService.addLesson(trimmed)
                refreshMemories()
            }.onFailure { _agentActionMessage.value = "Could not save memory: ${it.message}" }
        }
    }

    fun deleteMemory(id: String) {
        viewModelScope.launch {
            runCatching {
                memoryService.deleteMemory(id)
                refreshMemories()
            }
        }
    }

    fun clearMemories() {
        viewModelScope.launch {
            runCatching {
                memoryService.clearAll()
                refreshMemories()
            }
        }
    }

    fun selectLinuxDistro(distro: LinuxDistroId) {
        runCatching {
            linuxSandboxManager.selectDistro(distro)
            settingsRepo.updateSettings(settings.value.copy(linuxDistro = distro))
            _agentActionMessage.value = "Selected ${distro.name}. Install from Diagnostics to activate."
        }.onFailure {
            _agentActionMessage.value = it.message
        }
    }

    fun grantKaliAuthorization(scope: String) {
        if (scope.isBlank()) {
            _agentActionMessage.value = "Enter the authorised target/scope before enabling Kali security tools."
            return
        }
        val current = settings.value
        settingsRepo.updateSettings(
            current.copy(
                kaliAuthorizationScope = scope.trim(),
                kaliAuthorizationGrantedAt = System.currentTimeMillis(),
                kaliAuthorizationAcknowledged = true
            )
        )
        linuxSandboxManager.authorizeKaliToolkit(settingsRepo.kaliAuthorization())
        _agentActionMessage.value = "Authorised Kali toolkit consent recorded for: ${scope.trim()}."
    }

    fun revokeKaliAuthorization() {
        val current = settings.value
        settingsRepo.updateSettings(
            current.copy(
                kaliAuthorizationScope = "",
                kaliAuthorizationGrantedAt = 0L,
                kaliAuthorizationAcknowledged = false
            )
        )
        linuxSandboxManager.authorizeKaliToolkit(null)
        _agentActionMessage.value = "Kali toolkit authorization revoked."
    }

    fun installKaliToolkit() {
        if (_isKaliToolkitInstalling.value) return
        viewModelScope.launch {
            _isKaliToolkitInstalling.value = true
            _agentActionMessage.value = KaliAuthorizationPolicy.POLICY_TEXT
            val result = linuxSandboxManager.installKaliToolkit { progress ->
                _agentActionMessage.value = progress
            }
            _isKaliToolkitInstalling.value = false
            result.onSuccess {
                _agentActionMessage.value = "Authorised Kali toolkit installed: ${it.joinToString(", ")}"
            }.onFailure {
                _agentActionMessage.value = "Kali toolkit installation failed: ${it.message}"
            }
        }
    }

    fun updateSettings(newSettings: AngiSettings) {
        settingsRepo.updateSettings(newSettings)
    }

    fun setInferenceSource(source: InferenceSource) {
        settingsRepo.updateSettings(settings.value.copy(inferenceSource = source))
    }

    fun setExternalApiBaseUrl(url: String) {
        settingsRepo.updateSettings(
            settings.value.copy(
                externalApiBaseUrl = url,
                externalModelId = if (url == settings.value.externalApiBaseUrl) {
                    settings.value.externalModelId
                } else {
                    ""
                }
            )
        )
        _externalProviderState.value = ExternalProviderState()
    }

    fun setExternalApiKey(key: String) {
        settingsRepo.updateSettings(
            settings.value.copy(
                externalApiKey = key,
                externalModelId = if (key == settings.value.externalApiKey) {
                    settings.value.externalModelId
                } else {
                    ""
                }
            )
        )
        _externalProviderState.value = ExternalProviderState()
    }

    fun setExternalModel(modelId: String) {
        settingsRepo.updateSettings(settings.value.copy(externalModelId = modelId))
    }

    fun refreshExternalModels() {
        if (_externalProviderState.value.isLoading) return

        val current = settings.value
        if (current.externalApiBaseUrl.isBlank() || current.externalApiKey.isBlank()) {
            _externalProviderState.value = ExternalProviderState(
                error = "Enter endpoint and API key first."
            )
            return
        }

        viewModelScope.launch {
            _externalProviderState.value = _externalProviderState.value.copy(
                isLoading = true,
                error = null
            )

            externalInferenceEngine.listModels()
                .onSuccess { models ->
                    val latest = settings.value
                    val selected = latest.externalModelId
                    val selectedStillExists = selected.isNotBlank() && models.contains(selected)
                    if (!selectedStillExists && models.isNotEmpty()) {
                        settingsRepo.updateSettings(latest.copy(externalModelId = models.first()))
                    }

                    _externalProviderState.value = ExternalProviderState(
                        isLoading = false,
                        models = models,
                        error = null,
                        lastRefreshEpochMs = System.currentTimeMillis()
                    )
                }
                .onFailure { error ->
                    _externalProviderState.value = ExternalProviderState(
                        isLoading = false,
                        models = emptyList(),
                        error = error.localizedMessage ?: error.javaClass.simpleName
                    )
                }
        }
    }

    fun toggleApiServer(enabled: Boolean, context: Context) {
        val current = settings.value
        val updated = current.copy(isApiServerEnabled = enabled)
        settingsRepo.updateSettings(updated)

        if (enabled) {
            OpenAiApiService.start(context)
        } else {
            OpenAiApiService.stop(context)
        }
    }

    fun setApiServerBindLan(bindLan: Boolean, context: Context) {
        val current = settings.value
        val updated = current.copy(apiServerBindLan = bindLan)
        settingsRepo.updateSettings(updated)
        if (apiServerState.value.isRunning) {
            OpenAiApiService.start(context)
        }
    }

    fun setApiServerPort(port: Int, context: Context) {
        val current = settings.value
        val updated = current.copy(apiServerPort = port)
        settingsRepo.updateSettings(updated)
        if (apiServerState.value.isRunning) {
            OpenAiApiService.start(context)
        }
    }

    fun setApiServerApiKey(key: String, context: Context) {
        val current = settings.value
        val updated = current.copy(apiServerApiKey = key)
        settingsRepo.updateSettings(updated)
        if (apiServerState.value.isRunning) {
            OpenAiApiService.start(context)
        }
    }

    fun regenerateApiKey(context: Context) {
        val newKey = "sk-angi-" + UUID.randomUUID().toString().replace("-", "").take(16)
        setApiServerApiKey(newKey, context)
    }
}
