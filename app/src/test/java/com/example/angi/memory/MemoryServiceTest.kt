package com.example.angi.memory

import com.example.angi.data.db.MemoryDao
import com.example.angi.data.db.MemoryEntity
import com.example.angi.domain.memory.MemoryCandidate
import com.example.angi.domain.memory.MemoryEntry
import com.example.angi.domain.memory.MemoryKind
import com.example.angi.domain.memory.MemoryService
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeMemoryDao : MemoryDao {
    private val items = LinkedHashMap<String, MemoryEntity>()

    override fun observeAll(): Flow<List<MemoryEntity>> = MutableStateFlow(items.values.toList())

    override suspend fun getAll(): List<MemoryEntity> = items.values.toList()

    override suspend fun getByKey(key: String): MemoryEntity? = items.values.firstOrNull { it.key == key }

    override suspend fun insert(entity: MemoryEntity) {
        items[entity.id] = entity
    }

    override suspend fun update(entity: MemoryEntity) {
        if (items.containsKey(entity.id)) items[entity.id] = entity
    }

    override suspend fun delete(entity: MemoryEntity) {
        items.remove(entity.id)
    }

    override suspend fun deleteById(id: String) {
        items.remove(id)
    }

    override suspend fun deleteByConversation(conversationId: String) {
        items.values.filter { it.sourceConversationId == conversationId }.forEach { items.remove(it.id) }
    }

    override suspend fun deleteAll() {
        items.clear()
    }

    override suspend fun count(): Int = items.size
}

private fun entry(
    id: String,
    key: String,
    content: String,
    kind: MemoryKind = MemoryKind.FACT,
    importance: Int = 5,
    conversationId: String? = null,
    createdAt: Long = System.currentTimeMillis(),
    updatedAt: Long = createdAt,
    useCount: Int = 0,
    lastUsedAt: Long = 0L
) = MemoryEntry(
    id = id, key = key, content = content, kind = kind, importance = importance,
    sourceConversationId = conversationId, createdAt = createdAt, updatedAt = updatedAt,
    useCount = useCount, lastUsedAt = lastUsedAt
)

class MemoryServiceTest {
    @Test
    fun userFactExtractionSavesRememberThatAndMyProperty() = runBlocking {
        val dao = FakeMemoryDao()
        val service = MemoryService(dao)

        val saved = service.extractFromUserText(
            "Remember that my server runs on port 8080. My project is ANGI.",
            "conv-1"
        )

        assertEquals(2, saved.size)
        assertEquals(MemoryKind.FACT, saved[0].kind)
        assertTrue(saved[0].content.contains("server runs on port 8080"))
        assertEquals("conv-1", saved[0].sourceConversationId)
        assertEquals("my project", saved[1].key)
        assertEquals("My project is ANGI", saved[1].content)
        assertEquals(2, service.getAllMemories().size)
    }

    @Test
    fun preferenceObjectiveAndNameExtraction() = runBlocking {
        val dao = FakeMemoryDao()
        val service = MemoryService(dao)

        val saved = service.extractFromUserText(
            "Call me Dana. I prefer dark mode. Always use concise answers. Goal: ship offline memory.",
            "conv-2"
        )

        assertEquals(4, saved.size)
        assertEquals("User's name is Dana", saved[0].content)
        assertEquals("user name", saved[0].key)
        assertEquals(MemoryKind.PREFERENCE, saved[1].kind)
        assertEquals("I prefer dark mode", saved[1].content)
        assertEquals(MemoryKind.PREFERENCE, saved[2].kind)
        assertTrue(saved[2].content.startsWith("Always "))
        assertEquals(MemoryKind.OBJECTIVE, saved[3].kind)
        assertTrue(saved[3].content.contains("ship offline memory"))

        val workingOn = service.extractFromUserText("I'm working on the context manager.")
        assertEquals(1, workingOn.size)
        assertEquals(MemoryKind.OBJECTIVE, workingOn[0].kind)
    }

    @Test
    fun ignoresQuestionsAndTransientCommands() = runBlocking {
        val dao = FakeMemoryDao()
        val service = MemoryService(dao)

        assertTrue(service.extractFromUserText("What is my name? How do I build an APK?").isEmpty())
        assertTrue(service.extractFromUserText("Run ls -la /workspace. Delete the temp file. Check the build status.").isEmpty())
        assertTrue(service.extractFromUserText("Can you remember to install curl?").isEmpty())
        assertTrue(service.extractFromUserText("   ").isEmpty())
        assertEquals(0, dao.count())
    }

    @Test
    fun dedupeAndUpsertUpdateContentImportanceAndPreserveUsage() = runBlocking {
        val dao = FakeMemoryDao()
        val service = MemoryService(dao)

        val first = service.remember(MemoryCandidate("My timezone is UTC", MemoryKind.FACT, 3, "timezone"))
        dao.update(first.copy(useCount = 5, lastUsedAt = 100L, createdAt = 100L, updatedAt = 100L).toEntity())

        val second = service.remember(
            MemoryCandidate("My timezone is Europe/Berlin", MemoryKind.FACT, 8, "TIMEZONE!"),
            "conv-4"
        )

        assertEquals(first.id, second.id)
        assertEquals("timezone", second.key)
        assertEquals(1, dao.count())
        assertEquals("My timezone is Europe/Berlin", second.content)
        assertEquals(8, second.importance)
        assertEquals(5, second.useCount)
        assertEquals(100L, second.createdAt)
        assertEquals("conv-4", second.sourceConversationId)
        assertEquals("FACT: My timezone is Europe/Berlin", second.displayLabel())
    }

