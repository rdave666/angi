package com.example.angi.tools.android

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.example.angi.domain.tools.AngiTool
import com.example.angi.domain.tools.ToolCategory
import com.example.angi.domain.tools.ToolDefinition
import com.example.angi.domain.tools.ToolExecutionContext
import com.example.angi.domain.tools.ToolParameter
import com.example.angi.domain.tools.ToolResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

private fun invalidArgs(definition: ToolDefinition, message: String): ToolResult = ToolResult(
    callId = definition.name,
    toolName = definition.name,
    isSuccess = false,
    output = message,
    error = "INVALID_ARGUMENTS"
)

private fun failed(definition: ToolDefinition, error: String, output: String): ToolResult = ToolResult(
    callId = definition.name,
    toolName = definition.name,
    isSuccess = false,
    output = output,
    error = error
)

private fun succeeded(definition: ToolDefinition, output: String): ToolResult = ToolResult(
    callId = definition.name,
    toolName = definition.name,
    isSuccess = true,
    output = output
)

/** Reads real battery state from the ACTION_BATTERY_CHANGED sticky broadcast. */
class BatteryStatusTool(context: Context) : AngiTool {
    private val appContext = context.applicationContext

    override val definition: ToolDefinition = ToolDefinition(
        name = "battery_status",
        description = "Read the device's real battery level, charging state, plugged source, temperature and health.",
        parameters = emptyMap(),
        requiredParameters = emptyList(),
        requiresUserConfirmation = false,
        category = ToolCategory.DEVICE
    )

    override suspend fun execute(arguments: Map<String, Any?>): ToolResult =
        execute(arguments, ToolExecutionContext("default"))

    override suspend fun execute(arguments: Map<String, Any?>, context: ToolExecutionContext): ToolResult =
        withContext(Dispatchers.Default) {
            val intent = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                ?: return@withContext failed(
                    definition,
                    "BATTERY_UNAVAILABLE",
                    "Battery status unavailable: no sticky ACTION_BATTERY_CHANGED broadcast"
                )

            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            val percent = if (level >= 0 && scale > 0) level * 100.0 / scale else null
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
            val pluggedTypes = buildList {
                if (plugged and BatteryManager.BATTERY_PLUGGED_AC != 0) add("AC")
                if (plugged and BatteryManager.BATTERY_PLUGGED_USB != 0) add("USB")
                if (plugged and BatteryManager.BATTERY_PLUGGED_WIRELESS != 0) add("WIRELESS")
            }
            val rawTemp = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            val temperatureCelsius = if (rawTemp != Int.MIN_VALUE) rawTemp / 10.0 else null
            val health = healthName(intent.getIntExtra(BatteryManager.EXTRA_HEALTH, -1))
            val lowPower = intent.getBooleanExtra(BatteryManager.EXTRA_BATTERY_LOW, false)

            val json = JSONObject().apply {
                put("level", if (level >= 0) level else JSONObject.NULL)
                put("scale", if (scale > 0) scale else JSONObject.NULL)
                put("percent", percent ?: JSONObject.NULL)
                put("charging", charging)
                put("plugged", plugged)
                put("pluggedTypes", JSONArray(pluggedTypes))
                put("temperatureCelsius", temperatureCelsius ?: JSONObject.NULL)
                put("health", health)
                put("lowPower", lowPower)
            }
            succeeded(definition, json.toString(2))
        }

    private fun healthName(value: Int): String = when (value) {
        BatteryManager.BATTERY_HEALTH_GOOD -> "GOOD"
        BatteryManager.BATTERY_HEALTH_OVERHEAT -> "OVERHEAT"
        BatteryManager.BATTERY_HEALTH_DEAD -> "DEAD"
        BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "OVER_VOLTAGE"
        BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE -> "UNSPECIFIED_FAILURE"
        BatteryManager.BATTERY_HEALTH_COLD -> "COLD"
        else -> "UNKNOWN"
    }
}

/** Reads real active network transports and online state; Wi-Fi SSID only where permitted. */
class ConnectivityStatusTool(context: Context) : AngiTool {
    private val appContext = context.applicationContext

    override val definition: ToolDefinition = ToolDefinition(
        name = "connectivity_status",
        description = "Inspect the real active Android network, transport types, online/link status and (where permitted) Wi-Fi SSID.",
        parameters = emptyMap(),
        requiredParameters = emptyList(),
        requiresUserConfirmation = false,
        category = ToolCategory.NETWORK
    )

