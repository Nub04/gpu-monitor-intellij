package com.nubaid.gpumonitor

import com.sun.nio.file.ExtendedOpenOption
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryFlag
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.attribute.UserPrincipal
import java.io.IOException
import java.util.EnumSet
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * A program or script the plugin runs, copied into a folder of its own and
 * checked right before every use.
 *
 * - The folder is made fresh with a random name under the IDE's temp folder
 *   and holds only the file. Windows loads some of a program's libraries from
 *   the program's own folder first, so a file dropped next to it would run
 *   inside it; [check] refuses the folder then.
 * - The folder is the owner's alone ([OwnerOnly]): on Windows its only access
 *   entry is its owner's, nothing inherited from the temp folder; elsewhere
 *   it is 0700. Another user therefore cannot add a file between the check
 *   and the start. [check] verifies it again; a copy where it cannot be set
 *   is refused.
 * - The file is written with CREATE_NEW, so a file or link placed at its path
 *   first is never written through.
 * - [check] opens the file so that, on Windows, no one else may write, rename
 *   or delete it while it is open, and computes its SHA-256 through that same
 *   handle. The caller keeps the handle open until the process it was checked
 *   for has ended.
 *
 * What it is not: a defence against another program running as the same
 * user, which can change the plugin itself, including the expected hash.
 *
 * Platform-free apart from [openOptions], so it can be tested anywhere.
 */
