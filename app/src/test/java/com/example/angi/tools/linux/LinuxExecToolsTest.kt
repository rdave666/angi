package com.example.angi.tools.linux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class LinuxExecToolsTest {

    @Test
    fun plainCommandUnchangedWithoutWorkingDirOrEnv() {
        assertEquals(
            "echo hi",
            LinuxExecTool.buildPersistentCommand("echo hi", null, emptyMap())
        )
    }

    @Test
    fun envKeysAreNotQuotedAndValuesAreSingleQuoted() {
        // Regression: 'KEY'='val' cmd made bash look for a command named KEY=val.
        assertEquals(
            "export FOO='bar' && echo \$FOO",
            LinuxExecTool.buildPersistentCommand("echo \$FOO", null, mapOf("FOO" to "bar"))
        )
    }

    @Test
    fun envValuesEscapeEmbeddedSingleQuotes() {
        assertEquals(
            "export GREETING='it'\\''s' && echo ok",
            LinuxExecTool.buildPersistentCommand("echo ok", null, mapOf("GREETING" to "it's"))
        )
    }

    @Test
    fun workingDirAndEnvChainAfterCd() {
        assertEquals(
            "cd '/my dir' && export EMPTY='' OTHER='x y' && run.sh",
            LinuxExecTool.buildPersistentCommand(
                "run.sh", "/my dir", mapOf("EMPTY" to "", "OTHER" to "x y")
            )
        )
    }

    @Test
    fun invalidEnvIdentifiersAreSkippedNotExported() {
        // export with a non-identifier fails and would short-circuit the && chain.
        val built = LinuxExecTool.buildPersistentCommand(
            "echo hi", null, mapOf("BAD-KEY" to "x", "1BAD" to "y", "GOOD" to "z")
        )
        assertEquals("export GOOD='z' && echo hi", built)
        assertFalse(built.contains("BAD-KEY"))
    }
}