    override suspend fun execute(arguments: Map<String, Any?>): ToolResult =
        execute(arguments, ToolExecutionContext("default"))

    override suspend fun execute(arguments: Map<String, Any?>, context: ToolExecutionContext): ToolResult =
        withContext(Dispatchers.IO) {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return@withContext failed(
                    definition,
                    "CONNECTIVITY_UNAVAILABLE",
                    "ConnectivityManager is unavailable"
                )

            val network = cm.activeNetwork
            val caps = network?.let { runCatching { cm.getNetworkCapabilities(it) }.getOrNull() }
            val transports = buildList {
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) add("Wifi")
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true) add("Cellular")
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true) add("Ethernet")
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) add("VPN")
            }
            val linkUp = network != null && caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
            val online = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true

            val wifiSsid = when {
                Build.VERSION.SDK_INT >= 34 -> "unavailable on this Android version"
                ContextCompat.checkSelfPermission(
                    appContext,
                    Manifest.permission.ACCESS_WIFI_STATE
                ) != PackageManager.PERMISSION_GRANTED -> "permission denied"
                else -> {
                    val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                    @Suppress("DEPRECATION")
                    val raw = runCatching { wm?.connectionInfo?.ssid }.getOrNull()
                    raw?.trim('"')?.takeIf { it.isNotEmpty() } ?: "unavailable"
                }
            }

            val json = JSONObject().apply {
                put("activeNetwork", network?.toString() ?: JSONObject.NULL)
                put("transports", JSONArray(transports))
                put("online", online)
                put("linkStatus", if (linkUp) "up" else "down")
                put("wifiSsid", wifiSsid)
            }
            succeeded(definition, json.toString(2))
        }
}

/** Writes text to the Android primary clipboard on the main thread. */
class ClipboardWriteTool(context: Context) : AngiTool {
    private val appContext = context.applicationContext

    override val definition: ToolDefinition = ToolDefinition(
        name = "clipboard_write",
        description = "Write text to the device clipboard.",
        parameters = mapOf("text" to ToolParameter("string", "Text to copy to the clipboard")),
        requiredParameters = listOf("text"),
        requiresUserConfirmation = false,
        category = ToolCategory.DEVICE
    )

    override suspend fun execute(arguments: Map<String, Any?>): ToolResult =
        execute(arguments, ToolExecutionContext("default"))

    override suspend fun execute(arguments: Map<String, Any?>, context: ToolExecutionContext): ToolResult =
        withContext(Dispatchers.Main) {
            val text = arguments["text"]?.toString()
                ?: return@withContext invalidArgs(definition, "Missing required argument 'text'")
            val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                ?: return@withContext failed(definition, "CLIPBOARD_UNAVAILABLE", "ClipboardManager is unavailable")
            runCatching {
                cm.setPrimaryClip(ClipData.newPlainText("ANGI", text))
            }.getOrElse { e ->
                return@withContext failed(definition, "CLIPBOARD_ERROR", "Failed to write clipboard: ${e.localizedMessage}")
            }
            succeeded(definition, "Copied ${text.length} characters to the clipboard.")
        }
}

/** Reads the clipboard; privacy-sensitive so confirmation is required by definition. */
class ClipboardReadTool(context: Context) : AngiTool {
    private val appContext = context.applicationContext

    override val definition: ToolDefinition = ToolDefinition(
        name = "clipboard_read",
        description = "Read text from the device clipboard (requires user confirmation because clipboard contents are private).",
        parameters = emptyMap(),
        requiredParameters = emptyList(),
        requiresUserConfirmation = true,
        category = ToolCategory.DEVICE
    )

    override suspend fun execute(arguments: Map<String, Any?>): ToolResult =
        execute(arguments, ToolExecutionContext("default"))

    override suspend fun execute(arguments: Map<String, Any?>, context: ToolExecutionContext): ToolResult =
        withContext(Dispatchers.Main) {
            val cm = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                ?: return@withContext failed(definition, "CLIPBOARD_UNAVAILABLE", "ClipboardManager is unavailable")
            runCatching {
                if (!cm.hasPrimaryClip()) {
                    return@withContext succeeded(definition, "Clipboard is empty.")
                }
                val clip = cm.primaryClip
                val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
                if (text == null) {
                    failed(definition, "NO_TEXT", "Primary clip contains no text.")
                } else {
                    succeeded(definition, text)
                }
            }.getOrElse { e ->
                failed(definition, "CLIPBOARD_ERROR", "Failed to read clipboard: ${e.localizedMessage}")
            }
        }
}

