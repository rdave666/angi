package com.example.angi

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.angi.data.environment.DefaultLinuxEnvironmentManager
import com.example.angi.data.saf.DefaultAndroidSharedResourceRegistry
import com.example.angi.domain.environment.LinuxEnvironmentDefinition
import com.example.angi.domain.environment.PinnedLinuxEnvironments
import com.example.angi.domain.saf.AndroidSharedResource
import com.example.angi.domain.saf.AndroidSharedResourceRegistry
import com.example.angi.domain.saf.SafCapability
import com.example.angi.runtime.linux.LinuxPathResolver
import com.example.angi.runtime.linux.SecureArchiveExtractor
import com.example.angi.tools.android.AndroidListDirectoryTool
import com.example.angi.tools.android.AndroidReadFileTool
import com.example.angi.tools.android.AndroidWriteFileTool
import com.example.angi.tools.android.SAF_MAX_READ_BYTES
import com.example.angi.tools.android.readBoundedUtf8
import com.example.angi.tools.linux.LinuxListDirectoryTool
import com.example.angi.tools.linux.LinuxReadFileTool
import com.example.angi.tools.linux.LinuxWriteFileTool
import com.example.angi.ui.tools.buildSafListDiagnosticArguments
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.GZIPOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CheckpointBFileSystemTest {

    private lateinit var context: Context
    private lateinit var testEnvDir: File
    private lateinit var pathResolver: LinuxPathResolver

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("angi_saf_resources", Context.MODE_PRIVATE).edit().clear().commit()
        testEnvDir = File(context.filesDir, "test_checkpoint_b_env")
        if (testEnvDir.exists()) {
            testEnvDir.deleteRecursively()
        }
        testEnvDir.mkdirs()
        pathResolver = LinuxPathResolver(testEnvDir)
    }

    // B1: LinuxPathResolver path containment and isolation
    @Test
    fun `linux path resolver allows paths inside workspace`() {
        val resolved = pathResolver.resolve("/workspace/code/main.c", requireWritable = true)
        assertTrue(resolved is LinuxPathResolver.ResolvedTarget.Workspace)
        val file = (resolved as LinuxPathResolver.ResolvedTarget.Workspace).file
        assertTrue("Resolved file must be child of workspace", file.canonicalPath.startsWith(pathResolver.workspaceDir.canonicalPath))
    }

    @Test
    fun `linux path resolver rejects traversal attempts escaping workspace`() {
        try {
            pathResolver.resolve("/workspace/../../escaped.txt", requireWritable = true)
            fail("Expected SecurityException on path traversal above virtual root")
        } catch (e: SecurityException) {
            assertTrue(e.message?.contains("traverses above virtual root") == true)
        }
    }

    @Test
    fun `linux path resolver rejects Android physical host paths`() {
        val dangerousPaths = listOf(
            "/data/data/com.example/databases",
            "/sdcard/DCIM/photos",
            "/storage/emulated/0",
            "/system/bin/sh",
            "/proc/version"
        )
        for (dp in dangerousPaths) {
            try {
                pathResolver.resolve(dp, requireWritable = false)
                fail("Expected SecurityException on physical host path: $dp")
            } catch (e: SecurityException) {
                assertTrue(e.message?.contains("forbidden") == true)
            }
        }
    }

    @Test
    fun `linux path resolver enforces read only on rootfs`() {
        // Can resolve for read
        val resolved = pathResolver.resolve("/etc/os-release", requireWritable = false)
        assertTrue(resolved is LinuxPathResolver.ResolvedTarget.Rootfs)

        // Cannot resolve for write
        try {
            pathResolver.resolve("/etc/os-release", requireWritable = true)
            fail("Expected SecurityException when requesting writable on rootfs path")
        } catch (e: SecurityException) {
            assertTrue(e.message?.contains("read-only") == true)
        }
    }

    // B2: Secure Tar extractor blocks Zip Slip / Tar Slip traversal attacks
    @Test
    fun `secure tar extractor blocks zip slip path traversal`() {
        val maliciousTarGz = File(testEnvDir, "malicious.tar.gz")
        val destDir = File(testEnvDir, "extract_target")
        destDir.mkdirs()

        createTarGzWithEntry(maliciousTarGz, "../outside.txt", "MALICIOUS PAYLOAD")

        val extractor = SecureArchiveExtractor()
        try {
            extractor.extractTarGz(maliciousTarGz, destDir)
            fail("Expected SecurityException when extracting tar with '../' traversal")
        } catch (e: SecurityException) {
            assertTrue("SecurityException should catch traversal", e.message?.contains("traversal") == true || e.message?.contains("escape") == true)
        }

        val outsideFile = File(testEnvDir, "outside.txt")
        assertFalse("Outside file must never be written", outsideFile.exists())
    }

    // B3: Direct Filesystem R/W Self Test
    @Test
    fun `linux environment manager executes complete write read modify self test`() = runBlocking {
        val manager = DefaultLinuxEnvironmentManager(context)
        val result = manager.runSelfTest(PinnedLinuxEnvironments.ALPINE_3_21_AARCH64.id)

        assertTrue("Write test must succeed", result.writeSuccess)
        assertTrue("Read test must succeed", result.readSuccess)
        assertTrue("Modify test must succeed", result.modifySuccess)
        assertNotNull("Nonce1 must be generated", result.nonce1)
        assertNotNull("Nonce2 must be generated", result.nonce2)
        assertTrue("Details must indicate PASS", result.details.contains("PASS"))
    }

    // B4: Linux tool execution (linux_write_file, linux_read_file, linux_list_directory)
    @Test
    fun `linux tools read write and list in isolated workspace`() = runBlocking {
        val readTool = LinuxReadFileTool { pathResolver }
        val writeTool = LinuxWriteFileTool { pathResolver }
        val listTool = LinuxListDirectoryTool { pathResolver }

        // Write
        val writeRes = writeTool.execute(mapOf("path" to "/workspace/hello.txt", "content" to "Hello Alpine World!"))
        assertTrue("Write must succeed", writeRes.isSuccess)

        // Read
        val readRes = readTool.execute(mapOf("path" to "/workspace/hello.txt"))
        assertTrue("Read must succeed", readRes.isSuccess)
        assertEquals("Hello Alpine World!", readRes.output)

        // List
        val listRes = listTool.execute(mapOf("path" to "/workspace"))
        assertTrue("List must succeed", listRes.isSuccess)
        assertTrue(listRes.output.contains("hello.txt"))

        // Security check: Writing to rootfs fails
        val writeRootfs = writeTool.execute(mapOf("path" to "/bin/sh", "content" to "echo 1"))
        assertFalse("Writing to rootfs must fail", writeRootfs.isSuccess)
    }

    // B5: SAF Shared File Access Registry & Capability checking
    @Test
    fun `saf shared resource registry stores and enforces read only vs read write`() = runBlocking {
        val safRegistry = fakeRegistry(FakePersistableGrants(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        val testResource = AndroidSharedResource(
            resourceId = "test_docs",
            displayName = "My Documents",
            treeUriString = "content://com.android.externalstorage.documents/tree/primary%3ADocuments",
            capability = SafCapability.READ
        )

        safRegistry.register(testResource)
        val loaded = safRegistry.getResource("test_docs")
        assertNotNull(loaded)
        assertEquals(SafCapability.READ, loaded?.capability)

        // Tool enforcing READ-ONLY
        val writeTool = AndroidWriteFileTool(context, safRegistry)
        val writeRes = writeTool.execute(mapOf(
            "resourceId" to "test_docs",
            "relativePath" to "test.txt",
            "content" to "Data"
        ))

        assertFalse("Write must fail on READ-ONLY resource", writeRes.isSuccess)
        assertTrue("Error must specify read-only capability", writeRes.output.contains("READ-ONLY"))
    }

    @Test
    fun `android saf tools reject relative path traversal and physical paths`() = runBlocking {
        val safRegistry = DefaultAndroidSharedResourceRegistry(context)
        val readTool = AndroidReadFileTool(context, safRegistry)

        val res1 = readTool.execute(mapOf("resourceId" to "docs", "relativePath" to "../../secret.txt"))
        assertFalse("Must reject relative path traversal", res1.isSuccess)
        assertEquals("PATH_TRAVERSAL", res1.error)

        val res2 = readTool.execute(mapOf("resourceId" to "docs", "relativePath" to "/sdcard/photos.jpg"))
        assertFalse("Must reject physical host paths", res2.isSuccess)
        assertEquals("PATH_TRAVERSAL", res2.error)
    }

    // SAF grant persistence (fake persistable-grant provider)

    private class FakePersistableGrants(private val allowedMask: Int) {
        val persisted = mutableMapOf<Uri, Int>()
        val events = mutableListOf<String>()

        fun take(uri: Uri, flags: Int) {
            events.add("take:$uri:$flags")
            if (flags and allowedMask.inv() != 0) throw SecurityException("flags not offered")
            persisted[uri] = (persisted[uri] ?: 0) or flags
        }

        fun release(uri: Uri, flags: Int) {
            events.add("release:$uri:$flags")
            val remaining = (persisted[uri] ?: 0) and flags.inv()
            if (remaining == 0) persisted.remove(uri) else persisted[uri] = remaining
        }

        fun persistedFlags(uri: Uri): Int = persisted[uri] ?: 0
    }

    private fun fakeRegistry(fake: FakePersistableGrants) = DefaultAndroidSharedResourceRegistry(
        context,
        takePersistableUriPermission = fake::take,
        releasePersistableUriPermission = fake::release,
        persistedFlagsFor = fake::persistedFlags
    )

    private class InMemorySafRegistry(initial: List<AndroidSharedResource>) : AndroidSharedResourceRegistry {
        private val flow = MutableStateFlow(initial)
        override fun getResources(): Flow<List<AndroidSharedResource>> = flow.asStateFlow()
        override suspend fun getAll(): List<AndroidSharedResource> = flow.value
        override suspend fun getResource(resourceId: String): AndroidSharedResource? =
            flow.value.firstOrNull { it.resourceId == resourceId }
        override suspend fun register(resource: AndroidSharedResource) {
            flow.value = flow.value.filter { it.resourceId != resource.resourceId } + resource
        }
        override suspend fun unregister(resourceId: String) {
            flow.value = flow.value.filter { it.resourceId != resourceId }
        }
    }

    @Test
    fun `saf registration falls back to READ-only when READ-WRITE take is refused`() = runBlocking {
        val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
        val fake = FakePersistableGrants(read)
        val registry = fakeRegistry(fake)
        val uri = "content://fake/tree/read_only_docs"

        registry.register(
            AndroidSharedResource("read_docs", "Docs", uri, SafCapability.READ_WRITE)
        )

        val loaded = registry.getResource("read_docs")
        assertNotNull(loaded)
        assertEquals(SafCapability.READ, loaded?.capability)
        assertEquals(
            listOf(
                "take:${Uri.parse(uri)}:${read or Intent.FLAG_GRANT_WRITE_URI_PERMISSION}",
                "take:${Uri.parse(uri)}:$read"
            ),
            fake.events.toList()
        )
    }

    @Test
    fun `saf registration aborts when no permission is persisted`() = runBlocking {
        val fake = FakePersistableGrants(0)
        val registry = fakeRegistry(fake)
        try {
            registry.register(
                AndroidSharedResource(
                    "no_grant", "Docs",
                    "content://fake/tree/no_grant", SafCapability.READ_WRITE
                )
            )
            fail("Expected registration to abort when nothing was persisted")
        } catch (e: IllegalStateException) {
            assertTrue(e.message?.contains("could not be persisted") == true)
        }
        assertNull(registry.getResource("no_grant"))
        assertTrue(registry.getAll().isEmpty())
    }

    @Test
    fun `saf revoke releases exactly the recorded READ flags after reload`() = runBlocking {
        val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
        val fake = FakePersistableGrants(read)
        val uri = "content://fake/tree/revoke_docs"
        fakeRegistry(fake).register(
            AndroidSharedResource("revoke_docs", "Docs", uri, SafCapability.READ_WRITE)
        )

        // Fresh registry instance loads the persisted flags from prefs JSON.
        val reloaded = fakeRegistry(fake)
        assertEquals(SafCapability.READ, reloaded.getResource("revoke_docs")?.capability)
        reloaded.unregister("revoke_docs")

        assertTrue("release must use recorded READ only: ${fake.events}", fake.events.contains("release:${Uri.parse(uri)}:$read"))
        assertFalse(fake.events.any { it.startsWith("release:") && it.endsWith(":${read or Intent.FLAG_GRANT_WRITE_URI_PERMISSION}") })
        assertNull(reloaded.getResource("revoke_docs"))
        assertEquals(0, fake.persistedFlags(Uri.parse(uri)))
    }

    @Test
    fun `saf re-register same id releases old uri first and dedupes by tree uri`() = runBlocking {
        val both = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val fake = FakePersistableGrants(both)
        val registry = fakeRegistry(fake)
        val oldUri = "content://fake/tree/old_folder"
        val newUri = "content://fake/tree/new_folder"

        registry.register(AndroidSharedResource("folder", "Old", oldUri, SafCapability.READ_WRITE))
        registry.register(AndroidSharedResource("folder", "New", newUri, SafCapability.READ_WRITE))

        val releaseOld = fake.events.indexOf("release:${Uri.parse(oldUri)}:$both")
        val takeNew = fake.events.indexOf("take:${Uri.parse(newUri)}:$both")
        assertTrue("old URI must be released before the new take: ${fake.events}", releaseOld >= 0 && takeNew > releaseOld)
        assertEquals(newUri, registry.getResource("folder")?.treeUriString)
        assertEquals(1, registry.getAll().size)

        // Granting the same folder again under a different id dedupes the entry
        // (no copy entry) but refreshes the persisted grant, so re-selecting a
        // folder can restore a revoked grant or upgrade its capability.
        val takesBefore = fake.events.count { it.startsWith("take:") }
        registry.register(AndroidSharedResource("folder_copy", "Copy", newUri, SafCapability.READ_WRITE))
        assertEquals(1, registry.getAll().size)
        assertNull(registry.getResource("folder_copy"))
        assertEquals(takesBefore + 1, fake.events.count { it.startsWith("take:") })
        assertEquals(SafCapability.READ_WRITE, registry.getResource("folder")?.capability)
    }

    @Test
    fun `saf read and list deny WRITE-only resources symmetrically`() = runBlocking {
        val registry = InMemorySafRegistry(
            listOf(
                AndroidSharedResource(
                    "write_only", "WriteOnly",
                    "content://fake/tree/write_only", SafCapability.WRITE
                )
            )
        )
        val readRes = AndroidReadFileTool(context, registry).execute(
            mapOf("resourceId" to "write_only", "relativePath" to "notes.txt")
        )
        assertFalse(readRes.isSuccess)
        assertEquals("PERMISSION_DENIED", readRes.error)

        val listRes = AndroidListDirectoryTool(context, registry).execute(
            mapOf("resourceId" to "write_only", "relativePath" to "")
        )
        assertFalse(listRes.isSuccess)
        assertEquals("PERMISSION_DENIED", listRes.error)
    }

    @Test
    fun `saf bounded read stops at 256KB and does not split a UTF-8 sequence`() {
        val small = readBoundedUtf8(ByteArrayInputStream("hello".toByteArray(Charsets.UTF_8)))
        assertEquals("hello", small.text)
        assertFalse(small.truncated)

        val big = ByteArray(SAF_MAX_READ_BYTES + 1000) { 'a'.code.toByte() }
        val bounded = readBoundedUtf8(ByteArrayInputStream(big))
        assertTrue(bounded.truncated)
        assertEquals(SAF_MAX_READ_BYTES, bounded.text.length)

        // Two-byte 'e-acute' straddling the limit: first byte is the last one
        // inside the budget, so the incomplete sequence must be dropped.
        val straddle = ByteArrayOutputStream()
        straddle.write(ByteArray(SAF_MAX_READ_BYTES - 1) { 'a'.code.toByte() })
        straddle.write("é".toByteArray(Charsets.UTF_8))
        straddle.write(ByteArray(16) { 'b'.code.toByte() })
        val cut = readBoundedUtf8(ByteArrayInputStream(straddle.toByteArray()))
        assertTrue(cut.truncated)
        assertEquals(SAF_MAX_READ_BYTES - 1, cut.text.length)
        assertFalse(cut.text.contains('\uFFFD'))
    }

    @Test
    fun `saf list diagnostic targets the granted root with empty relative path`() {
        assertEquals(
            mapOf<String, Any?>("resourceId" to "docs", "relativePath" to ""),
            buildSafListDiagnosticArguments("docs")
        )
    }

    private fun createTarGzWithEntry(targetFile: File, entryName: String, content: String) {
        val baos = ByteArrayOutputStream()
        GZIPOutputStream(baos).use { gzos ->
            // Tar header 512 bytes
            val header = ByteArray(512)
            // Name at offset 0 (max 100 bytes)
            val nameBytes = entryName.toByteArray(Charsets.UTF_8)
            System.arraycopy(nameBytes, 0, header, 0, minOf(nameBytes.size, 100))
            // Size in octal at offset 124 (12 bytes)
            val sizeOctal = "%011o ".format(content.length).toByteArray(Charsets.UTF_8)
            System.arraycopy(sizeOctal, 0, header, 124, sizeOctal.size)
            // Typeflag '0' for regular file at offset 156
            header[156] = '0'.code.toByte()

            gzos.write(header)
            gzos.write(content.toByteArray(Charsets.UTF_8))
            val pad = (512 - (content.length % 512)) % 512
            if (pad > 0) {
                gzos.write(ByteArray(pad))
            }
            // 1024 zero bytes marking end of archive
            gzos.write(ByteArray(1024))
        }
        FileOutputStream(targetFile).use { it.write(baos.toByteArray()) }
    }
}
