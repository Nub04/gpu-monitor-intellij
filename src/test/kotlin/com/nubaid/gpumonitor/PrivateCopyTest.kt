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
import java.nio.file.FileVisitResult
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.attribute.UserPrincipal

/**
 * Makes [dir] as the plugin makes its folders where the IDE runs as this
 * user: owned by the user and the user's alone. A test run elevated on
 * Windows owns what it creates through the Administrators group; the owner
 * is set to the user first then, as a session that is not elevated has it.
 */
internal fun madeByThisAccount(dir: Path): Path {
    val me = dir.fileSystem.userPrincipalLookupService.lookupPrincipalByName(System.getProperty("user.name"))
    if (Files.getOwner(dir, LinkOption.NOFOLLOW_LINKS) != me) Files.setOwner(dir, me)
    OwnerOnly.restrict(dir)
    return dir
}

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

    /** A folder as an earlier IDE session leaves it: made by that session for this account, holding a file. */
    private fun leftOver(under: Path, prefix: String): Path =
        madeByThisAccount(Files.createTempDirectory(under, prefix)).also { Files.writeString(it.resolve("f"), "x") }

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
    fun `on Linux and macOS the clean-up leaves a plugin folder open to others alone, with what is in it`() {
        assumeFalse(isWindows)
        val sub = Files.createTempDirectory(root, "open-")
        try {
            val group = leftOver(sub, "gpu-monitor-helper-")
            val world = leftOver(sub, "gpu-monitor-script-")
            val private = leftOver(sub, "gpu-monitor-helper-")
            Files.setPosixFilePermissions(group, PosixFilePermissions.fromString("rwxr-x---"))
            Files.setPosixFilePermissions(world, PosixFilePermissions.fromString("rwxrwxrwx"))
            PrivateCopy.deleteStale(sub, PrivateCopy.PLUGIN_PREFIXES)
            assertTrue("folder its group may open", Files.exists(group.resolve("f")))
            assertTrue("folder anyone may write to", Files.exists(world.resolve("f")))
            assertFalse("owner-only folder beside them", Files.exists(private, LinkOption.NOFOLLOW_LINKS))
        } finally {
            quietly({ removeTree(sub) })
        }
    }

    @Test
    fun `on Windows the clean-up leaves a plugin folder with another access entry alone, with what is in it`() {
        assumeTrue("Windows only", onWindows)
        val sub = Files.createTempDirectory(root, "open-")
        try {
            val open = leftOver(sub, "gpu-monitor-helper-")
            val private = leftOver(sub, "gpu-monitor-script-")
            val view = Files.getFileAttributeView(open, AclFileAttributeView::class.java)
            val everyone = open.fileSystem.userPrincipalLookupService.lookupPrincipalByGroupName("Everyone")
            view.acl = view.acl + AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(everyone)
                .setPermissions(AclEntryPermission.ADD_FILE, AclEntryPermission.ADD_SUBDIRECTORY).build()
            PrivateCopy.deleteStale(sub, PrivateCopy.PLUGIN_PREFIXES)
            assertTrue("folder with another access entry", Files.exists(open.resolve("f")))
            assertFalse("owner-only folder beside it", Files.exists(private, LinkOption.NOFOLLOW_LINKS))
        } finally {
            quietly({ removeTree(sub) })
        }
    }

    @Test
    fun `the clean-up leaves alone a plugin folder that is not this account's`() {
        val sub = Files.createTempDirectory(root, "not-mine-")
        val saved = PrivateCopy.currentUser
        try {
            val folder = leftOver(sub, "gpu-monitor-helper-")
            // As when the folder belongs to another account, or to the Administrators group.
            PrivateCopy.currentUser = { object : UserPrincipal { override fun getName() = "another account" } }
            PrivateCopy.deleteStale(sub, PrivateCopy.PLUGIN_PREFIXES)
            assertTrue("owned by someone else", Files.exists(folder.resolve("f")))
            // The user the IDE runs as cannot be looked up: nothing can be shown to be this account's.
            PrivateCopy.currentUser = { null }
            PrivateCopy.deleteStale(sub, PrivateCopy.PLUGIN_PREFIXES)
            assertTrue("owner unknown", Files.exists(folder.resolve("f")))
            PrivateCopy.currentUser = saved
            PrivateCopy.deleteStale(sub, PrivateCopy.PLUGIN_PREFIXES)
            assertFalse("this account's", Files.exists(folder, LinkOption.NOFOLLOW_LINKS))
        } finally {
            PrivateCopy.currentUser = saved
            quietly({ removeTree(sub) })
        }
    }

    private val onWindows = System.getProperty("os.name").startsWith("Windows")

    /** Runs a test's clean-up so that its own failure cannot hide the test's. */
    private fun quietly(vararg cleanUp: () -> Unit) {
        for (c in cleanUp) runCatching(c)
    }

    /** A volume where the real path of a file cannot be read, for the length of [body]. */
    private fun <T> realPathFails(on: Boolean, body: () -> T): T {
        if (!on) return body()
        val saved = PrivateCopy.realPath
        PrivateCopy.realPath = { throw java.io.IOException("real path not available on this volume") }
        try {
            return body()
        } finally {
            PrivateCopy.realPath = saved
        }
    }

    /** Removes [dir] without going through any link inside it, as a test cleanup. */
    private fun removeTree(dir: Path) {
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return
        Files.walkFileTree(dir, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(d: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isOther || attrs.isSymbolicLink) { Files.delete(d); return FileVisitResult.SKIP_SUBTREE }
                return FileVisitResult.CONTINUE
            }
            override fun visitFile(f: Path, attrs: BasicFileAttributes): FileVisitResult { Files.delete(f); return FileVisitResult.CONTINUE }
            override fun postVisitDirectory(d: Path, e: java.io.IOException?): FileVisitResult { Files.delete(d); return FileVisitResult.CONTINUE }
        })
    }

    /**
     * Links as the clean-up meets them: one named like a plugin folder at the
     * top of the temp folder, which is not a plugin folder and is left as it
     * is, and one inside a plugin folder, which is removed itself; each points
     * at a folder outside that holds a file. [make] makes one link.
     */
    private fun linksAreNotFollowed(realPathFails: Boolean = false, make: (link: Path, target: Path) -> Unit) {
        val sub = Files.createTempDirectory(root, "links-")
        val outsideTop = leftOver(root, "outside-")
        val outsideInner = leftOver(root, "outside-")
        try {
            val top = sub.resolve("gpu-monitor-script-link")
            make(top, outsideTop)
            val inner = leftOver(sub, "gpu-monitor-helper-")
            make(inner.resolve("out"), outsideInner)
            realPathFails(realPathFails) { CollectorScript.copy(sub, "script".toByteArray()).delete() }
            assertTrue("file behind the top-level link", Files.exists(outsideTop.resolve("f")))
            assertTrue("file behind the link inside a plugin folder", Files.exists(outsideInner.resolve("f")))
            assertTrue("top-level link left alone", Files.exists(top, LinkOption.NOFOLLOW_LINKS))
            assertFalse("plugin folder with a link inside left", Files.exists(inner, LinkOption.NOFOLLOW_LINKS))
        } finally {
            quietly({ removeTree(sub) }, { removeTree(outsideTop) }, { removeTree(outsideInner) })
        }
    }

    private fun symlink(link: Path, target: Path) {
        try {
            Files.createSymbolicLink(link, target)
        } catch (e: java.nio.file.FileSystemException) {
            assumeTrue("this system refused to make a symbolic link ($e)", false)
        } catch (e: UnsupportedOperationException) {
            assumeTrue("this file system has no symbolic links ($e)", false)
        }
    }

    @Test
    fun `the clean-up never follows a symbolic link out of the temp folder`() {
        linksAreNotFollowed(make = ::symlink)
    }

    @Test
    fun `the clean-up never follows a symbolic link also where real paths cannot be read`() {
        linksAreNotFollowed(realPathFails = true, make = ::symlink)
    }

    @Test
    fun `on Windows the clean-up never goes through a junction`() {
        assumeTrue("Windows only", onWindows)
        linksAreNotFollowed(make = ::junction)
    }

    @Test
    fun `on Windows the clean-up never goes through a junction also where real paths cannot be read`() {
        assumeTrue("Windows only", onWindows)
        linksAreNotFollowed(realPathFails = true, make = ::junction)
    }

    @Test
    fun `where real paths cannot be read, folders are still emptied and removed`() {
        // Some RAM disks and network redirectors make toRealPath fail on Windows.
        val sub = Files.createTempDirectory(root, "no-real-path-")
        try {
            val stale = leftOver(sub, "gpu-monitor-helper-")
            leftOver(stale, "inner-")
            val mine = copy()
            realPathFails(true) {
                PrivateCopy.deleteStale(sub, PrivateCopy.PLUGIN_PREFIXES)
                mine.delete(waitMs = 0)
            }
            assertFalse("left-over folder", Files.exists(stale, LinkOption.NOFOLLOW_LINKS))
            assertFalse("this session's copy after delete", Files.exists(mine.dir, LinkOption.NOFOLLOW_LINKS))
        } finally {
            quietly({ removeTree(sub) })
        }
    }

    @Test
    fun `a folder that cannot be removed is said once in the log`() {
        val sub = Files.createTempDirectory(root, "stuck-")
        assumeTrue("needs POSIX permissions", Files.getFileStore(sub).supportsFileAttributeView("posix"))
        val locked = mutableListOf<Path>()
        val said = mutableListOf<String>()
        val saved = PrivateCopy.log
        PrivateCopy.log = { said += it }
        PrivateCopy.leftBehindSaid.set(false)
        try {
            // A folder whose contents cannot be removed: its inner folder may not be written.
            repeat(2) {
                val inner = leftOver(leftOver(sub, "gpu-monitor-helper-"), "inner-")
                Files.setPosixFilePermissions(inner, PosixFilePermissions.fromString("r-x------"))
                locked.add(inner)
            }
            assumeFalse("running with rights that ignore permissions", Files.isWritable(locked[0]))
            PrivateCopy.deleteStale(sub, PrivateCopy.PLUGIN_PREFIXES)
            PrivateCopy.deleteStale(sub, PrivateCopy.PLUGIN_PREFIXES)
            assertTrue(Files.exists(locked[0]))
            // Two folders left, two clean-ups: one line.
            assertEquals(said.toString(), 1, said.size)
            assertTrue(said[0], said[0].contains("could not be removed") && said[0].contains("gpu-monitor-helper-"))
        } finally {
            PrivateCopy.log = saved
            for (p in locked) quietly({ Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rwx------")); Unit })
            quietly({ removeTree(sub) })
        }
    }

    private fun junction(link: Path, target: Path) {
        val cmd = (System.getenv("SystemRoot") ?: "C:\\Windows") + "\\System32\\cmd.exe"
        val p = ProcessBuilder(cmd, "/c", "mklink", "/J", link.toString(), target.toString()).redirectErrorStream(true).start()
        val out = p.inputStream.readBytes().decodeToString()
        assertEquals("mklink /J: $out", 0, p.waitFor())
        // What this JDK reports for a junction, printed to the test log.
        val a = Files.readAttributes(link, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        println(
            "[report] junction ${link.fileName}: isDirectory=${a.isDirectory} isSymbolicLink=${a.isSymbolicLink} " +
                "isOther=${a.isOther} isRegularFile=${a.isRegularFile}; Files.isDirectory (following)=${Files.isDirectory(link)}, " +
                "Files.isSymbolicLink=${Files.isSymbolicLink(link)}",
        )
    }

    @Test
    fun `a clean-up of the other kind while a copy is being made does not remove it`() {
        // As when the helper's start cleans up while the script's copy is made.
        val sub = Files.createTempDirectory(root, "race-")
        try {
            val c = PrivateCopy.create(sub, "gpu-monitor-script-", "gpu-collector.ps1", ByteArrayInputStream(content), sha, PrivateCopy.openOptions()) { dir ->
                PrivateCopy.deleteStale(sub, PrivateCopy.PLUGIN_PREFIXES)
                OwnerOnly.restrict(dir)
            }
            assertTrue(Files.exists(c.file))
            c.delete()
        } finally {
            quietly({ removeTree(sub) })
        }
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
