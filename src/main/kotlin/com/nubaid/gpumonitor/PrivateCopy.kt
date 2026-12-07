package com.nubaid.gpumonitor

import com.sun.nio.file.ExtendedOpenOption
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

/**
 * A program or script the plugin runs, copied into a folder of its own and
 * checked right before every use.
 *
 * - The folder is made fresh with a random name under the IDE's temp folder
 *   and holds only the file. Windows loads some of a program's libraries from
 *   the program's own folder first, so a file dropped next to it would run
 *   inside it; [check] refuses the folder then.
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
        val ch = try {
            Files.newByteChannel(file, options)
        } catch (e: Exception) {
            return Check(null, "${file.fileName} could not be opened ($e)")
        }
        try {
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
        val end = System.nanoTime() + waitMs * 1_000_000
        while (true) {
            deleteTree(dir)
            if (!Files.exists(dir) || System.nanoTime() >= end) return
            try {
                Thread.sleep(50)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
    }

    companion object {
        private val isWindows = System.getProperty("os.name").startsWith("Windows")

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
        fun create(root: Path, prefix: String, name: String, content: InputStream, sha256: String, options: Set<OpenOption>): PrivateCopy {
            Files.createDirectories(root)
            val dir = Files.createTempDirectory(root, prefix)
            try {
                val file = dir.resolve(name)
                writeNew(file, content)
                // Only matters where a program needs the bit (tests on Linux and macOS).
                if (!isWindows) file.toFile().setExecutable(true, true)
                return PrivateCopy(dir.toAbsolutePath(), file.toAbsolutePath(), sha256, options)
            } catch (e: Exception) {
                deleteTree(dir)
                throw e
            }
        }

        /** Write [file], which must not exist yet. */
        fun writeNew(file: Path, content: InputStream) {
            Files.newOutputStream(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { content.copyTo(it) }
        }

        /** Remove the folders named [prefix]* under [root] that an earlier IDE session left behind. */
        fun deleteStale(root: Path, prefix: String) {
            if (!Files.isDirectory(root)) return
            runCatching {
                Files.newDirectoryStream(root, "$prefix*").use { s -> s.forEach { if (Files.isDirectory(it)) deleteTree(it) } }
            }
        }

        fun sha256(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

        private fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }

        private fun deleteTree(dir: Path) {
            runCatching {
                Files.walk(dir).use { s -> s.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.delete(it) } } }
            }
        }
    }
}
