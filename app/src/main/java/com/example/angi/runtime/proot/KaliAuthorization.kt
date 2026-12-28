package com.example.angi.runtime.proot

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Explicit, time-bounded user consent for installing Kali security tooling. */
data class KaliAuthorization(
    val grantedAt: Long,
    val scope: String,
    val acknowledgedPolicy: Boolean,
    val grantedByUser: Boolean
)

/** Policy gate that must pass before any security package is installed. */
object KaliAuthorizationPolicy {
    const val POLICY_TEXT =
        "Authorised use only: Kali Linux security tools in ANGI are provided solely for lawful, " +
            "authorised technical and cybersecurity work on systems you own or have explicit written " +
            "permission to test. Unauthorised scanning, exploitation, or credential testing is " +
            "prohibited and may be illegal. Installing the security toolkit requires your explicit " +
            "consent and this authorization expires after 365 days."

    private const val MAX_AGE_MS = 365L * 24L * 60L * 60L * 1000L

    fun isAuthorized(auth: KaliAuthorization?): Boolean {
        if (auth == null) return false
        val now = System.currentTimeMillis()
        return auth.acknowledgedPolicy &&
            auth.grantedByUser &&
            auth.scope.isNotBlank() &&
            auth.grantedAt <= now &&
            (now - auth.grantedAt) <= MAX_AGE_MS
    }

    fun requireAuthorized(auth: KaliAuthorization?): KaliAuthorization {
        if (!isAuthorized(auth)) {
            throw IllegalStateException(
                "Kali security toolkit installation blocked: explicit user authorization with " +
                    "acknowledged policy, nonblank scope, and age <= 365 days is required. $POLICY_TEXT"
            )
        }
        return auth!!
    }
}

/**
 * Installs [KaliDistroSpec.AUTHORIZED_TOOLKIT_PACKAGES] into the existing canonical PRoot
 * sandbox via an injected guest command executor. Never simulates success: the result is
 * failure whenever authorization is absent/expired or apt reports an error.
 */
class KaliToolkitInstaller(
    private val commandExecutor: (command: String, timeoutSeconds: Long) -> ProotResult,
    private val authorizationProvider: () -> KaliAuthorization?,
    private val packageLock: Mutex = Mutex()
) {
    suspend fun installToolkit(onProgress: (String) -> Unit = {}): Result<List<String>> =
        withContext(Dispatchers.IO) {
            runCatching {
                // Gate BEFORE acquiring the lock or executing any command.
                KaliAuthorizationPolicy.requireAuthorized(authorizationProvider())
                packageLock.withLock {
                    // Re-check in case consent was revoked while waiting for the lock.
                    KaliAuthorizationPolicy.requireAuthorized(authorizationProvider())
                    onProgress("Updating apt package index")
                    val update = commandExecutor("apt-get update", UPDATE_TIMEOUT_SECONDS)
                    check(update.success) { "apt-get update failed: ${update.failureDetail()}" }

                    val packages = KaliDistroSpec.AUTHORIZED_TOOLKIT_PACKAGES
                    onProgress("Installing authorised Kali toolkit (${packages.size} packages)")
                    val installCommand =
                        "apt-get install -y --no-install-recommends " + packages.joinToString(" ")
                    val install = commandExecutor(installCommand, INSTALL_TIMEOUT_SECONDS)
                    check(install.success) {
                        "Failed to install authorised Kali toolkit: ${install.failureDetail()}"
                    }
                    onProgress("Authorised Kali toolkit installed")
                    packages
                }
            }
        }

    private companion object {
        const val UPDATE_TIMEOUT_SECONDS = 300L
        const val INSTALL_TIMEOUT_SECONDS = 1800L
    }
}
