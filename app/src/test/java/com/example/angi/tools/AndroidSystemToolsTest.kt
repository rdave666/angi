package com.example.angi.tools

import android.content.Intent
import android.os.BatteryManager
import android.provider.Settings
import com.example.angi.tools.android.BatteryStatusTool
import com.example.angi.tools.android.ClipboardReadTool
import com.example.angi.tools.android.ClipboardWriteTool
import com.example.angi.tools.android.ListInstalledAppsTool
import com.example.angi.tools.android.OpenSettingsTool
import com.example.angi.tools.android.PostNotificationTool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AndroidSystemToolsTest {

    private val app = RuntimeEnvironment.getApplication()

    @Before
    fun setup() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `battery status reads real sticky broadcast values`() = runBlocking {
        val battery = Intent(Intent.ACTION_BATTERY_CHANGED).apply {
            putExtra(BatteryManager.EXTRA_LEVEL, 72)
            putExtra(BatteryManager.EXTRA_SCALE, 100)
            putExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_CHARGING)
            putExtra(BatteryManager.EXTRA_PLUGGED, BatteryManager.BATTERY_PLUGGED_AC)
            putExtra(BatteryManager.EXTRA_TEMPERATURE, 315)
            putExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_GOOD)
            putExtra(BatteryManager.EXTRA_BATTERY_LOW, false)
        }
        @Suppress("DEPRECATION")
        app.sendStickyBroadcast(battery)

        val tool = BatteryStatusTool(app)
        assertEquals("battery_status", tool.definition.name)
        assertFalse(tool.definition.requiresUserConfirmation)

        val result = tool.execute(emptyMap())
        assertTrue("Expected success, got: ${result.output}", result.isSuccess)
        val json = JSONObject(result.output)
        assertEquals(72, json.getInt("level"))
        assertEquals(100, json.getInt("scale"))
        assertEquals(72.0, json.getDouble("percent"), 0.01)
        assertTrue(json.getBoolean("charging"))
        assertEquals(BatteryManager.BATTERY_PLUGGED_AC, json.getInt("plugged"))
        assertTrue(json.getJSONArray("pluggedTypes").toString().contains("AC"))
        assertEquals(31.5, json.getDouble("temperatureCelsius"), 0.01)
        assertEquals("GOOD", json.getString("health"))
        assertFalse(json.getBoolean("lowPower"))
    }

    @Test
    fun `clipboard write and read round trip with privacy confirmation`() = runBlocking {
        val writer = ClipboardWriteTool(app)
        val reader = ClipboardReadTool(app)
        assertFalse(writer.definition.requiresUserConfirmation)
        assertTrue(reader.definition.requiresUserConfirmation)

        val invalid = writer.execute(emptyMap())
        assertFalse(invalid.isSuccess)
        assertEquals("INVALID_ARGUMENTS", invalid.error)

        val written = writer.execute(mapOf("text" to "angi-secret-note"))
        assertTrue(written.isSuccess)
        val read = reader.execute(emptyMap())
        assertTrue(read.isSuccess)
        assertEquals("angi-secret-note", read.output)
    }

    @Test
    fun `post notification truthfully fails without POST_NOTIFICATIONS permission`() = runBlocking {
        val tool = PostNotificationTool(app)
        assertEquals("post_notification", tool.definition.name)
        assertTrue(tool.definition.requiresUserConfirmation)
        val invalid = tool.execute(mapOf("title" to "Only title"))
        assertEquals("INVALID_ARGUMENTS", invalid.error)

        val result = tool.execute(mapOf("title" to "ANGI", "message" to "Test notification"))
        assertFalse(result.isSuccess)
        assertEquals("PERMISSION_DENIED", result.error)
    }

    @Test
    fun `open settings launches real action intents with new task flag`() = runBlocking {
        val tool = OpenSettingsTool(app)
        assertTrue(tool.definition.requiresUserConfirmation)
        val shadow = Shadows.shadowOf(app.applicationContext)

        val invalid = tool.execute(mapOf("section" to "unknown"))
        assertEquals("INVALID_ARGUMENTS", invalid.error)

        val actions = mapOf(
            "general" to Settings.ACTION_SETTINGS,
            "wifi" to Settings.ACTION_WIFI_SETTINGS,
            "security" to Settings.ACTION_SECURITY_SETTINGS,
            "developer" to Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS,
            "battery" to Settings.ACTION_POWER_USAGE_SUMMARY,
            "locale" to Settings.ACTION_LOCALE_SETTINGS
        )
        for ((section, expectedAction) in actions) {
            val result = tool.execute(mapOf("section" to section))
            assertTrue("Failed to open '$section': ${result.output}", result.isSuccess)
            val started = shadow.getNextStartedActivity()
            assertEquals(expectedAction, started.action)
            assertTrue(started.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        }
    }

    @Test
    fun `list installed apps returns real packages and honors limit`() = runBlocking {
        val tool = ListInstalledAppsTool(app)
        assertEquals("list_installed_apps", tool.definition.name)
        assertFalse(tool.definition.requiresUserConfirmation)

        val result = tool.execute(mapOf("limit" to 1))
        assertTrue(result.isSuccess)
        val json = JSONObject(result.output)
        assertTrue(json.getInt("count") in 0..1)
        val apps = json.getJSONArray("apps")
        assertEquals(json.getInt("count"), apps.length())
        for (i in 0 until apps.length()) {
            val entry = apps.getJSONObject(i)
            assertTrue(entry.getString("package").isNotBlank())
            assertTrue(entry.has("label"))
        }
    }
}