internal class PrivateCopy private constructor(
    val dir: Path,
    val file: Path,
    private val sha256: String,
    private val options: Set<OpenOption>,
) {
    /** The result of [check]: the open file, or why it may not be used. */
    class Check(val lock: AutoCloseable?, val problem: String?)

    fun check(): Check {
        BlockingCheck.check("hash")
        val ch = try {
            Files.newByteChannel(file, options)
        } catch (e: Exception) {
            return Check(null, "${file.fileName} could not be opened ($e)")
        }
        try {
            OwnerOnly.problem(dir)?.let {
                ch.close()
                return Check(null, "its folder is not the owner's alone ($it)")
            }
            val others = Files.list(dir).use { s -> s.map { it.fileName.toString() }.filter { it != file.fileName.toString() }.toList() }
            if (others.isNotEmpty()) {
                ch.close()
                return Check(null, "its folder holds other files besides ${file.fileName}: ${others.take(5).joinToString(", ")}")
            }
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteBuffer.allocate(64 * 1024)
            while (ch.read(buf) >= 0) {
                buf.flip()
                md.update(buf)
                buf.clear()
            }
            if (hex(md.digest()) != sha256) {
                ch.close()
                return Check(null, "${file.fileName} does not match the SHA-256 compiled into the plugin")
            }
            return Check(ch, null)
        } catch (e: Exception) {
            ch.close()
            return Check(null, "${file.fileName} could not be read ($e)")
        }
    }

    /**
     * Remove the folder and the file. Windows can keep a program's file in
     * use for a moment after the program has exited (and an antivirus scan
     * can too), so this keeps trying for up to [waitMs]. A folder that still
     * cannot be removed is left for [deleteStale] in the next session.
     */
    fun delete(waitMs: Long = 1000) {
        BlockingCheck.check("delete")
        try {
            val end = System.nanoTime() + waitMs * 1_000_000
            while (true) {
                deleteTree(dir)
                if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return
                if (System.nanoTime() >= end) {
                    sayIfLeft(dir)
                    return
                }
                try {
                    Thread.sleep(50)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
            }
        } finally {
            inUse.remove(dir)
        }
    }

    companion object {
        private val isWindows = System.getProperty("os.name").startsWith("Windows")

        /**
         * The folders of the copies made in this session and not deleted yet.
         * [deleteStale] leaves them alone, whichever kind it is cleaning up.
         */
        private val inUse: MutableSet<Path> = ConcurrentHashMap.newKeySet()

        /** The name prefixes of the plugin's private folders: the helper's and the collector script's. */
        val PLUGIN_PREFIXES: List<String> get() = listOf(HelperCollector.PREFIX, CollectorScript.PREFIX)

        /**
         * How [check] opens the file. On Windows it shares the file for reading
         * only, so no other handle may write, rename or delete it meanwhile;
         * starting a program from it still works. Other systems have no such
         * share modes (the plugin starts no program there).
         */
        fun openOptions(): Set<OpenOption> =
            if (isWindows) setOf(StandardOpenOption.READ, ExtendedOpenOption.NOSHARE_WRITE, ExtendedOpenOption.NOSHARE_DELETE)
            else setOf(StandardOpenOption.READ)

        /**
         * Copy [content] into a new folder named [prefix] plus random characters
         * under [root]. [sha256] is the value every later [check] expects.
         */
        fun create(
            root: Path,
            prefix: String,
            name: String,
            content: InputStream,
            sha256: String,
            options: Set<OpenOption>,
            restrict: (Path) -> Unit = OwnerOnly::restrict,
        ): PrivateCopy {
            BlockingCheck.check("copy")
            Files.createDirectories(root)
            val dir = Files.createTempDirectory(root, prefix).toAbsolutePath()
            // At once: a clean-up of the other kind may run while this one is made.
            inUse.add(dir)
            try {
                restrict(dir)
                val file = dir.resolve(name)
                writeNew(file, content)
                // Only matters where a program needs the bit (tests on Linux and macOS).
                if (!isWindows) file.toFile().setExecutable(true, true)
                return PrivateCopy(dir, file.toAbsolutePath(), sha256, options)
            } catch (e: Throwable) {
                deleteTree(dir)
                inUse.remove(dir)
                throw e
            }
        }

        /** Write [file], which must not exist yet. */
        fun writeNew(file: Path, content: InputStream) {
            Files.newOutputStream(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { content.copyTo(it) }
        }

        /** Remove the folders named [prefix]* under [root] that an earlier IDE session left behind. */
        fun deleteStale(root: Path, prefix: String) = deleteStale(root, listOf(prefix))

        /**
         * Remove the folders directly under [root] whose names start with one
         * of [prefixes] and that an earlier IDE session left behind. Only a
         * folder that is provably one the plugin made for this account is
         * opened and removed ([thisAccountsOwn]). Anything else with such a
         * name is left as it is, unopened: a folder that is open to others or
         * that another account owns (the Administrators group too, as when an
         * IDE that ran elevated made it), and a link of any kind. A folder of
         * a copy made in this session and not deleted yet is kept. Inside a
         * folder that is removed, a link of any kind (a symbolic link, or on
         * Windows a junction or other reparse point) is removed itself and
         * never gone through ([deleteTree]).
         */
        fun deleteStale(root: Path, prefixes: Collection<String>) {
            BlockingCheck.check("delete")
            if (!Files.isDirectory(root)) return
            runCatching {
                // Unknown: nothing can be shown to be this account's, so nothing is removed.
                val me = currentUser(root) ?: return
                Files.newDirectoryStream(root) { p -> prefixes.any { p.fileName.toString().startsWith(it) } }.use { s ->
                    s.forEach {
                        if (it.toAbsolutePath() !in inUse && thisAccountsOwn(it, me)) {
                            deleteTree(it)
                            sayIfLeft(it)
                        }
                    }
                }
            }
        }

        /**
         * Whether [dir] is a folder as the plugin makes them for [me]: a plain
         * directory, not a link of any kind, owned by [me] and its owner's
         * alone ([OwnerOnly]), which the plugin sets before it writes into a
         * folder. Attributes and owner are read without following links,
         * before the folder is opened. No other account may add anything to
         * such a folder.
         */
        private fun thisAccountsOwn(dir: Path, me: UserPrincipal): Boolean {
            val a = runCatching { Files.readAttributes(dir, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS) }.getOrNull()
                ?: return false
            if (!a.isDirectory || a.isSymbolicLink || a.isOther) return false
            val owner = runCatching { Files.getOwner(dir, LinkOption.NOFOLLOW_LINKS) }.getOrNull() ?: return false
            return owner == me && OwnerOnly.problem(dir) == null
        }

        fun sha256(bytes: ByteArray): String {
            BlockingCheck.check("hash")
            return hex(MessageDigest.getInstance("SHA-256").digest(bytes))
        }

        private fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }

        /**
         * Remove [dir] and what is in it, never going through a link. The walk
         * reads attributes without following links, and descends only into a
         * folder that is a plain directory: not a symbolic link, not "other"
         * (on Windows a junction or other reparse point reads as a directory
         * and as other), and whose real path is its parent's real path plus
         * its own name, which a link of a kind the JDK does not report fails.
         * Anything else, or anything whose attributes cannot be read, is
         * removed itself, which for a link removes only the link.
         */
        private fun deleteTree(dir: Path) {
            runCatching {
                Files.walkFileTree(dir, object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(d: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (attrs.isSymbolicLink || attrs.isOther || !plainDirectory(d)) {
                            runCatching { Files.delete(d) }
                            return FileVisitResult.SKIP_SUBTREE
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFile(f: Path, attrs: BasicFileAttributes): FileVisitResult {
                        runCatching { Files.delete(f) }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(f: Path, e: java.io.IOException): FileVisitResult {
                        runCatching { Files.delete(f) }
                        return FileVisitResult.CONTINUE
                    }

                    override fun postVisitDirectory(d: Path, e: java.io.IOException?): FileVisitResult {
                        runCatching { Files.delete(d) }
                        return FileVisitResult.CONTINUE
                    }
                })
            }
        }

        /** How a real path is read; tests replace it to play a volume where that fails. */
        @Volatile
        internal var realPath: (Path) -> Path = { it.toRealPath() }

        /** The user the IDE runs as, or null when it cannot be looked up; tests replace it. */
        @Volatile
        internal var currentUser: (Path) -> UserPrincipal? = { p ->
            runCatching { p.fileSystem.userPrincipalLookupService.lookupPrincipalByName(System.getProperty("user.name")) }.getOrNull()
        }

        /**
         * The caller has read [d]'s attributes without following links: not a
         * symbolic link, not "other". Where the real path can be read, it must
         * also be the parent's real path plus [d]'s name. Where it cannot (some
         * RAM disks and network redirectors on Windows), the attributes decide,
         * so such a volume does not keep a folder per session.
         */
        private fun plainDirectory(d: Path): Boolean {
            val parent = d.toAbsolutePath().parent ?: return false
            val (real, parentReal) = runCatching { realPath(d) to realPath(parent) }.getOrNull() ?: return true
            return real == parentReal.resolve(d.fileName.toString())
        }

        /** Where to say that a folder could not be removed; the IDE service sets the IDE log. */
        @Volatile
        internal var log: (String) -> Unit = {}

        /** Whether that has been said in this plugin load; internal for tests. */
        internal val leftBehindSaid = java.util.concurrent.atomic.AtomicBoolean(false)

        /** Say once per plugin load that a folder is still there after its removal was tried. */
        private fun sayIfLeft(dir: Path) {
            if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS) && leftBehindSaid.compareAndSet(false, true)) {
                log(
                    "GPU Monitor: the private folder ${dir.fileName} in the IDE's temp folder could not be removed; " +
                        "it is tried again at the next start of a collector. Said once until the plugin is next loaded.",
                )
            }
        }
    }
}

/** A folder that only its owner may open. */
internal object OwnerOnly {
    private val RWX_OWNER = PosixFilePermissions.fromString("rwx------")

    /**
     * Make [dir] its owner's alone and check that it is. On Windows: one
     * access entry, its owner allowed everything, passed on to what is
     * created inside, and nothing else (the entries inherited from the
     * parent folder are replaced). On Linux and macOS: 0700. An
     * [IOException] when the file system offers neither or the result is
     * not as set.
     */
    fun restrict(dir: Path) {
        val acl = Files.getFileAttributeView(dir, AclFileAttributeView::class.java)
        when {
            acl != null -> {
                val entry = AclEntry.newBuilder()
                    .setType(AclEntryType.ALLOW)
                    .setPrincipal(acl.owner)
                    .setPermissions(EnumSet.allOf(AclEntryPermission::class.java))
                    .setFlags(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT)
                    .build()
                acl.acl = listOf(entry)
            }
            Files.getFileAttributeView(dir, PosixFileAttributeView::class.java) != null ->
                Files.setPosixFilePermissions(dir, RWX_OWNER)
            else -> throw IOException("the file system of $dir has no access control")
        }
        problem(dir)?.let { throw IOException("$dir could not be made its owner's alone: $it") }
    }

    /** Null when [dir] is its owner's alone, otherwise what is wrong. */
    fun problem(dir: Path): String? = try {
        val acl = Files.getFileAttributeView(dir, AclFileAttributeView::class.java)
        if (acl != null) {
            val owner = acl.owner
            val entries = acl.acl
            when {
                entries.size != 1 -> "${entries.size} access entries, not only the owner's"
                entries[0].type() != AclEntryType.ALLOW || entries[0].principal() != owner -> "its access entry is not the owner's"
                else -> null
            }
        } else {
            val perms = Files.getPosixFilePermissions(dir)
            if (perms == RWX_OWNER) null else "permissions ${PosixFilePermissions.toString(perms)}"
        }
    } catch (e: Exception) {
        "its access control could not be read ($e)"
    }
}

/**
 * The collector script's private copy, made as the IDE service makes it once
 * per session. Platform-free, so the soak and the tests use it too.
 */
internal object CollectorScript {
    const val PREFIX = "gpu-monitor-script-"

    /**
     * Copy [bytes] into a new private folder under [root], checked later
     * against their own SHA-256. First removes the folders of both kinds that
     * an earlier session left in [root] (an IDE that was killed, or a folder
     * Windows still held at exit), as the helper's start does.
     */
    fun copy(root: Path, bytes: ByteArray): PrivateCopy {
        PrivateCopy.deleteStale(root, PrivateCopy.PLUGIN_PREFIXES)
        return PrivateCopy.create(root, PREFIX, "gpu-collector.ps1", bytes.inputStream(), PrivateCopy.sha256(bytes), PrivateCopy.openOptions())
    }
}