/** Posts a real Android notification; truthfully fails when POST_NOTIFICATIONS is denied. */
class PostNotificationTool(context: Context) : AngiTool {
    private val appContext = context.applicationContext

    override val definition: ToolDefinition = ToolDefinition(
        name = "post_notification",
        description = "Post a visible Android notification with the given title and message (requires user confirmation).",
        parameters = mapOf(
            "title" to ToolParameter("string", "Notification title"),
            "message" to ToolParameter("string", "Notification body text")
        ),
        requiredParameters = listOf("title", "message"),
        requiresUserConfirmation = true,
        category = ToolCategory.DEVICE
    )

    override suspend fun execute(arguments: Map<String, Any?>): ToolResult =
        execute(arguments, ToolExecutionContext("default"))

    override suspend fun execute(arguments: Map<String, Any?>, context: ToolExecutionContext): ToolResult =
        withContext(Dispatchers.Default) {
            val title = arguments["title"]?.toString()
                ?: return@withContext invalidArgs(definition, "Missing required argument 'title'")
            val message = arguments["message"]?.toString()
                ?: return@withContext invalidArgs(definition, "Missing required argument 'message'")

            if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(
                    appContext,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                return@withContext failed(
                    definition,
                    "PERMISSION_DENIED",
                    "POST_NOTIFICATIONS permission is not granted; notification was not posted"
                )
            }

            val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return@withContext failed(
                    definition,
                    "NOTIFICATION_UNAVAILABLE",
                    "NotificationManager is unavailable"
                )
            val channelId = "angi_agent_notifications"
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(
                    NotificationChannel(channelId, "ANGI Notifications", NotificationManager.IMPORTANCE_DEFAULT)
                )
            }
            val id = NEXT_NOTIFICATION_ID.getAndIncrement()
            val notification = Notification.Builder(appContext, channelId)
                .setContentTitle(title)
                .setContentText(message)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setAutoCancel(true)
                .build()
            runCatching {
                nm.notify(id, notification)
            }.getOrElse { e ->
                return@withContext failed(
                    definition,
                    if (e is SecurityException) "PERMISSION_DENIED" else "NOTIFICATION_ERROR",
                    "Failed to post notification: ${e.localizedMessage}"
                )
            }
            succeeded(definition, "Posted notification with id=$id: $title")
        }

    private companion object {
        val NEXT_NOTIFICATION_ID = AtomicInteger(1000)
    }
}

/** Opens real Android system Settings screens. */
class OpenSettingsTool(context: Context) : AngiTool {
    private val appContext = context.applicationContext

    override val definition: ToolDefinition = ToolDefinition(
        name = "open_settings",
        description = "Open an Android system settings screen (general, wifi, security, developer, battery, locale).",
        parameters = mapOf(
            "section" to ToolParameter("string", "One of: general, wifi, security, developer, battery, locale")
        ),
        requiredParameters = listOf("section"),
        requiresUserConfirmation = true,
        category = ToolCategory.DEVICE
    )

    override suspend fun execute(arguments: Map<String, Any?>): ToolResult =
        execute(arguments, ToolExecutionContext("default"))

    override suspend fun execute(arguments: Map<String, Any?>, context: ToolExecutionContext): ToolResult =
        withContext(Dispatchers.Main) {
            val section = arguments["section"]?.toString()?.lowercase(Locale.US)
                ?: return@withContext invalidArgs(definition, "Missing required argument 'section'")
            val action = when (section) {
                "general" -> Settings.ACTION_SETTINGS
                "wifi" -> Settings.ACTION_WIFI_SETTINGS
                "security" -> Settings.ACTION_SECURITY_SETTINGS
                "developer" -> Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS
                "battery" -> Settings.ACTION_POWER_USAGE_SUMMARY
                "locale" -> Settings.ACTION_LOCALE_SETTINGS
                else -> return@withContext invalidArgs(
                    definition,
                    "Unknown settings section '$section'; expected general|wifi|security|developer|battery|locale"
                )
            }
            val intent = Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching {
                appContext.startActivity(intent)
            }.getOrElse { e ->
                return@withContext failed(
                    definition,
                    "SETTINGS_UNAVAILABLE",
                    "Could not open '$section' settings: ${e.localizedMessage}"
                )
            }
            succeeded(definition, "Opened Android settings section '$section' ($action).")
        }
}

