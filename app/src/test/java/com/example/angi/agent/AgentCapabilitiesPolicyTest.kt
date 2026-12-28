package com.example.angi.agent

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.angi.data.settings.SettingsRepository
import com.example.angi.runtime.proot.LinuxDistroCatalog
import com.example.angi.runtime.proot.LinuxDistroId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AgentCapabilitiesPolicyTest {

    @Test
    fun `settings capability policy gates system and custom tools truthfully`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = SettingsRepository(context)

        assertTrue(repo.isToolEnabled("battery_status"))
        assertTrue(repo.canExecuteWithoutPrompt("battery_status"))
        assertFalse(repo.canExecuteWithoutPrompt("clipboard_read"))
        assertFalse(repo.canExecuteWithoutPrompt("post_notification"))
        assertFalse(repo.canExecuteWithoutPrompt("launch_app"))
        assertTrue(repo.isToolEnabled("custom_shell_tool"))
        assertFalse(repo.canExecuteWithoutPrompt("custom_shell_tool"))
        assertFalse(repo.isToolEnabled("unknown_tool"))

        repo.setToolEnabled("battery_status", false)
        assertFalse(repo.isToolEnabled("battery_status"))

        val updated = repo.settings.value.copy(isCustomToolsEnabled = false)
        repo.updateSettings(updated)
        assertFalse(repo.isToolEnabled("custom_shell_tool"))
    }

    @Test
    fun `distro catalog and kali consent persist through settings`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repo = SettingsRepository(context)
        assertNull(repo.kaliAuthorization())
        assertEquals(LinuxDistroId.DEBIAN_BOOKWORM, repo.settings.value.linuxDistro)
        assertEquals("debian-bookworm", LinuxDistroCatalog.DEBIAN.markerId)
        assertEquals("kali-rolling", LinuxDistroCatalog.KALI.markerId)
        assertEquals(LinuxDistroId.KALI_ROLLING, LinuxDistroCatalog.fromMarker("kali-rolling").id)

        repo.updateSettings(
            repo.settings.value.copy(
                linuxDistro = LinuxDistroId.KALI_ROLLING,
                kaliAuthorizationScope = "My own lab VM 192.0.2.10",
                kaliAuthorizationGrantedAt = System.currentTimeMillis(),
                kaliAuthorizationAcknowledged = true
            )
        )
        val reloaded = SettingsRepository(context)
        assertEquals(LinuxDistroId.KALI_ROLLING, reloaded.settings.value.linuxDistro)
        val auth = reloaded.kaliAuthorization()
        assertNotNull(auth)
        assertEquals("My own lab VM 192.0.2.10", auth!!.scope)
        assertTrue(auth.acknowledgedPolicy)
    }
}
