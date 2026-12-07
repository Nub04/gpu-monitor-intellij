package com.nubaid.gpumonitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path

class PrivateCopyTest {

    private val root: Path = Files.createDirectories(Path.of("build/tmp/private-copy-test")).toAbsolutePath()
    private val content = "pretend program".toByteArray()
    private val sha = PrivateCopy.sha256(content)

    private fun copy(bytes: ByteArray = content, want: String = sha): PrivateCopy =
        PrivateCopy.create(root, "t-", "gpumon.exe", ByteArrayInputStream(bytes), want, PrivateCopy.openOptions())

    @Test
    fun `each copy is a fresh folder that holds only the file`() {
        val a = copy()
        val b = copy()
        try {
            assertNotEquals(a.dir, b.dir)
            assertEquals(listOf("gpumon.exe"), Files.list(a.dir).use { s -> s.map { it.fileName.toString() }.toList() })
            assertTrue(a.file.startsWith(a.dir))
            assertTrue(a.file.isAbsolute)
        } finally {
            a.delete()
            b.delete()
        }
        assertFalse(Files.exists(a.dir))
    }

    @Test
    fun `a file that is already there is never written through`() {
        // A file or link placed at the path before the copy is written must
        // make the copy fail, not receive the program.
        val f = Files.createTempFile(root, "existing-", ".exe")
        try {
            val e = runCatching { PrivateCopy.writeNew(f, ByteArrayInputStream(content)) }.exceptionOrNull()
            assertTrue("$e", e is FileAlreadyExistsException)
            assertEquals(0L, Files.size(f))
        } finally {
            Files.deleteIfExists(f)
        }
    }

    @Test
    fun `the check passes for the file as copied and holds it open`() {
        val c = copy()
        try {
            val r = c.check()
            assertNull(r.problem)
            assertNotNull(r.lock)
            r.lock!!.close()
        } finally {
            c.delete()
        }
    }

    @Test
    fun `the check refuses a file whose SHA-256 differs from the expected one`() {
        val c = copy(want = "0".repeat(64))
        try {
            val r = c.check()
            assertNull(r.lock)
            assertTrue(r.problem!!, r.problem.contains("SHA-256"))
        } finally {
            c.delete()
        }
    }

    @Test
    fun `the check refuses a file changed after it was copied`() {
        val c = copy()
        try {
            Files.write(c.file, "something else".toByteArray())
            assertNull(c.check().lock)
        } finally {
            c.delete()
        }
    }

    @Test
    fun `the check refuses a folder that holds anything besides the file`() {
        // Windows loads some of a program's libraries from its own folder first.
        val c = copy()
        try {
            Files.write(c.dir.resolve("version.dll"), byteArrayOf(1))
            val r = c.check()
            assertNull(r.lock)
            assertTrue(r.problem!!, r.problem.contains("version.dll"))
        } finally {
            c.delete()
        }
    }

    @Test
    fun `folders left by an earlier session are removed`() {
        val old = copy()
        val other = Files.createDirectories(root.resolve("keep-me"))
        PrivateCopy.deleteStale(root, "t-")
        assertFalse(Files.exists(old.dir))
        assertTrue(Files.exists(other))
        Files.delete(other)
    }

    @Test
    fun `on Windows the checked file cannot be changed, renamed or deleted while it is held open`() {
        assumeTrue("Windows only", System.getProperty("os.name").startsWith("Windows"))
        val c = copy()
        try {
            val lock = c.check().lock!!
            try {
                assertTrue("written", runCatching { Files.write(c.file, byteArrayOf(0)) }.isFailure)
                assertTrue("deleted", runCatching { Files.delete(c.file) }.isFailure)
                assertTrue("renamed", runCatching { Files.move(c.file, c.dir.resolve("other.exe")) }.isFailure)
                assertEquals(sha, PrivateCopy.sha256(Files.readAllBytes(c.file)))
            } finally {
                lock.close()
            }
            Files.delete(c.file)
        } finally {
            c.delete()
        }
    }

    @Test
    fun `on Windows a copy still in use for a moment is removed once it is free`() {
        assumeTrue("Windows only", System.getProperty("os.name").startsWith("Windows"))
        val c = copy()
        val lock = c.check().lock!!
        val t = Thread {
            Thread.sleep(300)
            lock.close()
        }
        t.start()
        c.delete()
        t.join()
        assertFalse(Files.exists(c.dir))
    }
}
