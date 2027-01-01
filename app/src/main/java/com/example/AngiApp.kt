package com.example

import android.app.Application
import androidx.room.Room
import com.example.angi.data.db.AngiDatabase
import com.example.angi.data.db.ConversationRepository
import com.example.angi.data.db.RoomConversationRepository
import com.example.angi.data.models.LocalModelRepository
import com.example.angi.data.models.ModelRepository
import com.example.angi.data.saf.DefaultAndroidSharedResourceRegistry
import com.example.angi.data.settings.SettingsRepository
import com.example.angi.domain.context.ContextManager
import com.example.angi.domain.conversation.ConversationService
import com.example.angi.domain.environment.LinuxEnvironmentManager
import com.example.angi.domain.inference.InferenceEngine
import com.example.angi.domain.memory.MemoryService
import com.example.angi.domain.saf.AndroidSharedResourceRegistry
import com.example.angi.domain.tools.ToolExecutor
import com.example.angi.domain.tools.ToolRegistry
import com.example.angi.runtime.geniex.GenieXInferenceEngine
import com.example.angi.runtime.openai.OpenAiCompatibleInferenceEngine
import com.example.angi.runtime.proot.LinuxSandboxManager
import com.example.angi.tools.android.AndroidListDirectoryTool
import com.example.angi.tools.android.AndroidReadFileTool
import com.example.angi.tools.android.BatteryStatusTool
import com.example.angi.tools.android.ClipboardReadTool
import com.example.angi.tools.android.ClipboardWriteTool
import com.example.angi.tools.android.ConnectivityStatusTool
import com.example.angi.tools.android.LaunchAppTool
import com.example.angi.tools.android.ListInstalledAppsTool
import com.example.angi.tools.android.OpenSettingsTool
import com.example.angi.tools.android.PostNotificationTool
import com.example.angi.tools.android.SpeakTextTool
import com.example.angi.tools.android.ToastTool
import com.example.angi.tools.android.AndroidWriteFileTool
import com.example.angi.tools.extensible.CustomToolRepository
import com.example.angi.tools.extensible.DynamicToolProvider
import com.example.angi.tools.extensible.SkillCatalog
import com.example.angi.tools.extensible.SkillRepository
import com.example.angi.tools.impl.DeviceInfoTool
import com.example.angi.tools.impl.OpenUrlTool
import com.example.angi.tools.impl.ShareTextTool
import com.example.angi.tools.impl.WebFetchTool
import com.example.angi.tools.linux.LinuxExecTool
import com.example.angi.tools.linux.LinuxListDirectoryTool
import com.example.angi.tools.linux.LinuxProcessKillTool
import com.example.angi.tools.linux.LinuxProcessOutputTool
import com.example.angi.tools.linux.LinuxProcessStatusTool
import com.example.angi.tools.linux.LinuxReadFileTool
import com.example.angi.tools.linux.LinuxWriteFileTool
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File

class AngiApp : Application() {

    lateinit var database: AngiDatabase
        private set

    lateinit var conversationRepository: ConversationRepository
        private set

    lateinit var modelRepository: ModelRepository
        private set

    lateinit var settingsRepository: SettingsRepository
        private set

    lateinit var linuxSandboxManager: LinuxSandboxManager
        private set

    val linuxEnvironmentManager: LinuxEnvironmentManager
        get() = linuxSandboxManager

    lateinit var androidSharedResourceRegistry: AndroidSharedResourceRegistry
        private set

    lateinit var toolRegistry: ToolRegistry
        private set

    lateinit var customToolRepository: CustomToolRepository
        private set

    lateinit var dynamicToolProvider: DynamicToolProvider
        private set

    lateinit var skillRepository: SkillRepository
        private set

    lateinit var skillCatalog: SkillCatalog
        private set

    lateinit var toolExecutor: ToolExecutor
        private set

    lateinit var inferenceEngine: InferenceEngine
        private set

    lateinit var externalInferenceEngine: OpenAiCompatibleInferenceEngine
        private set

    lateinit var memoryService: MemoryService
        private set

    lateinit var contextManager: ContextManager
        private set

    lateinit var conversationService: ConversationService
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this

        // Requirement A3: Native logging from JNI, llama.cpp, and QAIRT remains observable,
        // while emulator-specific OpenGL ES attribute binding messages are cleanly filtered.
        startNativeLogForwarder()

