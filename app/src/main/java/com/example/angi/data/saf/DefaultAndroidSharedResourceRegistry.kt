package com.example.angi.data.saf

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import com.example.angi.domain.saf.AndroidSharedResource
import com.example.angi.domain.saf.AndroidSharedResourceRegistry
import com.example.angi.domain.saf.SafCapability
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

class DefaultAndroidSharedResourceRegistry(
    private val context: Context,
    // Seam for tests: real defaults delegate to ContentResolver. A fake
    // provider can simulate READ-only grants / no persistable grant.
    private val takePersistableUriPermission: (Uri, Int) -> Unit = { uri, flags ->
        context.contentResolver.takePersistableUriPermission(uri, flags)
    },
    private val releasePersistableUriPermission: (Uri, Int) -> Unit = { uri, flags ->
        context.contentResolver.releasePersistableUriPermission(uri, flags)
    },
    private val persistedFlagsFor: (Uri) -> Int = { uri ->
        context.contentResolver.persistedUriPermissions.firstOrNull { it.uri == uri }?.let { perm ->
            var flags = 0
            if (perm.isReadPermission) flags = flags or Intent.FLAG_GRANT_READ_URI_PERMISSION
            if (perm.isWritePermission) flags = flags or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            flags
        } ?: 0
    }
) : AndroidSharedResourceRegistry {

    private val prefs: SharedPreferences = context.getSharedPreferences("angi_saf_resources", Context.MODE_PRIVATE)
    private val mutex = Mutex()
    // Flags actually persisted at registration, keyed by resourceId. Persisted
    // alongside the resources JSON so revoke releases exactly what was taken,
    // even after process death. Legacy entries without the field fall back to
    // flags derived from their stored capability.
    private val grantedFlagsByResourceId = mutableMapOf<String, Int>()
    private val _resourcesFlow = MutableStateFlow<List<AndroidSharedResource>>(loadFromPrefs())

    override fun getResources(): Flow<List<AndroidSharedResource>> = _resourcesFlow.asStateFlow()

    override suspend fun getAll(): List<AndroidSharedResource> = _resourcesFlow.value

    override suspend fun getResource(resourceId: String): AndroidSharedResource? {
        return _resourcesFlow.value.find { it.resourceId == resourceId }
    }

    override suspend fun register(resource: AndroidSharedResource) {
        mutex.withLock {
            val uri = Uri.parse(resource.treeUriString)
            val current = _resourcesFlow.value

            // Dedupe by tree URI: granting the same folder twice (even under a
            // new generated id) keeps the existing entry -- but refreshes its
            // persisted grant first, so re-selecting a folder to restore a
            // revoked grant or upgrade read-only access actually takes the
            // new persistable permission and updates the stored capability.
            val byTreeUri = current.firstOrNull { it.treeUriString == resource.treeUriString }
            if (byTreeUri != null && byTreeUri.resourceId != resource.resourceId) {
                val flags = takePersistedFlags(uri)
                if (flags == 0) {
                    throw IllegalStateException(
                        "SAF grant for '${resource.displayName}' could not be persisted " +
                            "(no read or write permission was retained by the system); not registered."
                    )
                }
                val refreshed = byTreeUri.copy(capability = capabilityForFlags(flags))
                grantedFlagsByResourceId[refreshed.resourceId] = flags
                val next = _resourcesFlow.value.map {
                    if (it.resourceId == refreshed.resourceId) refreshed else it
                }
                saveToPrefs(next)
                _resourcesFlow.value = next
                return@withLock
            }

            // Re-registering the same id replaces its grant: release the old
            // URI with exactly the flags recorded for it, before taking new ones.
            val byId = current.firstOrNull { it.resourceId == resource.resourceId }
            if (byId != null) {
                releaseRecorded(byId)
                grantedFlagsByResourceId.remove(byId.resourceId)
            }

            val persistedFlags = takePersistedFlags(uri)
            if (persistedFlags == 0) {
                // Nothing actually persisted: abort instead of storing a
                // capability the system never granted. If this replaced an
                // old entry (already released above), drop that stale entry.
                if (byId != null) {
                    val pruned = _resourcesFlow.value.filter { it.resourceId != byId.resourceId }
                    saveToPrefs(pruned)
                    _resourcesFlow.value = pruned
                }
                throw IllegalStateException(
                    "SAF grant for '${resource.displayName}' could not be persisted " +
                        "(no read or write permission was retained by the system); not registered."
                )
            }

            val hasRead = persistedFlags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0
            val hasWrite = persistedFlags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0
            val derived = when {
                hasRead && hasWrite -> SafCapability.READ_WRITE
                hasWrite -> SafCapability.WRITE
                else -> SafCapability.READ
            }
            val stored = resource.copy(capability = derived)
            grantedFlagsByResourceId[stored.resourceId] = persistedFlags

            val next = _resourcesFlow.value.toMutableList()
            val index = next.indexOfFirst { it.resourceId == stored.resourceId }
            if (index >= 0) {
                next[index] = stored
            } else {
                next.add(stored)
            }
            saveToPrefs(next)
            _resourcesFlow.value = next
        }
    }

    override suspend fun unregister(resourceId: String) {
        mutex.withLock {
            val target = _resourcesFlow.value.find { it.resourceId == resourceId } ?: return@withLock
            releaseRecorded(target)
            grantedFlagsByResourceId.remove(target.resourceId)
            val next = _resourcesFlow.value.filter { it.resourceId != resourceId }
            saveToPrefs(next)
            _resourcesFlow.value = next
        }
    }

    /** Take a persistable grant (READ|WRITE, falling back to READ) and return
     *  the flags the system actually retained — 0 if none persisted. */
    private fun takePersistedFlags(uri: Uri): Int {
        val readWrite = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching { takePersistableUriPermission(uri, readWrite) }
        var persistedFlags = runCatching { persistedFlagsFor(uri) }.getOrDefault(0)
        if (persistedFlags == 0) {
            // Provider offered no read/write grant: fall back to READ.
            runCatching { takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            persistedFlags = runCatching { persistedFlagsFor(uri) }.getOrDefault(0)
        }
        return persistedFlags
    }

    private fun capabilityForFlags(flags: Int): SafCapability = when {
        flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0 &&
            flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0 -> SafCapability.READ_WRITE
        flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0 -> SafCapability.WRITE
        else -> SafCapability.READ
    }

    private fun releaseRecorded(target: AndroidSharedResource) {
        val flags = grantedFlagsByResourceId[target.resourceId] ?: flagsForCapability(target.capability)
        if (flags == 0) return
        runCatching {
            releasePersistableUriPermission(Uri.parse(target.treeUriString), flags)
        }
        // Ignore failures: already released or system error (entry removal proceeds).
    }

    private fun flagsForCapability(capability: SafCapability): Int = when (capability) {
        SafCapability.READ -> Intent.FLAG_GRANT_READ_URI_PERMISSION
        SafCapability.WRITE -> Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        SafCapability.READ_WRITE ->
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    }

    private fun loadFromPrefs(): List<AndroidSharedResource> {
        val jsonStr = prefs.getString("resources_json", null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(jsonStr)
            val list = mutableListOf<AndroidSharedResource>()
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                val capability = runCatching {
                    SafCapability.valueOf(obj.getString("capability"))
                }.getOrDefault(SafCapability.READ_WRITE)
                val resource = AndroidSharedResource(
                    resourceId = obj.getString("resourceId"),
                    displayName = obj.getString("displayName"),
                    treeUriString = obj.getString("treeUriString"),
                    capability = capability,
                    grantedTimestamp = obj.optLong("grantedTimestamp", System.currentTimeMillis())
                )
                list.add(resource)
                val recorded = obj.optInt("grantedFlags", 0)
                grantedFlagsByResourceId[resource.resourceId] =
                    if (recorded != 0) recorded else flagsForCapability(capability)
            }
            list
        }.getOrDefault(emptyList())
    }

    private fun saveToPrefs(list: List<AndroidSharedResource>) {
        val array = JSONArray()
        for (item in list) {
            val obj = JSONObject().apply {
                put("resourceId", item.resourceId)
                put("displayName", item.displayName)
                put("treeUriString", item.treeUriString)
                put("capability", item.capability.name)
                put("grantedTimestamp", item.grantedTimestamp)
                put(
                    "grantedFlags",
                    grantedFlagsByResourceId[item.resourceId] ?: flagsForCapability(item.capability)
                )
            }
            array.put(obj)
        }
        // Small JSON: commit synchronously so a following process death cannot
        // resurrect a revoked/replaced entry from a stale in-memory prefs copy.
        prefs.edit().putString("resources_json", array.toString()).commit()
    }
}
