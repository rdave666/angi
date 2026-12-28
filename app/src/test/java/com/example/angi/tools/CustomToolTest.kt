package com.example.angi.tools

import com.example.angi.domain.tools.ToolExecutionContext
import com.example.angi.domain.tools.ToolParameter
import com.example.angi.domain.tools.ToolRegistry
import com.example.angi.domain.tools.ToolResult
import com.example.angi.tools.extensible.CustomToolKind
import com.example.angi.tools.extensible.CustomToolRepository
import com.example.angi.tools.extensible.CustomToolSpec
import com.example.angi.tools.extensible.CustomToolValidator
import com.example.angi.tools.extensible.DynamicToolProvider
import com.example.angi.tools.extensible.renderHttpUrl
import com.example.angi.tools.extensible.renderShellCommand
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Collections

class CustomToolTest {

    private fun httpSpec(
        name: String = "custom_http",
        urlTemplate: String = "https://api.example.com/items/{item}",
        allowedHosts: List<String> = listOf("api.example.com"),
        method: String = "GET",
        parameters: Map<String, ToolParameter> = mapOf("item" to ToolParameter("string", "Item id")),
        requiredParameters: List<String> = listOf("item")
    ) = CustomToolSpec(
        name = name,
        description = "Fetch an item from an allowlisted API",
        kind = CustomToolKind.HTTP_REQUEST,
        parameters = parameters,
        requiredParameters = requiredParameters,
        urlTemplate = urlTemplate,
        method = method,
        allowedHosts = allowedHosts
    )

    private fun shellSpec(
        name: String = "custom_shell",
        commandTemplate: String = "echo {message}"
    ) = CustomToolSpec(
        name = name,
        description = "Echo a message",
        kind = CustomToolKind.SHELL_TEMPLATE,
        parameters = mapOf("message" to ToolParameter("string", "Text to echo")),
        requiredParameters = listOf("message"),
        commandTemplate = commandTemplate,
        requiresUserConfirmation = true
    )

    @Test
    fun `validator enforces naming reserved names method timeout and hosts`() {
        assertNull(CustomToolValidator.validate(httpSpec()))
        assertTrue(CustomToolValidator.validate(httpSpec(name = "BadName"))!!.contains("name"))
        assertTrue(CustomToolValidator.validate(httpSpec(name = "ab"))!!.contains("name"))
        assertTrue(CustomToolValidator.validate(httpSpec(name = "linux_exec"))!!.contains("reserved"))
        assertTrue(CustomToolValidator.validate(httpSpec(name = "battery_status"))!!.contains("reserved"))
        assertTrue(CustomToolValidator.validate(httpSpec(method = "TRACE"))!!.contains("method"))
        assertTrue(CustomToolValidator.validate(httpSpec().copy(timeoutSeconds = 0))!!.contains("timeout"))
        assertTrue(CustomToolValidator.validate(httpSpec().copy(timeoutSeconds = 121))!!.contains("timeout"))
        assertTrue(CustomToolValidator.validate(httpSpec(allowedHosts = emptyList()))!!.contains("allowedHosts"))
        assertTrue(CustomToolValidator.validate(httpSpec(urlTemplate = "ftp://api.example.com/{item}"))!!.contains("http"))
        assertTrue(CustomToolValidator.validate(httpSpec(urlTemplate = "https://user:pass@api.example.com/{item}"))!!.contains("userinfo"))
        assertTrue(CustomToolValidator.validate(httpSpec(urlTemplate = "https://evil.example/{item}"))!!.contains("allowedHosts"))
        assertTrue(CustomToolValidator.validate(httpSpec(allowedHosts = listOf("*.example.com")))!!.contains("allowed host"))
        for (method in listOf("GET", "POST", "PUT", "DELETE", "PATCH")) {
            assertNull(CustomToolValidator.validate(httpSpec(method = method)))
        }
    }

    @Test
    fun `validator rejects undeclared placeholders and shell command chaining`() {
        assertTrue(CustomToolValidator.validate(httpSpec(urlTemplate = "https://api.example.com/{unknown}"))!!.contains("declared"))
        assertTrue(CustomToolValidator.validate(shellSpec(commandTemplate = "echo {unknown}"))!!.contains("declared"))
        assertTrue(CustomToolValidator.validate(shellSpec(commandTemplate = "echo {}"))!!.contains("malformed"))
        assertTrue(CustomToolValidator.validate(shellSpec(commandTemplate = "echo {message}")) == null)
        for (evil in listOf(
            "echo {message}; rm -rf /",
            "echo {message} && id",
            "echo {message} || true",
            "echo {message} | sh",
            "echo {message} > /tmp/x",
            "echo {message} < /etc/passwd",
            "echo {message} `id`",
            "echo {message} \$(id)",
            "echo {message}\nid"
        )) {
            assertTrue(
                "Expected rejection for '$evil'",
                CustomToolValidator.validate(shellSpec(commandTemplate = evil)) != null
            )
        }
        assertTrue(CustomToolValidator.validate(httpSpec().copy(requiredParameters = listOf("missing")))!!.contains("Required"))
    }

