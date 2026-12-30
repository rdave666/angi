package com.example.angi.runtime.proot

import java.io.File
import java.net.URL

/**
 * Kali Linux rolling distribution for ANGI's single canonical PRoot sandbox
 * (filesDir/linux-sandbox/rootfs). Everything here is rootless PRoot: no Android
 * root privileges are requested, implied, or granted.
 *
 * Security tooling is deliberately excluded from [basePackages] and is only
 * installed through [KaliToolkitInstaller] after explicit user authorization.
 */
object KaliDistroSpec {
    const val ID = "kali-rolling"
    const val DISPLAY_NAME = "Kali Linux (Rolling)"
    const val ARCHIVE_NAME = "rootfs.tar.xz"

    private const val LXC_INDEX = "https://images.linuxcontainers.org/meta/1.0/index-user"

    val distro: LinuxDistroDefinition get() = LinuxDistroCatalog.KALI

    /**
     * Standard Debian/Kali packages; install ONLY after explicit user authorization
     * via [KaliToolkitInstaller]. These are ordinary distribution packages, not
     * custom exploits, and are intended for authorised technical and cybersecurity work.
     */
    val AUTHORIZED_TOOLKIT_PACKAGES = listOf(
        "nmap",
        "tcpdump",
        "dnsutils",
        "netcat-traditional",
        "hashcat",
        "john",
        "wordlists",
        "kali-tools-top10"
    )

    /** Mandatory PRoot flags on Android: bypass protected_hardlinks and socket limits. */
    val prootArgs = listOf("--link2symlink", "-L")

    val env = mapOf(
        "DEBIAN_FRONTEND" to "noninteractive",
        "PATH" to "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/root/.local/bin"
    )

    val basePackages: List<String> get() = LinuxDistroCatalog.KALI.basePackages

    /** Resolves the newest Kali current/arm64 rootfs URL from the LXC image index. */
    fun rootfsUrls(arch: String = detectArch()): List<String> {
        val index = URL(LXC_INDEX).openStream().bufferedReader().use { it.readText() }
        return listOf(
            LinuxDistroCatalog.selectImageUrl(
                index,
                LinuxDistroCatalog.KALI.lxcProduct,
                LinuxDistroCatalog.KALI.lxcRelease,
                arch
            )
        )
    }

    fun configure(rootfsDir: File) {
        LinuxDistroConfigurator.configure(rootfsDir, LinuxDistroCatalog.KALI)
    }

    /** Maps Android ABIs to LXC architecture names; defaults to "arm64" on non-Android JVMs. */
    fun detectArch(): String = runCatching {
        val abis = android.os.Build.SUPPORTED_ABIS
        when {
            abis.any { it.startsWith("arm64") } -> "arm64"
            abis.any { it.startsWith("armeabi") } -> "armhf"
            abis.any { it == "x86_64" } -> "amd64"
            abis.any { it.startsWith("x86") } -> "i386"
            else -> "arm64"
        }
    }.getOrElse { "arm64" }
}
