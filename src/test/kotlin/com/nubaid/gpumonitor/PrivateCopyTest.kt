package com.nubaid.gpumonitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Assume.assumeFalse
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFilePermissions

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

    private val isWindows = System.getProperty("os.name").startsWith("Windows")

    @Test
    fun `on Linux and macOS the folder is the owner's alone`() {
        assumeFalse(isWindows)
        val c = copy()
        try {
            assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(c.dir))
        } finally {
            c.delete()
        }
    }

    @Test
    fun `on Linux and macOS a folder opened to others is refused at the next check`() {
        assumeFalse(isWindows)
        val c = copy()
        try {
            Files.setPosixFilePermissions(c.dir, PosixFilePermissions.fromString("rwxrwxr-x"))
            val r = c.check()
            assertNull(r.lock)
            assertTrue(r.problem!!, r.problem!!.contains("not the owner's alone"))
        } finally {
            c.delete()
        }
    }

    @Test
    fun `on Windows the folder's only access entry is its owner's`() {
        assumeTrue(isWindows)
        val c = copy()
        try {
            val acl = Files.getFileAttributeView(c.dir, AclFileAttributeView::class.java).acl
            assertEquals(acl.toString(), 1, acl.size)
            assertEquals(AclEntryType.ALLOW, acl[0].type())
            assertEquals(Files.getOwner(c.dir), acl[0].principal())
            assertNotNull(c.check().lock?.also { it.close() })
        } finally {
            c.delete()
        }
    }

    @Test
    fun `on Windows a folder opened to others is refused at the next check`() {
        assumeTrue(isWindows)
        val c = copy()
        try {
            val view = Files.getFileAttributeView(c.dir, AclFileAttributeView::class.java)
            val everyone = c.dir.fileSystem.userPrincipalLookupService.lookupPrincipalByGroupName("Everyone")
            val entry = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(everyone)
                .setPermissions(AclEntryPermission.ADD_FILE, AclEntryPermission.WRITE_DATA).build()
            view.acl = view.acl + entry
            val r = c.check()
            assertNull(r.lock)
            assertTrue(r.problem!!, r.problem!!.contains("not the owner's alone"))
        } finally {
            c.delete()
        }
    }

    @Test
    fun `a folder that cannot be made the owner's alone is refused and removed`() {
        val before = Files.list(root).use { it.count() }
        try {
            PrivateCopy.create(root, "t-", "gpumon.exe", ByteArrayInputStream(content), sha, PrivateCopy.openOptions()) {
                throw java.io.IOException("no access control on this file system")
            }
            fail("created")
        } catch (e: java.io.IOException) {
            assertTrue(e.message!!.contains("no access control"))
        }
        assertEquals(before, Files.list(root).use { it.count() })
    }

    /** A folder as an earlier IDE session leaves it: made by that session, holding a file. */
    private fun leftOver(under: Path, prefix: String): Path =
        Files.createTempDirectory(under, prefix).also { Files.writeString(it.resolve("f"), "x") }

    @Test
    fun `folders left by an earlier session are removed, this session's copy is kept`() {
        val old = leftOver(root, "t-")
        val mine = copy()
        val other = Files.createDirectories(root.resolve("keep-me"))
        try {
            PrivateCopy.deleteStale(root, "t-")
            assertFalse(Files.exists(old))
            assertTrue(Files.exists(mine.file))
            assertTrue(Files.exists(other))
        } finally {
            mine.delete()
            Files.delete(other)
        }
        // Once deleted, it is no longer this session's.
        val again = leftOver(root, "t-")
        PrivateCopy.deleteStale(root, "t-")
        assertFalse(Files.exists(again))
    }

    @Test
    fun `the script's copy removes both kinds of folder left by an earlier session, but not this session's`() {
        val sub = Files.createTempDirectory(root, "script-start-")
        val oldScript = leftOver(sub, "gpu-monitor-script-")
        val oldHelper = leftOver(sub, "gpu-monitor-helper-")
        val other = leftOver(sub, "gpu-monitor-other-")
        // This session's helper copy, made before PowerShell took over.
        val live = PrivateCopy.create(sub, "gpu-monitor-helper-", "gpumon.exe", ByteArrayInputStream(content), sha, PrivateCopy.openOptions())
        val script = CollectorScript.copy(sub, "script".toByteArray())
        try {
            assertFalse("script folder from an earlier session", Files.exists(oldScript))
            assertFalse("helper folder from an earlier session", Files.exists(oldHelper))
            assertTrue("not the plugin's", Files.exists(other))
            assertTrue("this session's helper copy", Files.exists(live.file))
            assertTrue(script.dir.fileName.toString().startsWith("gpu-monitor-script-"))
            assertNull(script.check().also { it.lock?.close() }.problem)
        } finally {
            script.delete()
            live.delete()
            Files.walk(sub).use { s -> s.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) } }
        }
    }

    @Test
    fun `the clean-up never follows a link out of the temp folder`() {
        assumeFalse("making a link needs a privilege on Windows", System.getProperty("os.name").startsWith("Windows"))
        val sub = Files.createTempDirectory(root, "links-")
        val outside = leftOver(root, "outside-")
        val link = Files.createSymbolicLink(sub.resolve("gpu-monitor-script-link"), outside)
        val inner = leftOver(sub, "gpu-monitor-helper-")
        Files.createSymbolicLink(inner.resolve("out"), outside)
        CollectorScript.copy(sub, "script".toByteArray()).delete()
        assertTrue("file behind a link", Files.exists(outside.resolve("f")))
        assertFalse(Files.exists(inner))
        Files.deleteIfExists(link)
        Files.walk(sub).use { s -> s.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) } }
        Files.walk(outside).use { s -> s.sorted(Comparator.reverseOrder()).forEach { Files.delete(it) } }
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