/** Finds an installed launcher app by package or label and launches it. */
class LaunchAppTool(context: Context) : AngiTool {
    private val appContext = context.applicationContext

    override val definition: ToolDefinition = ToolDefinition(
        name = "launch_app",
        description = "Find an installed launcher app by package name or visible label and launch it (requires user confirmation).",
        parameters = mapOf("query" to ToolParameter("string", "Package name or app label to launch")),
        requiredParameters = listOf("query"),
        requiresUserConfirmation = true,
        category = ToolCategory.DEVICE
    )

    override suspend fun execute(arguments: Map<String, Any?>): ToolResult =
        execute(arguments, ToolExecutionContext("default"))

    override suspend fun execute(arguments: Map<String, Any?>, context: ToolExecutionContext): ToolResult {
        val query = arguments["query"]?.toString()?.trim()
            ?: return invalidArgs(definition, "Missing required argument 'query'")
        if (query.isEmpty()) return invalidArgs(definition, "Argument 'query' must not be blank")

        val pm = appContext.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val candidates = withContext(Dispatchers.IO) {
            runCatching { pm.queryIntentActivities(launcher, 0) }.getOrDefault(emptyList())
        }
        val best = candidates.mapNotNull { resolve ->
            val pkg = resolve.activityInfo.packageName ?: return@mapNotNull null
            val label = runCatching { resolve.loadLabel(pm).toString() }.getOrDefault(pkg)
            pkg to label
        }.distinctBy { it.first }.let { apps ->
            apps.firstOrNull { it.first.equals(query, ignoreCase = true) }
                ?: apps.firstOrNull { it.second.equals(query, ignoreCase = true) }
                ?: apps.firstOrNull { it.second.contains(query, ignoreCase = true) }
        } ?: return failed(definition, "APP_NOT_FOUND", "No launcher app matched '$query'")

        val launchIntent = pm.getLaunchIntentForPackage(best.first)
            ?: return failed(definition, "LAUNCH_UNAVAILABLE", "No launch intent found for package '${best.first}'")
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return withContext(Dispatchers.Main) {
            runCatching {
                appContext.startActivity(launchIntent)
            }.getOrElse { e ->
                return@withContext failed(
                    definition,
                    "LAUNCH_FAILED",
                    "Failed to launch '${best.first}': ${e.localizedMessage}"
                )
            }
            succeeded(definition, "Launched app '${best.second}' (${best.first}).")
        }
    }
}

/** Lists real launcher apps as a JSON string with package and label. */
class ListInstalledAppsTool(context: Context) : AngiTool {
    private val appContext = context.applicationContext

    override val definition: ToolDefinition = ToolDefinition(
        name = "list_installed_apps",
        description = "List installed launcher apps with their package names and labels.",
        parameters = mapOf(
            "limit" to ToolParameter("integer", "Maximum number of apps to return (default 30, max 200)")
        ),
        requiredParameters = emptyList(),
        requiresUserConfirmation = false,
        category = ToolCategory.DEVICE
    )

    override suspend fun execute(arguments: Map<String, Any?>): ToolResult =
        execute(arguments, ToolExecutionContext("default"))

    override suspend fun execute(arguments: Map<String, Any?>, context: ToolExecutionContext): ToolResult =
        withContext(Dispatchers.IO) {
            val limit = (arguments["limit"] as? Number)?.toInt()?.coerceIn(1, 200) ?: 30
            val pm = appContext.packageManager
            val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val apps = runCatching { pm.queryIntentActivities(launcher, 0) }.getOrDefault(emptyList())
                .mapNotNull { resolve ->
                    val pkg = resolve.activityInfo.packageName ?: return@mapNotNull null
                    val label = runCatching { resolve.loadLabel(pm).toString() }.getOrDefault(pkg)
                    pkg to label
                }
                .distinctBy { it.first }
                .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.second })
                .take(limit)

            val array = JSONArray()
            for ((pkg, label) in apps) {
                array.put(JSONObject().put("package", pkg).put("label", label))
            }
            val json = JSONObject().put("count", apps.size).put("apps", array)
            succeeded(definition, json.toString(2))
        }
}

