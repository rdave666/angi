package com.example.angi.runtime.proot

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files

/** Pure JUnit4 tests (no Robolectric) for selectable Debian/Kali distro support. */
class KaliDistroSpecTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val sampleIndex = """
        archlinux;current;arm64;default;20261230_04:18;/images/archlinux/current/arm64/default/20261230_04:18/
        kali;current;arm64;default;20261220_08:00;/images/kali/current/arm64/default/20261220_08:00/
        kali;current;arm64;default;20261227_17:14;/images/kali/current/arm64/default/20261227_17:14/
        kali;current;arm64;default;20261225_12:00;/images/kali/current/arm64/default/20261225_12:00/
        kali;current;arm64;minimal;20261228_01:00;/images/kali/current/arm64/minimal/20261228_01:00/
        debian;bookworm;arm64;default;20261228_02:00;/images/debian/bookworm/arm64/default/20261228_02:00/
        voidlinux;current;arm64;default;20261229_17:10;/images/voidlinux/current/arm64/default/20261229_17:10/
        kali;current;amd64;default;20261228_03:00;/images/kali/current/amd64/default/20261228_03:00/
    """.trimIndent()

    @Test
    fun selectImageUrlPicksNewestDefaultVariant() {
        // Must pick Kali (not newer Arch/Void "current" images) and newest Kali default.
        assertEquals(
            "https://images.linuxcontainers.org/images/kali/current/arm64/default/20261227_17:14/rootfs.tar.xz",
            LinuxDistroCatalog.selectImageUrl(sampleIndex, "kali", "current", "arm64")
        )
        assertEquals(
            "https://images.linuxcontainers.org/images/debian/bookworm/arm64/default/20261228_02:00/rootfs.tar.xz",
            LinuxDistroCatalog.selectImageUrl(sampleIndex, "debian", "bookworm", "arm64")
        )
        assertEquals(
            "https://images.linuxcontainers.org/images/kali/current/amd64/default/20261228_03:00/rootfs.tar.xz",
            LinuxDistroCatalog.selectImageUrl(sampleIndex, "kali", "current", "amd64")
        )
    }

    @Test
    fun selectImageUrlFailsClearlyWhenMissingOrMalformed() {
        for ((product, release, arch, index) in listOf(
            listOf("kali", "current", "armhf", sampleIndex),
            listOf("debian", "bookworm", "arm64", ""),
            listOf("kali", "unknown", "arm64", sampleIndex),
            listOf("kali", "current", "arm64", "kali;current;arm64;minimal;20261228_01:00;/images/kali/minimal/"),
            listOf("debian", "current", "arm64", sampleIndex) // wrong product for release
        )) {
            try {
                LinuxDistroCatalog.selectImageUrl(index, product, release, arch)
                fail("Expected IOException for product=$product release=$release arch=$arch")
            } catch (e: IOException) {
                assertTrue(e.message!!.contains("No LXC image found"))
            }
        }
        try {
            LinuxDistroCatalog.selectImageUrl(
                "kali;current;arm64;default;20261227_17:14;", "kali", "current", "arm64"
            )
            fail("Expected IOException for malformed index line")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("Malformed LXC index line"))
        }
    }

    @Test
    fun catalogMapsIdsAndMarkerIds() {
        assertEquals(LinuxDistroCatalog.DEBIAN, LinuxDistroCatalog.forId(LinuxDistroId.DEBIAN_BOOKWORM))
        assertEquals(LinuxDistroCatalog.KALI, LinuxDistroCatalog.forId(LinuxDistroId.KALI_ROLLING))
        assertEquals("debian-bookworm", LinuxDistroCatalog.DEBIAN.markerId)
        assertEquals("kali-rolling", LinuxDistroCatalog.KALI.markerId)
        assertEquals(LinuxDistroCatalog.DEBIAN, LinuxDistroCatalog.fromMarker("debian-bookworm"))
        assertEquals(LinuxDistroCatalog.KALI, LinuxDistroCatalog.fromMarker("kali-rolling"))
        assertEquals(LinuxDistroCatalog.KALI, LinuxDistroCatalog.fromMarker(" KALI-ROLLING "))
        assertFalse(LinuxDistroCatalog.DEBIAN.requiresSecurityAuthorization)
        assertTrue(LinuxDistroCatalog.KALI.requiresSecurityAuthorization)
        try {
            LinuxDistroCatalog.fromMarker("unknown-distro")
            fail("Expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("Unknown Linux distro marker"))
        }
    }

    @Test
    fun configureCreatesLayoutAndReplacesResolvSymlinkWithoutFollow() {
        val rootfs = temp.newFolder("rootfs")
        val outsideTarget = File(temp.root, "external-dns")
        outsideTarget.writeText("ORIGINAL_TARGET_UNTOUCHED\n")

        val etc = File(rootfs, "etc").apply { mkdirs() }
        val resolvConf = File(etc, "resolv.conf")
        Files.createSymbolicLink(resolvConf.toPath(), outsideTarget.toPath())

        LinuxDistroConfigurator.configure(rootfs, LinuxDistroCatalog.KALI)

        assertFalse(Files.isSymbolicLink(resolvConf.toPath()))
        assertTrue(resolvConf.isFile)
        val dns = resolvConf.readText()
        assertTrue(dns.contains("nameserver 8.8.8.8"))
        assertTrue(dns.contains("nameserver 1.1.1.1"))
        assertTrue(dns.contains("nameserver 8.8.4.4"))
        assertEquals("ORIGINAL_TARGET_UNTOUCHED\n", outsideTarget.readText())

        assertEquals("127.0.0.1 localhost\n::1 localhost\n", File(etc, "hosts").readText())
        assertEquals("force-unsafe-io\n", File(etc, "dpkg/dpkg.cfg.d/force-unsafe-io").readText())
        listOf(
            "var/lib/apt/lists/partial",
            "var/cache/apt/archives/partial",
            "var/lib/dpkg/updates",
            "var/lib/dpkg/info",
            "var/lib/dpkg/alternatives",
            "var/log",
            "run/lock",
            "tmp",
            "workspace",
            "root"
        ).forEach { assertTrue("Missing $it", File(rootfs, it).isDirectory) }
    }

    @Test
    fun kaliSpecExposesRootlessFlagsAndJvmArchFallback() {
        assertEquals(listOf("--link2symlink", "-L"), KaliDistroSpec.prootArgs)
        assertEquals("noninteractive", KaliDistroSpec.env["DEBIAN_FRONTEND"])
        assertTrue(KaliDistroSpec.env["PATH"]!!.contains("/root/.local/bin"))
        assertFalse(KaliDistroSpec.basePackages.contains("nmap"))
        assertTrue(KaliDistroSpec.AUTHORIZED_TOOLKIT_PACKAGES.contains("nmap"))
        assertEquals("arm64", KaliDistroSpec.detectArch())
    }

    @Test
    fun authorizationPolicyDeniesMissingUnacknowledgedBlankAndExpired() {
        val now = System.currentTimeMillis()
        val valid = validAuth(now)
        assertTrue(KaliAuthorizationPolicy.isAuthorized(valid))
        assertEquals(valid, KaliAuthorizationPolicy.requireAuthorized(valid))

        val dayMs = 24L * 60L * 60L * 1000L
        val invalid = listOf(
            null,
            valid.copy(acknowledgedPolicy = false),
            valid.copy(grantedByUser = false),
            valid.copy(scope = "   "),
            valid.copy(grantedAt = now - 366L * dayMs),
            valid.copy(grantedAt = now + dayMs)
        )
        invalid.forEach { auth ->
            assertFalse(KaliAuthorizationPolicy.isAuthorized(auth))
            try {
                KaliAuthorizationPolicy.requireAuthorized(auth)
                fail("Expected IllegalStateException for $auth")
            } catch (e: IllegalStateException) {
                assertTrue(e.message!!.contains("authorization"))
            }
        }
    }

    @Test
    fun installerRefusesWithoutAuthorizationAndExecutesNothing() = runBlocking {
        val commands = mutableListOf<String>()
        val installer = KaliToolkitInstaller(
            commandExecutor = { command, _ -> commands.add(command); ProotResult(success = true) },
            authorizationProvider = { null }
        )
        val result = installer.installToolkit()
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is IllegalStateException)
        assertTrue(commands.isEmpty())
    }

    @Test
    fun installerRefusesExpiredAuthorization() = runBlocking {
        val commands = mutableListOf<String>()
        val expired = validAuth(System.currentTimeMillis() - 400L * 24L * 60L * 60L * 1000L)
        val installer = KaliToolkitInstaller(
            commandExecutor = { command, _ -> commands.add(command); ProotResult(success = true) },
            authorizationProvider = { expired }
        )
        assertTrue(installer.installToolkit().isFailure)
        assertTrue(commands.isEmpty())
    }

    @Test
    fun installerSucceedsOnlyWithRealAptSuccess() = runBlocking {
        val auth = validAuth(System.currentTimeMillis())
        val calls = mutableListOf<Pair<String, Long>>()
        val progress = mutableListOf<String>()
        val installer = KaliToolkitInstaller(
            commandExecutor = { command, timeout ->
                calls.add(command to timeout)
                ProotResult(success = true, stdout = "ok")
            },
            authorizationProvider = { auth },
            packageLock = Mutex()
        )
        val result = installer.installToolkit { progress.add(it) }
        assertTrue(result.isSuccess)
        assertEquals(KaliDistroSpec.AUTHORIZED_TOOLKIT_PACKAGES, result.getOrThrow())
        assertEquals(2, calls.size)
        assertEquals("apt-get update", calls[0].first)
        assertEquals(
            "apt-get install -y --no-install-recommends " +
                KaliDistroSpec.AUTHORIZED_TOOLKIT_PACKAGES.joinToString(" "),
            calls[1].first
        )
        assertTrue(calls.all { it.second > 0L })
        assertTrue(progress.isNotEmpty())
    }

    @Test
    fun installerReportsTruthfulAptFailureDetail() = runBlocking {
        val auth = validAuth(System.currentTimeMillis())
        val aptError = "E: Unable to locate package hashcat"
        val installer = KaliToolkitInstaller(
            commandExecutor = { command, _ ->
                if (command == "apt-get update") {
                    ProotResult(success = true)
                } else {
                    ProotResult(success = false, stderr = aptError, exitCode = 100)
                }
            },
            authorizationProvider = { auth }
        )
        val result = installer.installToolkit()
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains(aptError))
    }

    @Test
    fun installerReportsAptUpdateFailure() = runBlocking {
        val auth = validAuth(System.currentTimeMillis())
        val commands = mutableListOf<String>()
        val installer = KaliToolkitInstaller(
            commandExecutor = { command, _ ->
                commands.add(command)
                ProotResult(success = false, stderr = "Temporary failure resolving deb.debian.org", exitCode = 100)
            },
            authorizationProvider = { auth }
        )
        val result = installer.installToolkit()
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("Temporary failure resolving"))
        assertEquals(listOf("apt-get update"), commands)
    }

    private fun validAuth(grantedAt: Long) = KaliAuthorization(
        grantedAt = grantedAt,
        scope = "Authorised lab security assessment",
        acknowledgedPolicy = true,
        grantedByUser = true
    )
}
