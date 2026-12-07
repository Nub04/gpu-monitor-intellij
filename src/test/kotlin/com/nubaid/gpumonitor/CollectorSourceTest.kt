package com.nubaid.gpumonitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/**
 * The helper source in collector/ is a copy from GPU Monitor for VS Code. A
 * change to a copy must come with new SHA-256 values in collector/SOURCE.md,
 * which also names the commit the copies came from.
 */
class CollectorSourceTest {

    private val dir = File("collector")

    private fun sha256(f: File): String =
        MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }

    /** The table rows of SOURCE.md: file name to SHA-256. */
    private fun recorded(): Map<String, String> =
        File(dir, "SOURCE.md").readLines()
            .mapNotNull { Regex("""^\|\s*([\w.]+)\s*\|\s*([0-9a-f]{64})\s*\|$""").find(it.trim()) }
            .associate { it.groupValues[1] to it.groupValues[2] }

    @Test
    fun `every copy has the SHA-256 recorded in SOURCE md`() {
        val rec = recorded()
        assertEquals(setOf("gpumon.cs", "gpumon.csproj"), rec.keys)
        for ((name, want) in rec) {
            assertEquals("$name changed without SOURCE.md being updated", want, sha256(File(dir, name)))
        }
    }

    @Test
    fun `SOURCE md names the commit the copies came from`() {
        val text = File(dir, "SOURCE.md").readText()
        assertTrue(Regex("""commit\s+`[0-9a-f]{40}`""").containsMatchIn(text))
    }

    @Test
    fun `the collector folder holds only the copies and SOURCE md`() {
        // Build output (bin/, obj/) belongs in a scratch folder, not here.
        assertEquals(setOf("SOURCE.md", "gpumon.cs", "gpumon.csproj"), dir.list()!!.toSet())
    }
}