    @Test
    fun `rendering escapes url and shell placeholders strictly`() {
        val spec = httpSpec(urlTemplate = "https://api.example.com/search?q={query}&x={extra}",
            parameters = mapOf(
                "query" to ToolParameter("string", "Query"),
                "extra" to ToolParameter("string", "Extra")
            ), requiredParameters = listOf("query", "extra"))
        val url = renderHttpUrl(spec, mapOf("query" to "a b&c=1/../#?", "extra" to "x+y"))
        assertEquals("https://api.example.com/search?q=a%20b%26c%3D1%2F..%2F%23%3F&x=x%2By", url)
        assertNull(renderHttpUrl(spec, mapOf("query" to "ok"))) // missing extra
        assertNull(renderHttpUrl(spec.copy(urlTemplate = "https://evil.example/{query}"), mapOf("query" to "ok", "extra" to "e")))

        val shell = shellSpec(commandTemplate = "printf '%s' {message}")
        assertEquals("printf '%s' 'it'\\''s; rm -rf /'", renderShellCommand(shell, mapOf("message" to "it's; rm -rf /")))
        assertNull(renderShellCommand(shell, emptyMap()))
    }

    @Test
    fun `manifest round trip and atomic repository operations`() {
        val dir = File(System.getProperty("java.io.tmpdir"), "angi-custom-tools-${System.nanoTime()}")
        val repo = CustomToolRepository(File(dir, "nested/custom_tools.json"))
        assertTrue(repo.load().isEmpty())

        val spec = httpSpec().copy(parameters = mapOf("item" to ToolParameter("string", "Item \"id\"\nline")))
        assertTrue(repo.upsert(spec).isSuccess)
        assertEquals(listOf(spec), repo.load())
        val exported = repo.exportManifest()
        assertEquals(spec, CustomToolValidator.deserialize(exported).single())
        assertFalse(exported.contains("api_key"))

        val updated = spec.copy(description = "Updated description")
        assertTrue(repo.upsert(updated).isSuccess)
        assertEquals("Updated description", repo.load().single().description)

        val invalidImport = """[{"name":"share_text","description":"shadow","kind":"HTTP_REQUEST","urlTemplate":"https://api.example.com","allowedHosts":["api.example.com"]}]"""
        assertTrue(repo.importManifest(invalidImport).isFailure)
        assertEquals("Updated description", repo.load().single().description) // atomic: unchanged

        val duplicateImport = CustomToolValidator.serialize(listOf(httpSpec("tool_one"), httpSpec("tool_one")))
        assertTrue(repo.importManifest(duplicateImport).isFailure)
        assertEquals(1, repo.load().size)

        val imported = listOf(httpSpec("tool_one"), shellSpec("tool_two").copy(commandTemplate = "echo ok"))
        val result = repo.importManifest(CustomToolValidator.serialize(imported))
        assertTrue(result.isSuccess)
        assertEquals(2, result.getOrThrow().size)
        assertTrue(repo.delete("tool_one"))
        assertFalse(repo.delete("tool_one"))
        assertEquals(listOf("tool_two"), repo.load().map { it.name })
        dir.deleteRecursively()
        }
    }

    @Test
    fun `dynamic provider syncs updates removes stale tools and delegates shell`() {
        runBlocking {
        val dir = File(System.getProperty("java.io.tmpdir"), "angi-dynamic-${System.nanoTime()}")
        val repo = CustomToolRepository(File(dir, "tools.json"))
        val registry = ToolRegistry()
        val receivedCommands = mutableListOf<String>()
        val provider = DynamicToolProvider(
            repository = repo,
            shellBridge = { command, _ ->
                receivedCommands.add(command)
                ToolResult("bridge", "bridge", true, "ran: $command")
            }
        )

        repo.save(listOf(httpSpec("custom_http"), shellSpec("custom_shell")))
        assertEquals(listOf("custom_http", "custom_shell"), provider.syncInto(registry))
        val shellTool = registry.getTool("custom_shell")!!
        assertTrue(shellTool.definition.requiresUserConfirmation)
        val shellResult = shellTool.execute(mapOf("message" to "a'b"), ToolExecutionContext("c1"))
        assertTrue(shellResult.isSuccess)
        assertEquals("ran: echo 'a'\\''b'", shellResult.output)
        assertEquals(listOf("echo 'a'\\''b'"), receivedCommands)

        // Update spec in place and remove one tool
        repo.save(listOf(httpSpec("custom_http").copy(description = "New description")))
        assertEquals(listOf("custom_http"), provider.syncInto(registry))
        assertNull(registry.getTool("custom_shell"))
        assertEquals("New description", registry.getTool("custom_http")!!.definition.description)

        // No shell bridge -> truthful failure
        val noBridge = DynamicToolProvider(repo)
        repo.save(listOf(shellSpec("no_bridge_shell")))
        noBridge.syncInto(registry)
        val result = registry.getTool("no_bridge_shell")!!.execute(mapOf("message" to "hi"))
        assertFalse(result.isSuccess)
        assertEquals("SHELL_BRIDGE_UNAVAILABLE", result.error)
        assertTrue(result.output.contains("Shell bridge unavailable"))
        dir.deleteRecursively()
        }
    }

    @Test
    fun `http tool enforces SSRF allowlist userinfo redirect and body limit`() {
        runBlocking {
        LocalHttpServer { path ->
            when {
                path.startsWith("/big") -> "HTTP/1.1 200 OK\r\nContent-Length: 40000\r\nConnection: close\r\n\r\n" + "x".repeat(40000)
                path.startsWith("/redir") -> "HTTP/1.1 302 Found\r\nLocation: http://localhost:__PORT__/target\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                else -> "HTTP/1.1 200 OK\r\nContent-Length: 12\r\nConnection: close\r\n\r\nhello custom"
            }
        }.use { server ->
            val dir = File(System.getProperty("java.io.tmpdir"), "angi-ssrf-${System.nanoTime()}")
            val repo = CustomToolRepository(File(dir, "tools.json"))
            val registry = ToolRegistry()
            val provider = DynamicToolProvider(repo)
            val base = "http://127.0.0.1:${server.port}"
            val okSpec = httpSpec(
                name = "local_ok",
                urlTemplate = "$base/items/{item}",
                allowedHosts = listOf("127.0.0.1")
            )
            val redirSpec = httpSpec(
                name = "local_redir",
                urlTemplate = "$base/redir/{item}",
                allowedHosts = listOf("127.0.0.1")
            )
            val bigSpec = httpSpec(
                name = "local_big",
                urlTemplate = "$base/big/{item}",
                allowedHosts = listOf("127.0.0.1")
            )
            val deniedSpec = httpSpec(
                name = "local_denied",
                urlTemplate = "$base/items/{item}",
                allowedHosts = listOf("example.com")
            )
            val userinfoSpec = httpSpec(
                name = "local_userinfo",
                urlTemplate = "http://evil@127.0.0.1:${server.port}/items/{item}",
                allowedHosts = listOf("127.0.0.1", "evil")
            )
            assertTrue(CustomToolValidator.validate(deniedSpec)!!.contains("allowedHosts"))
            assertTrue(CustomToolValidator.validate(userinfoSpec)!!.contains("userinfo"))
            assertNull(CustomToolValidator.renderHttpUrl(deniedSpec, mapOf("item" to "42")))
            assertNull(CustomToolValidator.renderHttpUrl(userinfoSpec, mapOf("item" to "42")))
            repo.save(listOf(okSpec, redirSpec, bigSpec))
            provider.syncInto(registry)

            val ok = registry.getTool("local_ok")!!.execute(mapOf("item" to "42"))
            assertTrue(ok.isSuccess)
            assertEquals("hello custom", ok.output)
            assertTrue(server.requests.any { it.contains("/items/42") })

            assertNull(registry.getTool("local_denied"))
            assertNull(registry.getTool("local_userinfo"))

            val redir = registry.getTool("local_redir")!!.execute(mapOf("item" to "1"))
            assertFalse(redir.isSuccess)
            assertEquals("REDIRECT_BLOCKED", redir.error)

            val big = registry.getTool("local_big")!!.execute(mapOf("item" to "1"))
            assertTrue(big.isSuccess)
            assertTrue(big.output.contains("[truncated"))
            assertTrue(big.output.length <= 32 * 1024 + 64)
            assertNotNull(big.output)
            dir.deleteRecursively()
        }
        }
    }

    /** Minimal loopback HTTP server used to verify real OkHttp behavior without external network. */
    private class LocalHttpServer(
        private val handler: (String) -> String
    ) : AutoCloseable {
        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val port: Int = server.localPort
        val requests = Collections.synchronizedList(mutableListOf<String>())

        private val thread = Thread({
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                Thread {
                    socket.use { s ->
                        val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
                        val requestLine = reader.readLine() ?: return@Thread
                        requests.add(requestLine)
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val path = requestLine.split(" ").getOrNull(1).orEmpty()
                        val response = handler(path).replace("__PORT__", port.toString())
                        s.getOutputStream().write(response.toByteArray(Charsets.UTF_8))
                        s.getOutputStream().flush()
                    }
                }.apply { isDaemon = true; start() }
            }
        }, "angi-test-http").apply { isDaemon = true; start() }

        override fun close() {
            server.close()
            thread.interrupt()
        }
    }
}