        database = Room.databaseBuilder(
            applicationContext,
            AngiDatabase::class.java,
            "angi_local.db"
        ).addMigrations(AngiDatabase.MIGRATION_1_2, AngiDatabase.MIGRATION_2_3)
            .fallbackToDestructiveMigration()
            .build()

        conversationRepository = RoomConversationRepository(database.conversationDao())
        modelRepository = LocalModelRepository(applicationContext, database.modelDao())
        settingsRepository = SettingsRepository(applicationContext)
        memoryService = MemoryService(database.memoryDao())
        contextManager = ContextManager()

        // Checkpoint B & Linux Userspace Sandbox: unified rootless PRoot manager (Debian or Kali)
        linuxSandboxManager = LinuxSandboxManager(applicationContext)
        runCatching {
            linuxSandboxManager.selectDistro(settingsRepository.settings.value.linuxDistro)
            linuxSandboxManager.authorizeKaliToolkit(settingsRepository.kaliAuthorization())
        }
        androidSharedResourceRegistry = DefaultAndroidSharedResourceRegistry(applicationContext)

        toolRegistry = ToolRegistry().apply {
            // General / Hardware tools
            register(ShareTextTool(applicationContext))
            register(DeviceInfoTool(applicationContext))
            register(WebFetchTool())
            register(OpenUrlTool(applicationContext))

            // Real Linux Userspace Execution Tools (PRoot + Debian ARM64)
            register(LinuxExecTool(linuxSandboxManager))
            register(LinuxProcessStatusTool(linuxSandboxManager))
            register(LinuxProcessOutputTool(linuxSandboxManager))
            register(LinuxProcessKillTool(linuxSandboxManager))

            // Linux Filesystem Tools
            val pathResolverProvider = { linuxSandboxManager.getPathResolver() }
            register(LinuxReadFileTool(pathResolverProvider))
            register(LinuxWriteFileTool(pathResolverProvider))
            register(LinuxListDirectoryTool(pathResolverProvider))

            // Checkpoint B Android Shared Storage SAF Tools
            register(AndroidReadFileTool(applicationContext, androidSharedResourceRegistry))
            register(AndroidWriteFileTool(applicationContext, androidSharedResourceRegistry))
            register(AndroidListDirectoryTool(applicationContext, androidSharedResourceRegistry))

            // Real Android system interaction tools (permission-gated)
            register(BatteryStatusTool(applicationContext))
            register(ConnectivityStatusTool(applicationContext))
            register(ClipboardWriteTool(applicationContext))
            register(ClipboardReadTool(applicationContext))
            register(PostNotificationTool(applicationContext))
            register(OpenSettingsTool(applicationContext))
            register(LaunchAppTool(applicationContext))
            register(ListInstalledAppsTool(applicationContext))
            register(SpeakTextTool(applicationContext))
            register(ToastTool(applicationContext))
        }

        // Extensible user-defined tools backed by the canonical PRoot shell
        customToolRepository = CustomToolRepository(File(filesDir, "custom_tools.json"))
        dynamicToolProvider = DynamicToolProvider(
            repository = customToolRepository,
            shellBridge = { command, context ->
                val runResult = linuxSandboxManager.shellFor(context.conversationId).run(command)
                val success = runResult["success"] as? Boolean ?: false
                val stdout = runResult["stdout"]?.toString().orEmpty()
                val stderr = runResult["stderr"]?.toString().orEmpty()
                val exitCode = runResult["exit_code"] as? Int ?: 0
                com.example.angi.domain.tools.ToolResult(
                    callId = "custom_shell",
                    toolName = "custom_shell",
                    isSuccess = success,
                    output = buildString {
                        append(stdout)
                        if (stderr.isNotEmpty()) {
                            if (isNotEmpty()) append('\n')
                            append("[stderr]\n").append(stderr)
                        }
                        if (isEmpty()) append("(Exit code $exitCode)")
                    },
                    error = if (!success) "Exit code $exitCode" else null
                )
            }
        )
        dynamicToolProvider.syncInto(toolRegistry)

        // Custom skills: user-installed instruction bundles + bundled tools.
        skillRepository = SkillRepository(File(filesDir, "skills"))
        seedBundledSkills()
        skillCatalog = SkillCatalog(skillRepository)
        syncSkills()
        // Bind the live registry so capability policy sees each tool's origin
        // and definition (any valid custom/skill tool name is then honoured).
        settingsRepository.toolRegistryProvider = { toolRegistry }

