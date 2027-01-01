package com.example.angi.tools.extensible

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * Persists custom tool specifications as a JSON manifest inside ANGI's private
 * app storage. Writes are atomic (temp file + rename). API keys and other
 * credentials are never stored here — only validated [CustomToolSpec] fields.
 */
class CustomToolRepository(private val storageFile: File) {

    @Synchronized
    fun load(): List<CustomToolSpec> = loadReport().first

    /**
     * Like [load] but also returns a truthful error when the manifest is
     * corrupt or contains invalid entries, instead of silently dropping them.
     */
    @Synchronized
    fun loadReport(): Pair<List<CustomToolSpec>, String?> {
        if (!storageFile.isFile) return emptyList<CustomToolSpec>() to null
        return runCatching {
            val parsed = CustomToolValidator.deserialize(storageFile.readText(StandardCharsets.UTF_8))
            val invalid = parsed.firstOrNull { CustomToolValidator.validate(it) != null }
            if (invalid != null) {
                return@runCatching parsed.filter { CustomToolValidator.validate(it) == null }
                    .distinctBy { it.name } to "Custom tool manifest contains an invalid entry: ${CustomToolValidator.validate(invalid)}"
            }
            parsed.distinctBy { it.name } to null
        }.getOrElse { e ->
            emptyList<CustomToolSpec>() to "Custom tool manifest could not be read: ${e.message}"
        }
    }

    @Synchronized
    fun save(specs: List<CustomToolSpec>) {
        val error = CustomToolValidator.validateManifest(specs)
        require(error == null) { "Cannot save invalid custom tools: $error" }
        writeAtomically(CustomToolValidator.serialize(specs))
    }

    @Synchronized
    fun upsert(spec: CustomToolSpec): Result<Unit> {
        val error = CustomToolValidator.validate(spec)
        if (error != null) return Result.failure(IllegalArgumentException(error))
        val updated = load().filterNot { it.name == spec.name } + spec
        save(updated)
        return Result.success(Unit)
    }

    /** Removes a custom tool by name. Returns true if a tool was removed. */
    @Synchronized
    fun delete(name: String): Boolean {
        val current = load()
        val remaining = current.filterNot { it.name == name }
        if (remaining.size == current.size) return false
        save(remaining)
        return true
    }

    /** Validates every entry; on any failure the existing manifest is untouched. */
    @Synchronized
    fun importManifest(json: String): Result<List<CustomToolSpec>> {
        val specs = runCatching { CustomToolValidator.deserialize(json) }
            .getOrElse { return Result.failure(it) }
        val error = CustomToolValidator.validateManifest(specs)
        if (error != null) return Result.failure(IllegalArgumentException(error))
        writeAtomically(CustomToolValidator.serialize(specs))
        return Result.success(specs)
    }

    @Synchronized
    fun exportManifest(): String = CustomToolValidator.serialize(load())

    private fun writeAtomically(content: String) = writeFileAtomically(storageFile, content)
}

/** Atomic temp-file + rename write shared by the custom-tool and skill repositories. */
internal fun writeFileAtomically(targetFile: File, content: String) {
    val canonical = targetFile.absoluteFile
    val parent = canonical.parentFile
        ?: throw IllegalStateException("Storage file has no parent directory")
    if (!parent.exists() && !parent.mkdirs()) {
        throw IllegalStateException("Could not create storage directory: ${parent.absolutePath}")
    }
    val temp = File(parent, "${canonical.name}.tmp-${UUID.randomUUID()}")
    try {
        temp.writeText(content, StandardCharsets.UTF_8)
        try {
            Files.move(
                temp.toPath(),
                canonical.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: AtomicMoveNotSupportedException) {
            if (!temp.renameTo(canonical)) {
                throw IllegalStateException("Failed to atomically replace ${canonical.absolutePath}")
            }
        }
    } finally {
        if (temp.exists()) temp.delete()
    }
}
