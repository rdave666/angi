package com.example.angi.data.settings

import android.content.Context
import android.content.SharedPreferences
import com.example.angi.domain.models.ComputeUnit
import com.example.angi.domain.models.RuntimeType
import com.example.angi.domain.tools.CapabilityPolicy
import com.example.angi.domain.tools.RegisteredTool
import com.example.angi.domain.tools.ToolOrigin
import com.example.angi.domain.tools.ToolRegistry
import com.example.angi.runtime.proot.KaliAuthorization
import com.example.angi.runtime.proot.LinuxDistroId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class InferenceSource { LOCAL, EXTERNAL }

data class AngiSettings(
    val computeUnit: ComputeUnit = ComputeUnit.NPU,
    val runtimeType: RuntimeType = RuntimeType.QAIRT,
    val temperature: Float = 0.7f,
    val topP: Float = 0.9f,
    val maxTokens: Int = 1024,
    val contextLength: Int = 2048,
    val systemPrompt: String = "You are ANGI, an on-device personal intelligence assistant powered by Snapdragon 8 Gen 2 / SM8550 hardware.",
    val isWebFetchEnabled: Boolean = true,
    val isShareEnabled: Boolean = true,
    val isDeviceInfoEnabled: Boolean = true,
    val isOpenUrlEnabled: Boolean = true,
    val allowUnconfirmedNetworkTools: Boolean = false,
    // Checkpoint B: Filesystem & Shared Storage Tool Policies
    val isLinuxReadFileEnabled: Boolean = true,
    val isLinuxWriteFileEnabled: Boolean = true,
    val isLinuxListDirectoryEnabled: Boolean = true,
    val isLinuxExecEnabled: Boolean = true,
    val isLinuxProcessToolsEnabled: Boolean = true,
    val isAndroidReadFileEnabled: Boolean = true,
    val isAndroidWriteFileEnabled: Boolean = true,
    val allowUnconfirmedAndroidWrite: Boolean = false,
    // OpenAI-Compatible Local HTTP API Settings
    val isApiServerEnabled: Boolean = false,
    val apiServerPort: Int = 8080,
    val apiServerBindLan: Boolean = false,
    val apiServerApiKey: String = "",
    // Separate loopback-only token for Debian coding agents; never the external provider key.
    val debianGatewayKey: String = "",
    // External OpenAI-compatible provider
    val inferenceSource: InferenceSource = InferenceSource.LOCAL,
    val externalApiBaseUrl: String = "",
    val externalApiKey: String = "",
    val externalModelId: String = "",
    // Autonomous memory, context and extensible tools
    val isMemoryEnabled: Boolean = true,
    val contextTokenBudget: Int = 2048,
    val isAndroidSystemToolsEnabled: Boolean = true,
    val isCustomToolsEnabled: Boolean = true,
    val isSkillsEnabled: Boolean = true,
    /** Per-tool opt-outs set from the Capability & Tool Registry screen. */
    val disabledToolNames: Set<String> = emptySet(),
    // Rootless Linux distribution selection (single canonical sandbox)
    val linuxDistro: LinuxDistroId = LinuxDistroId.DEBIAN_BOOKWORM,
    val kaliAuthorizationScope: String = "",
    val kaliAuthorizationGrantedAt: Long = 0L,
    val kaliAuthorizationAcknowledged: Boolean = false
)

