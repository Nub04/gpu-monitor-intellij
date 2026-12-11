package com.nubaid.gpumonitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path

/** One private copy per session, removed when the session ends and no run uses it. */
class SharedCopyTest {

    private val root: Path = Files.createDirectories(Path.of("build/tmp/shared-copy-test")).toAbsolutePath()
    private val bytes = "pretend program".toByteArray()
    private var made = 0

    private fun make(): PrivateCopy {
        made++
        return PrivateCopy.create(root, "s-", "gpumon.exe", ByteArrayInputStream(bytes), PrivateCopy.sha256(bytes), PrivateCopy.openOptions())
    }

    private fun shared() = SharedCopy()

    @Test
    fun `the copy is made once and shared by every run`() {
        val s = shared()
        val a = s.acquire(::make)!!
        val b = s.acquire(::make)!!
        assertSame(a, b)
        assertEquals(1, made)
        s.release(); s.release()
        s.dispose()
        assertFalse(Files.exists(a.dir))
    }

    @Test
    fun `a copy still in use outlives dispose and goes with the last run`() {
        val s = shared()
        val c = s.acquire(::make)!!
        s.dispose()
        assertTrue(Files.exists(c.dir))
        assertNull("no new run after dispose", s.acquire(::make))
        s.release()
        assertFalse(Files.exists(c.dir))
    }

    @Test
    fun `nothing is made after dispose`() {
        val s = shared()
        s.dispose()
        assertNull(s.acquire(::make))
        assertEquals(0, made)
    }

    @Test
    fun `a copy finished after dispose is removed at once`() {
        val s = shared()
        var made: PrivateCopy? = null
        val got = s.acquire {
            s.dispose()
            make().also { made = it }
        }
        assertNull(got)
        assertFalse(Files.exists(made!!.dir))
    }

    @Test
    fun `dispose leaves the removing to the deleter it was given`() {
        val handed = mutableListOf<PrivateCopy>()
        val s = SharedCopy { handed += it }
        val c = s.acquire(::make)!!
        s.release()
        s.dispose()
        assertEquals(listOf(c), handed)
        assertTrue("not removed by dispose itself", Files.exists(c.dir))
        c.delete()
    }
}
