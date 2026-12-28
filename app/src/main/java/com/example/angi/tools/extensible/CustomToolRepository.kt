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
    fun load(): List<CustomToolSpec> {
        if (!storageFile.isFile) return emptyList()
        return runCatching {
            CustomToolValidator.deserialize(storageFile.readText(StandardCharsets.UTF_8))
                .filter { CustomToolValidator.validate(it) == null }
                .distinctBy { it.name }
        }.getOrDefault(emptyList())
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

    private fun writeAtomically(content: String) {
        val canonical = storageFile.absoluteFile
        val parent = canonical.parentFile
            ?: throw IllegalStateException("Custom tools storage file has no parent directory")
        if (!parent.exists() && !parent.mkdirs()) {
            throw IllegalStateException("Could not create custom tools directory: ${parent.absolutePath}")
        }
        val temp = File(parent, "${canonical.name}.tmp-${UUID.randomUUID()}")
        try {
            temp.writeText(content, StandardCharsets.UTF_8)
            try {
                Files.move(
                    temp.toPath(),
                    storageFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: AtomicMoveNotSupportedException) {
                if (!temp.renameTo(storageFile)) {
                    throw IllegalStateException("Failed to atomically replace ${storageFile.absolutePath}")
                }
            }
        } finally {
            if (temp.exists()) temp.delete()
        }
    }
}