class SettingsRepository(
    context: Context
) : CapabilityPolicy {

    private val prefs: SharedPreferences = context.getSharedPreferences("angi_settings", Context.MODE_PRIVATE)
    private val secretPrefs: SharedPreferences = context.getSharedPreferences("angi_external_secrets", Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(loadSettings())
    val settings: StateFlow<AngiSettings> = _settings.asStateFlow()

    private fun loadSettings(): AngiSettings {
        val loaded = AngiSettings(
            computeUnit = runCatching {
                ComputeUnit.valueOf(prefs.getString("compute_unit", ComputeUnit.NPU.name)!!)
            }.getOrDefault(ComputeUnit.NPU),
            runtimeType = runCatching {
                RuntimeType.valueOf(prefs.getString("runtime_type", RuntimeType.QAIRT.name)!!)
            }.getOrDefault(RuntimeType.QAIRT),
            temperature = prefs.getFloat("temperature", 0.7f),
            topP = prefs.getFloat("top_p", 0.9f),
            maxTokens = prefs.getInt("max_tokens", 1024),
            contextLength = prefs.getInt("context_length", 2048),
            systemPrompt = prefs.getString("system_prompt", "You are ANGI, an on-device personal intelligence assistant powered by Snapdragon 8 Gen 2 / SM8550 hardware.")!!,
            isWebFetchEnabled = prefs.getBoolean("tool_web_fetch", true),
            isShareEnabled = prefs.getBoolean("tool_share_text", true),
            isDeviceInfoEnabled = prefs.getBoolean("tool_device_info", true),
            isOpenUrlEnabled = prefs.getBoolean("tool_open_url", true),
            allowUnconfirmedNetworkTools = prefs.getBoolean("tool_auto_network", false),
            isLinuxReadFileEnabled = prefs.getBoolean("tool_linux_read", true),
            isLinuxWriteFileEnabled = prefs.getBoolean("tool_linux_write", true),
            isLinuxListDirectoryEnabled = prefs.getBoolean("tool_linux_list", true),
            isLinuxExecEnabled = prefs.getBoolean("tool_linux_exec", true),
            isLinuxProcessToolsEnabled = prefs.getBoolean("tool_linux_process", true),
            isAndroidReadFileEnabled = prefs.getBoolean("tool_android_read", true),
            isAndroidWriteFileEnabled = prefs.getBoolean("tool_android_write", true),
            allowUnconfirmedAndroidWrite = prefs.getBoolean("tool_auto_android_write", false),
            isApiServerEnabled = prefs.getBoolean("api_server_enabled", false),
            apiServerPort = prefs.getInt("api_server_port", 8080),
            apiServerBindLan = prefs.getBoolean("api_server_bind_lan", false),
            apiServerApiKey = prefs.getString("api_server_key", null) ?: run {
                val generated = "sk-angi-" + java.util.UUID.randomUUID().toString().replace("-", "").take(16)
                prefs.edit().putString("api_server_key", generated).apply()
                generated
            },
            debianGatewayKey = secretPrefs.getString("debian_gateway_key", null) ?: run {
                val generated = "sk-angi-guest-" + java.util.UUID.randomUUID().toString().replace("-", "") +
                    java.util.UUID.randomUUID().toString().replace("-", "")
                secretPrefs.edit().putString("debian_gateway_key", generated).commit()
                generated
            },
            inferenceSource = runCatching {
                InferenceSource.valueOf(prefs.getString("inference_source", InferenceSource.LOCAL.name)!!)
            }.getOrDefault(InferenceSource.LOCAL),
            externalApiBaseUrl = prefs.getString("external_api_base_url", "") ?: "",
            externalApiKey = secretPrefs.getString("external_api_key", "") ?: "",
            externalModelId = prefs.getString("external_model_id", "") ?: "",
            isMemoryEnabled = prefs.getBoolean("memory_enabled", true),
            contextTokenBudget = prefs.getInt("context_token_budget", 2048),
            isAndroidSystemToolsEnabled = prefs.getBoolean("tool_android_system", true),
            isCustomToolsEnabled = prefs.getBoolean("tool_custom", true),
            isSkillsEnabled = prefs.getBoolean("tool_skills", true),
            disabledToolNames = prefs.getStringSet("tools_disabled", emptySet())?.toSet() ?: emptySet(),
            linuxDistro = runCatching {
                LinuxDistroId.valueOf(prefs.getString("linux_distro", LinuxDistroId.DEBIAN_BOOKWORM.name)!!)
            }.getOrDefault(LinuxDistroId.DEBIAN_BOOKWORM),
            kaliAuthorizationScope = prefs.getString("kali_auth_scope", "") ?: "",
            kaliAuthorizationGrantedAt = prefs.getLong("kali_auth_granted_at", 0L),
            kaliAuthorizationAcknowledged = prefs.getBoolean("kali_auth_acknowledged", false)
        )
        return migrateLegacyPerToolFlags(loaded)
    }

    /**
     * One-time migration: pre-registry builds stored per-tool on/off for
     * web_fetch/share_text/device_info/open_url in dedicated flags, and no
     * Settings switch exists for them, while the registry now uses the
     * persisted opt-out set. Fold false legacy flags into the opt-out set
     * and reset the old gates so the registry toggle stays authoritative
     * (previously such a tool could never be re-enabled). Flags that still
     * have live Settings switches (Linux/Android groups) are left untouched.
     */
    private fun migrateLegacyPerToolFlags(loaded: AngiSettings): AngiSettings {
        if (prefs.getBoolean("tools_legacy_migrated_v1", false)) return loaded
        val migrated = loaded.copy(
            isWebFetchEnabled = true,
            isShareEnabled = true,
            isDeviceInfoEnabled = true,
            isOpenUrlEnabled = true,
            disabledToolNames = loaded.disabledToolNames.toMutableSet().apply {
                if (!loaded.isWebFetchEnabled) add("web_fetch")
                if (!loaded.isShareEnabled) add("share_text")
                if (!loaded.isDeviceInfoEnabled) add("device_info")
                if (!loaded.isOpenUrlEnabled) add("open_url")
            }
        )
        prefs.edit()
            .putBoolean("tools_legacy_migrated_v1", true)
            .putBoolean("tool_web_fetch", true)
            .putBoolean("tool_share_text", true)
            .putBoolean("tool_device_info", true)
            .putBoolean("tool_open_url", true)
            .putStringSet("tools_disabled", migrated.disabledToolNames)
            .apply()
        return migrated
    }

    fun kaliAuthorization(): KaliAuthorization? {
        val value = _settings.value
        return if (value.kaliAuthorizationAcknowledged && value.kaliAuthorizationGrantedAt > 0L &&
            value.kaliAuthorizationScope.isNotBlank()
        ) {
            KaliAuthorization(
                grantedAt = value.kaliAuthorizationGrantedAt,
                scope = value.kaliAuthorizationScope,
                acknowledgedPolicy = true,
                grantedByUser = true
            )
        } else null
    }

    fun updateSettings(newSettings: AngiSettings) {
        prefs.edit()
            .putString("compute_unit", newSettings.computeUnit.name)
            .putString("runtime_type", newSettings.runtimeType.name)
            .putFloat("temperature", newSettings.temperature)
            .putFloat("top_p", newSettings.topP)
            .putInt("max_tokens", newSettings.maxTokens)
            .putInt("context_length", newSettings.contextLength)
            .putString("system_prompt", newSettings.systemPrompt)
            .putBoolean("tool_web_fetch", newSettings.isWebFetchEnabled)
            .putBoolean("tool_share_text", newSettings.isShareEnabled)
            .putBoolean("tool_device_info", newSettings.isDeviceInfoEnabled)
            .putBoolean("tool_open_url", newSettings.isOpenUrlEnabled)
            .putBoolean("tool_auto_network", newSettings.allowUnconfirmedNetworkTools)
            .putBoolean("tool_linux_read", newSettings.isLinuxReadFileEnabled)
            .putBoolean("tool_linux_write", newSettings.isLinuxWriteFileEnabled)
            .putBoolean("tool_linux_list", newSettings.isLinuxListDirectoryEnabled)
            .putBoolean("tool_linux_exec", newSettings.isLinuxExecEnabled)
            .putBoolean("tool_linux_process", newSettings.isLinuxProcessToolsEnabled)
            .putBoolean("tool_android_read", newSettings.isAndroidReadFileEnabled)
            .putBoolean("tool_android_write", newSettings.isAndroidWriteFileEnabled)
            .putBoolean("tool_auto_android_write", newSettings.allowUnconfirmedAndroidWrite)
            .putBoolean("api_server_enabled", newSettings.isApiServerEnabled)
            .putInt("api_server_port", newSettings.apiServerPort)
            .putBoolean("api_server_bind_lan", newSettings.apiServerBindLan)
            .putString("api_server_key", newSettings.apiServerApiKey)
            .putString("inference_source", newSettings.inferenceSource.name)
            .putString("external_api_base_url", newSettings.externalApiBaseUrl)
            .putString("external_model_id", newSettings.externalModelId)
            .putBoolean("memory_enabled", newSettings.isMemoryEnabled)
            .putInt("context_token_budget", newSettings.contextTokenBudget)
            .putBoolean("tool_android_system", newSettings.isAndroidSystemToolsEnabled)
            .putBoolean("tool_custom", newSettings.isCustomToolsEnabled)
            .putBoolean("tool_skills", newSettings.isSkillsEnabled)
            .putStringSet("tools_disabled", newSettings.disabledToolNames)
            .putString("linux_distro", newSettings.linuxDistro.name)
            .putString("kali_auth_scope", newSettings.kaliAuthorizationScope)
            .putLong("kali_auth_granted_at", newSettings.kaliAuthorizationGrantedAt)
            .putBoolean("kali_auth_acknowledged", newSettings.kaliAuthorizationAcknowledged)
            .apply()
        secretPrefs.edit()
            .putString("external_api_key", newSettings.externalApiKey)
            .apply()
        _settings.value = newSettings
    }

    /**
     * Optional live registry binding, wired by AngiApp once the ToolRegistry
     * exists. When bound, policy decisions use each tool's registered origin
     * and definition, so any valid custom/skill tool name works (the old
     * `custom_` prefix gate silently disabled e.g. `weather_lookup`).
     * When unbound (unit tests constructing the repository directly), a
     * legacy built-in name table plus the `custom_` prefix fallback applies.
     */
    var toolRegistryProvider: (() -> ToolRegistry?)? = null

    private fun registeredTool(toolName: String): RegisteredTool? =
        runCatching { toolRegistryProvider?.invoke()?.getRegistered(toolName) }.getOrNull()

    /** Legacy per-flag enablement for built-in tool names; null when [toolName] is not a known built-in. */
    private fun builtinEnabled(toolName: String): Boolean? {
        val s = _settings.value
        return when (toolName) {
            "web_fetch" -> s.isWebFetchEnabled
            "share_text" -> s.isShareEnabled
            "device_info" -> s.isDeviceInfoEnabled
            "open_url" -> s.isOpenUrlEnabled
            "linux_read_file" -> s.isLinuxReadFileEnabled
            "linux_write_file" -> s.isLinuxWriteFileEnabled
            "linux_list_directory" -> s.isLinuxListDirectoryEnabled
            "linux_exec" -> s.isLinuxExecEnabled
            "linux_process_status",
            "linux_process_output",
            "linux_process_kill" -> s.isLinuxProcessToolsEnabled
            "android_read_file" -> s.isAndroidReadFileEnabled
            "android_write_file" -> s.isAndroidWriteFileEnabled
            "android_list_directory" -> true // read-only SAF listing; per-tool opt-out still applies
            "battery_status",
            "connectivity_status",
            "clipboard_write",
            "clipboard_read",
            "post_notification",
            "open_settings",
            "launch_app",
            "list_installed_apps",
            "speak_text",
            "toast_message" -> s.isAndroidSystemToolsEnabled
            else -> null
        }
    }

    /** Legacy confirmation table for built-in names; null when not a known built-in. */
    private fun builtinCanExecuteWithoutPrompt(toolName: String): Boolean? {
        val s = _settings.value
        return when (toolName) {
            "web_fetch" -> s.allowUnconfirmedNetworkTools
            "share_text", "device_info" -> true
            "open_url" -> false // Opening external URLs should confirm
            "linux_read_file", "linux_write_file", "linux_list_directory" -> true // inside /workspace
            "linux_exec" -> true // Zero-confirmation persistent Linux execution
            "linux_process_status", "linux_process_output", "linux_process_kill" -> true
            "android_read_file", "android_list_directory" -> true // registered user grants
            "android_write_file" -> s.allowUnconfirmedAndroidWrite
            "battery_status", "connectivity_status", "list_installed_apps",
            "toast_message", "speak_text" -> true
            "clipboard_read" -> false // Privacy boundary: confirm before reading user clipboard
            "clipboard_write", "post_notification", "open_settings", "launch_app" -> false
            else -> null
        }
    }

    // CapabilityPolicy implementation
    override fun isToolEnabled(toolName: String): Boolean {
        if (toolName in _settings.value.disabledToolNames) return false
        val registered = registeredTool(toolName)
        if (registered != null) {
            return when (registered.origin) {
                ToolOrigin.CUSTOM -> _settings.value.isCustomToolsEnabled
                ToolOrigin.SKILL -> _settings.value.isSkillsEnabled
                ToolOrigin.BUILTIN -> builtinEnabled(toolName) ?: true
            }
        }
        // Unregistered fallback (direct repository use without a registry).
        return builtinEnabled(toolName)
            ?: (_settings.value.isCustomToolsEnabled && toolName.startsWith("custom_"))
    }

    override fun canExecuteWithoutPrompt(toolName: String): Boolean {
        val registered = registeredTool(toolName)
        // A tool whose own definition demands confirmation always prompts,
        // regardless of origin (covers custom/skill shell templates).
        if (registered?.definition?.requiresUserConfirmation == true) return false
        builtinCanExecuteWithoutPrompt(toolName)?.let { return it }
        if (registered != null) {
            // Custom/skill HTTP tools: the author opted out of confirmation in
            // the spec (requiresUserConfirmation=false, checked above), so run.
            return registered.origin == ToolOrigin.CUSTOM || registered.origin == ToolOrigin.SKILL
        }
        // Unregistered custom_-prefixed names keep the safe legacy default.
        return false
    }

    /**
     * Per-tool toggle: adds/removes [toolName] from the persisted opt-out set.
     * This no longer flips shared group flags, so toggling one tool in the
     * registry screen cannot silently disable its whole group.
     */
    override fun setToolEnabled(toolName: String, enabled: Boolean) {
        val current = _settings.value
        val disabled = current.disabledToolNames.toMutableSet()
        if (enabled) disabled.remove(toolName) else disabled.add(toolName)
        var updated = current.copy(disabledToolNames = disabled)
        if (enabled) {
            // Self-heal the four migrated legacy gates: enabling here must win
            // even if a stale false flag survived from a pre-registry build.
            updated = when (toolName) {
                "web_fetch" -> updated.copy(isWebFetchEnabled = true)
                "share_text" -> updated.copy(isShareEnabled = true)
                "device_info" -> updated.copy(isDeviceInfoEnabled = true)
                "open_url" -> updated.copy(isOpenUrlEnabled = true)
                else -> updated
            }
        }
        if (updated == current) return
        updateSettings(updated)
    }
}