    @Test
    fun llmJsonParserToleratesMalformedEntriesAndEscapes() = runBlocking {
        val dao = FakeMemoryDao()
        val service = MemoryService(dao)
        val raw = """
            [
              {"content": "Use port \"8080\" for local API", "kind": "PREFERENCE", "importance": 9},
              {broken json here},
              {"content": "", "kind": "FACT"},
              {"content": "Model loaded from /sdcard/model.gguf", "kind": "unknown", "importance": "7", "extra": {"nested": 1}},
              null,
              {"kind": "LESSON", "importance": 100}
            ]
        """.trimIndent()

        val saved = service.applyLlmExtraction(raw, "conv-3")

        assertEquals(2, saved.size)
        assertEquals("Use port \"8080\" for local API", saved[0].content)
        assertEquals(MemoryKind.PREFERENCE, saved[0].kind)
        assertEquals(9, saved[0].importance)
        assertEquals(MemoryKind.FACT, saved[1].kind)
        assertEquals(7, saved[1].importance)
        assertEquals(0, service.applyLlmExtraction("not json at all").size)
    }

    @Test
    fun recallRanksByOverlapImportanceRecencyAndBumpsUsage() = runBlocking {
        val dao = FakeMemoryDao()
        val service = MemoryService(dao)
        val now = System.currentTimeMillis()
        val day = 86_400_000L
        dao.insert(entry("a", "project angi", "My project is ANGI and runs offline", importance = 6, updatedAt = now - day).toEntity())
        dao.insert(entry("b", "project backup", "My project backup is on external storage", importance = 6, updatedAt = now - 20 * day).toEntity())
        dao.insert(entry("c", "project goal", "Objective: ship project offline memory", importance = 10, updatedAt = now - day).toEntity())
        dao.insert(entry("d", "unrelated", "I prefer dark mode", importance = 9, updatedAt = now).toEntity())

        val result = service.recall("project offline", limit = 3)

        assertEquals(listOf("c", "a", "b"), result.entries.map { it.id })
        assertEquals(listOf("project", "offline"), result.matchedTokens)
        assertTrue(result.entries.all { it.useCount == 1 && it.lastUsedAt > 0L })
        assertEquals(1, service.recall("the project", minImportance = 9).entries.size)
        assertEquals(listOf("project"), service.recall("the project").matchedTokens)
        assertTrue(service.recall("").entries.isEmpty())
    }

    @Test
    fun capPruningRemovesLowestImportanceTimesRecency() = runBlocking {
        val dao = FakeMemoryDao()
        val service = MemoryService(dao, maxMemories = 3)
        val now = System.currentTimeMillis()
        val day = 86_400_000L

        service.remember(MemoryCandidate("Low old fact", MemoryKind.FACT, 1, "low"))
        service.remember(MemoryCandidate("High old fact", MemoryKind.FACT, 9, "high"))
        service.remember(MemoryCandidate("Mid recent fact", MemoryKind.FACT, 5, "mid"))
        dao.getAll().forEach { dao.update(it.copy(updatedAt = now - 30 * day)) }
        service.remember(MemoryCandidate("Low recent fact", MemoryKind.FACT, 2, "low-recent"))

        println("capPruning remaining keys: " + service.getAllMemories().map { it.key })
        assertEquals(3, dao.count())
        assertNotNull(service.getAllMemories().firstOrNull { it.key == "high" })
        assertNotNull(service.getAllMemories().firstOrNull { it.key == "mid" })
        assertNotNull(service.getAllMemories().firstOrNull { it.key == "low-recent" })
        assertFalse(service.getAllMemories().any { it.key == "low" })
    }

    @Test
    fun deleteClearConversationScopingAndLessons() = runBlocking {
        val dao = FakeMemoryDao()
        val service = MemoryService(dao)
        service.remember(MemoryCandidate("First", MemoryKind.FACT, 5, "first"), "conv-a")
        val second = service.remember(MemoryCandidate("Second", MemoryKind.FACT, 5, "second"), "conv-b")
        service.addLesson("Verified: PRoot requires --link2symlink", "conv-b")

        assertEquals(3, dao.count())
        service.deleteForConversation("conv-a")
        assertEquals(2, dao.count())
        service.deleteMemory(second.id)
        assertEquals(1, dao.count())
        assertEquals(MemoryKind.LESSON, service.getAllMemories().single().kind)
        service.clearAll()
        assertEquals(0, dao.count())
    }

    @Test
    fun promptFormattingIsCompactAndBounded() = runBlocking {
        val dao = FakeMemoryDao()
        val service = MemoryService(dao)
        val entries = (1..20).map { i ->
            entry("id-$i", "key-$i", "Fact number $i", MemoryKind.PREFERENCE)
        }
        val block = service.formatForPrompt(entries)

        assertTrue(block.startsWith("Persistent memory (verified/stated by user):"))
        assertTrue(block.contains("Do not invent memories; only use the entries listed."))
        assertTrue(block.contains("- [PREFERENCE] Fact number 1"))
        assertFalse(block.contains("Fact number 20"))
        assertEquals("", service.formatForPrompt(emptyList()))
    }

    @Test
    fun assistantExtractionOnlyForExplicitlyVerifiedStatements() = runBlocking {
        val dao = FakeMemoryDao()
        val service = MemoryService(dao)
        val saved = service.extractFromAssistantText(
            """
            The build completed in 3s.
            Verified: tests pass on device.
            Result: 42 checks succeeded.
            Learned that PRoot needs --link2symlink on Android.
            I think this is interesting.
            """.trimIndent(),
            "conv-x"
        )

        assertEquals(3, saved.size)
        assertTrue(saved.all { it.kind == MemoryKind.LESSON })
        assertTrue(saved[0].content.contains("tests pass on device"))
        assertTrue(service.extractFromAssistantText("Everything looks fine.").isEmpty())
    }
}
