package com.example.angi.domain.memory

import com.example.angi.data.db.MemoryEntity

enum class MemoryKind { FACT, PREFERENCE, OBJECTIVE, LESSON, ENTITY }

data class MemoryEntry(
    val id: String,
    val key: String,
    val content: String,
    val kind: MemoryKind,
    val importance: Int,
    val sourceConversationId: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val useCount: Int = 0,
    val lastUsedAt: Long = 0L
) {
    fun toEntity(): MemoryEntity = MemoryEntity(
        id = id,
        key = key,
        content = content,
        kind = kind.name,
        importance = importance,
        sourceConversationId = sourceConversationId,
        createdAt = createdAt,
        updatedAt = updatedAt,
        useCount = useCount,
        lastUsedAt = lastUsedAt
    )

    fun displayLabel(): String {
        val type = kind.name.lowercase().replaceFirstChar { it.uppercase() }
        return "$type: $content"
    }

    companion object {
        fun fromEntity(entity: MemoryEntity): MemoryEntry = MemoryEntry(
            id = entity.id,
            key = entity.key,
            content = entity.content,
            kind = runCatching { MemoryKind.valueOf(entity.kind) }.getOrDefault(MemoryKind.FACT),
            importance = entity.importance,
            sourceConversationId = entity.sourceConversationId,
            createdAt = entity.createdAt,
            updatedAt = entity.updatedAt,
            useCount = entity.useCount,
            lastUsedAt = entity.lastUsedAt
        )
    }
}

data class MemoryCandidate(
    val content: String,
    val kind: MemoryKind,
    val importance: Int,
    val key: String? = null
)

data class MemoryRecallResult(
    val entries: List<MemoryEntry>,
    val matchedTokens: List<String>
)
