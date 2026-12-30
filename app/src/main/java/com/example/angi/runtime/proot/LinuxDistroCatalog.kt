package com.example.angi.runtime.proot

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption

/** Selectable distributions for ANGI's single canonical PRoot Linux sandbox. */
enum class LinuxDistroId { DEBIAN_BOOKWORM, KALI_ROLLING }

/**
 * Immutable description of a distro that can populate filesDir/linux-sandbox/rootfs.
 * All distros are rootless PRoot guest userlands; none grant root privileges on Android.
 */
data class LinuxDistroDefinition(
    val id: LinuxDistroId,
    val markerId: String,
    val displayName: String,
    val version: String,
    val lxcProduct: String,
    val lxcRelease: String,
    val archiveName: String,
    val basePackages: List<String>,
    val requiresSecurityAuthorization: Boolean = false
)

/**
 * Pure JVM-testable catalog and configuration helpers for selectable Linux distros.
 * No Android framework imports: this object can be exercised directly in unit tests.
 */
object LinuxDistroCatalog {
    private const val LXC_BASE = "https://images.linuxcontainers.org"
    internal const val RESOLV_CONF =
        "nameserver 8.8.8.8\nnameserver 1.1.1.1\nnameserver 8.8.4.4\n"

    val DEBIAN = LinuxDistroDefinition(
        id = LinuxDistroId.DEBIAN_BOOKWORM,
        markerId = "debian-bookworm",
        displayName = "Debian 12 (Bookworm)",
        version = "12 (Bookworm)",
        lxcProduct = "debian",
        lxcRelease = "bookworm",
        archiveName = "rootfs.tar.xz",
        basePackages = listOf(
            "bash",
            "coreutils",
            "procps",
            "findutils",
            "grep",
            "sed",
            "tar",
            "curl",
            "wget",
            "ca-certificates",
            "git",
            "python3",
            "python3-pip",
            "nodejs",
            "npm",
            "util-linux"
        ),
        requiresSecurityAuthorization = false
    )

    val KALI = LinuxDistroDefinition(
        id = LinuxDistroId.KALI_ROLLING,
        markerId = "kali-rolling",
        displayName = "Kali Linux (Rolling)",
        version = "Rolling",
        lxcProduct = "kali",
        lxcRelease = "current",
        archiveName = "rootfs.tar.xz",
        basePackages = listOf(
            "bash",
            "coreutils",
            "procps",
            "findutils",
            "grep",
            "sed",
            "tar",
            "curl",
            "wget",
            "ca-certificates",
            "git",
            "python3",
            "python3-pip",
            "util-linux"
        ),
        requiresSecurityAuthorization = true
    )

    private val ALL = listOf(DEBIAN, KALI)

    fun forId(id: LinuxDistroId): LinuxDistroDefinition =
        ALL.firstOrNull { it.id == id }
            ?: throw IllegalArgumentException("Unsupported Linux distro: $id")

    /** Resolves the distro recorded in LinuxPaths' install marker (case-insensitive). */
    fun fromMarker(markerId: String): LinuxDistroDefinition =
        ALL.firstOrNull { it.markerId.equals(markerId.trim(), ignoreCase = true) }
            ?: throw IllegalArgumentException("Unknown Linux distro marker: $markerId")

    /**
     * Picks the newest "default" image for [product], [release] and [arch] from an LXC
     * `meta/1.0/index-user` document. Lines have the form:
     * `distro;release;arch;variant;date;/images/.../`
     * Date selection is lexicographic (timestamps such as `20261227_17:14` sort correctly).
     */
    fun selectImageUrl(indexText: String, product: String, release: String, arch: String): String {
        val candidates = indexText.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { line -> line to line.split(';') }
            .filter { (_, parts) ->
                parts.size >= 6 &&
                    parts[0] == product &&
                    parts[1] == release &&
                    parts[2] == arch &&
                    parts[3] == "default"
            }

        val (line, parts) = candidates.maxWithOrNull(
            compareBy<Pair<String, List<String>>> { it.second[4] }.thenBy { it.second[5] }
        ) ?: throw IOException(
            "No LXC image found for product='$product', release='$release', arch='$arch', variant='default'"
        )

        val path = parts[5].trim().takeIf { it.isNotEmpty() }
            ?: throw IOException("Malformed LXC index line: $line")
        return LXC_BASE + path.removeSuffix("/") + "/rootfs.tar.xz"
    }
}

/** Applies distro-independent guest configuration to a staged rootfs directory. */
object LinuxDistroConfigurator {
    fun configure(rootfsDir: File, distro: LinuxDistroDefinition) {
        require(distro.markerId.isNotBlank()) { "Distro marker must not be blank" }
        // Standard directories required by apt/dpkg and the canonical sandbox layout.
        listOf(
            "var/lib/apt/lists/partial",
            "var/cache/apt/archives/partial",
            "var/lib/dpkg/updates",
            "var/lib/dpkg/info",
            "var/lib/dpkg/alternatives",
            "var/log",
            "dev",
            "proc",
            "sys",
            "run/lock",
            "tmp",
            "workspace",
            "root"
        ).forEach { File(rootfsDir, it).mkdirs() }

        writeResolvConf(rootfsDir)
        val etc = File(rootfsDir, "etc").apply { mkdirs() }
        File(etc, "hosts").writeText("127.0.0.1 localhost\n::1 localhost\n")

        // Avoid fsync thrashing on mobile flash storage during dpkg operations.
        val dpkgCfgDir = File(rootfsDir, "etc/dpkg/dpkg.cfg.d").apply { mkdirs() }
        File(dpkgCfgDir, "force-unsafe-io").writeText("force-unsafe-io\n")
    }

    /**
     * Replaces etc/resolv.conf using NOFOLLOW semantics so a symlink inherited from the
     * image is removed (never followed/written through) before writing a regular DNS file.
     */
    private fun writeResolvConf(rootfsDir: File) {
        val etc = File(rootfsDir, "etc").apply { mkdirs() }
        val resolvConf = File(etc, "resolv.conf")
        val path = resolvConf.toPath()
        val cleared = runCatching {
            if (Files.isSymbolicLink(path) || Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                Files.delete(path)
            }
            true
        }.getOrElse { resolvConf.delete() }
        check(cleared) { "Cannot replace existing etc/resolv.conf with NOFOLLOW semantics" }
        Files.write(path, LinuxDistroCatalog.RESOLV_CONF.toByteArray(Charsets.UTF_8))
    }
}