        toolExecutor = ToolExecutor(toolRegistry, settingsRepository)
        inferenceEngine = GenieXInferenceEngine(applicationContext)
        externalInferenceEngine = OpenAiCompatibleInferenceEngine(settingsRepository)

        conversationService = ConversationService(
            conversationRepository = conversationRepository,
            modelRepository = modelRepository,
            settingsRepository = settingsRepository,
            inferenceEngine = inferenceEngine,
            externalInferenceEngine = externalInferenceEngine,
            toolRegistry = toolRegistry,
            toolExecutor = toolExecutor,
            memoryService = memoryService,
            contextManager = contextManager,
            skillCatalog = skillCatalog
        )

        CoroutineScope(Dispatchers.IO).launch {
            modelRepository.initializeBundledOrPresetModels()
            val active = modelRepository.getActiveModel()
            if (active != null) {
                inferenceEngine.loadModel(active)
            }
        }

        if (settingsRepository.settings.value.isApiServerEnabled) {
            com.example.angi.api.OpenAiApiService.start(this)
        }
    }

    /**
     * Re-registers bundled tools for every currently installed skill.
     * Disabled/deleted skills lose their tools; enabled skills gain theirs.
     * Called at startup and after any skill import/toggle/delete.
     */
    fun syncSkills() {
        val skills = skillRepository.load()
        val liveIds = skills.filter { it.enabled }.map { it.id }.toSet()
        // Remove tools of skills that no longer exist or are disabled.
        for (skillId in dynamicToolProvider.skillOwnerIdsSnapshot()) {
            if (skillId !in liveIds) dynamicToolProvider.removeSkillTools(toolRegistry, skillId)
        }
        for (skill in skills) {
            if (skill.enabled) {
                dynamicToolProvider.syncSkillInto(toolRegistry, skill.id, skill.registerableTools)
            }
        }
    }

    /**
     * Copies bundled asset skills into filesDir/skills on first run (never overwrites).
     * A marker file records that seeding already happened, so a bundled skill the
     * user explicitly deletes in Settings is not resurrected on the next start.
     */
    private fun seedBundledSkills() {
        runCatching {
            val root = File(filesDir, "skills")
            val marker = File(root, ".bundled-assets-seeded-v1")
            if (marker.exists()) return@runCatching
            val bundledIds = assets.list("skills")?.toList().orEmpty()
            for (id in bundledIds) {
                val destDir = File(root, id)
                if (destDir.exists()) continue
                destDir.mkdirs()
                for (assetPath in assets.list("skills/$id").orEmpty()) {
                    assets.open("skills/$id/$assetPath").use { input ->
                        File(destDir, assetPath).outputStream().use { output ->
                            input.copyTo(output)
                        }
                    }
                }
            }
            root.mkdirs()
            marker.writeText("seeded\n")
        }.onFailure { android.util.Log.w("AngiApp", "Bundled skill seeding skipped: ${it.message}") }
    }

    private fun startNativeLogForwarder() {
        try {
            val pipe = android.system.Os.pipe()
            android.system.Os.dup2(pipe[1], android.system.OsConstants.STDERR_FILENO)
            android.system.Os.close(pipe[1])

            Thread({
                try {
                    val reader = java.io.BufferedReader(java.io.InputStreamReader(java.io.FileInputStream(pipe[0])))
                    while (true) {
                        val line = reader.readLine() ?: break
                        // Filter out benign emulator OpenGL ES / host driver attribute binding chatter
                        if (line.contains("s_glBindAttribLocation") || line.contains("bind attrib")) {
                            continue
                        }
                        // Keep all native runtime, JNI, llama.cpp, and QAIRT diagnostics observable at INFO level
                        android.util.Log.i("NativeStderr", line)
                    }
                } catch (_: Throwable) {}
            }, "angi-native-stderr-forwarder").apply {
                isDaemon = true
                start()
            }
        } catch (e: Throwable) {
            android.util.Log.w("AngiApp", "Could not initialize native stderr forwarder: ${e.message}")
        }
    }

    companion object {
        lateinit var instance: AngiApp
            private set
    }
}
