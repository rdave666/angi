package com.example.angi.data.db

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

/** Persistent, deduplicated memory record keyed by a normalized dedupe key. */
@Entity(
    tableName = "memories",
    indices = [
        androidx.room.Index(value = ["key"], name = "index_memories_key"),
        androidx.room.Index(value = ["updatedAt"], name = "index_memories_updatedAt")
    ]
)
data class MemoryEntity(
    @PrimaryKey val id: String,
    val key: String,
    val content: String,
    val kind: String,
    val importance: Int,
    val sourceConversationId: String?,
    val createdAt: Long,
    val updatedAt: Long,
    val useCount: Int,
    val lastUsedAt: Long
)

@Dao
interface MemoryDao {
    @Query("SELECT * FROM memories ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<MemoryEntity>>

    @Query("SELECT * FROM memories ORDER BY updatedAt DESC")
    suspend fun getAll(): List<MemoryEntity>

    @Query("SELECT * FROM memories WHERE key = :key LIMIT 1")
    suspend fun getByKey(key: String): MemoryEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: MemoryEntity)

    @Update
    suspend fun update(entity: MemoryEntity)

    @Delete
    suspend fun delete(entity: MemoryEntity)

    @Query("DELETE FROM memories WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM memories WHERE sourceConversationId = :conversationId")
    suspend fun deleteByConversation(conversationId: String)

    @Query("DELETE FROM memories")
    suspend fun deleteAll()

    @Query("SELECT COUNT(*) FROM memories")
    suspend fun count(): Int
}