/** Speaks text using real Android TextToSpeech, reporting init/speak/playback failures truthfully. */
class SpeakTextTool(context: Context) : AngiTool {
    private val appContext = context.applicationContext

    override val definition: ToolDefinition = ToolDefinition(
        name = "speak_text",
        description = "Speak text aloud on the device using Android TextToSpeech.",
        parameters = mapOf("text" to ToolParameter("string", "Text to synthesize and speak")),
        requiredParameters = listOf("text"),
        requiresUserConfirmation = false,
        category = ToolCategory.DEVICE
    )

    override suspend fun execute(arguments: Map<String, Any?>): ToolResult =
        execute(arguments, ToolExecutionContext("default"))

    override suspend fun execute(arguments: Map<String, Any?>, context: ToolExecutionContext): ToolResult =
        withContext(Dispatchers.Main) {
            val text = arguments["text"]?.toString()
                ?: return@withContext invalidArgs(definition, "Missing required argument 'text'")

            val initResult = CompletableDeferred<Int>()
            val tts = try {
                TextToSpeech(appContext) { status -> initResult.complete(status) }
            } catch (e: Exception) {
                return@withContext failed(definition, "TTS_INIT_FAILED", "TextToSpeech initialization failed: ${e.localizedMessage}")
            }
            val initStatus = try {
                initResult.await()
            } catch (e: Exception) {
                tts.shutdown()
                return@withContext failed(definition, "TTS_INIT_FAILED", "TextToSpeech initialization failed: ${e.localizedMessage}")
            }
            if (initStatus != TextToSpeech.SUCCESS) {
                tts.shutdown()
                return@withContext failed(definition, "TTS_INIT_FAILED", "TextToSpeech engine initialization failed with status $initStatus")
            }

            val utteranceId = "angi_tts_${NEXT_UTTERANCE_ID.getAndIncrement()}"
            val finished = CompletableDeferred<String?>()
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) {
                    if (id == utteranceId) finished.complete(null)
                }
                override fun onError(id: String?) {
                    if (id == utteranceId) finished.complete("TextToSpeech reported a synthesis/playback error")
                }
                override fun onStopped(id: String?) {
                    if (id == utteranceId) finished.complete("TextToSpeech playback was stopped")
                }
            })

            val speakStatus = runCatching {
                tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
            }.getOrElse { e ->
                tts.shutdown()
                return@withContext failed(definition, "TTS_SPEAK_FAILED", "TextToSpeech speak failed: ${e.localizedMessage}")
            }
            if (speakStatus != TextToSpeech.SUCCESS) {
                tts.shutdown()
                return@withContext failed(definition, "TTS_SPEAK_FAILED", "TextToSpeech speak returned status $speakStatus")
            }

            val error = try {
                withTimeout(60_000L) { finished.await() }
            } catch (e: Exception) {
                "TextToSpeech playback timed out or was interrupted: ${e.localizedMessage}"
            } finally {
                tts.shutdown()
            }
            if (error != null) {
                failed(definition, "TTS_PLAYBACK_FAILED", error)
            } else {
                succeeded(definition, "Spoke ${text.length} characters via TextToSpeech.")
            }
        }

    private companion object {
        val NEXT_UTTERANCE_ID = AtomicInteger(1)
    }
}

/** Shows a real Android Toast on the main thread. */
class ToastTool(context: Context) : AngiTool {
    private val appContext = context.applicationContext

    override val definition: ToolDefinition = ToolDefinition(
        name = "toast_message",
        description = "Show a short Android Toast message on screen.",
        parameters = mapOf("text" to ToolParameter("string", "Message to display")),
        requiredParameters = listOf("text"),
        requiresUserConfirmation = false,
        category = ToolCategory.DEVICE
    )

    override suspend fun execute(arguments: Map<String, Any?>): ToolResult =
        execute(arguments, ToolExecutionContext("default"))

    override suspend fun execute(arguments: Map<String, Any?>, context: ToolExecutionContext): ToolResult =
        withContext(Dispatchers.Main) {
            val text = arguments["text"]?.toString()
                ?: return@withContext invalidArgs(definition, "Missing required argument 'text'")
            runCatching {
                Toast.makeText(appContext, text, Toast.LENGTH_SHORT).show()
            }.getOrElse { e ->
                return@withContext failed(definition, "TOAST_ERROR", "Failed to show toast: ${e.localizedMessage}")
            }
            succeeded(definition, "Displayed toast: $text")
        }
}
