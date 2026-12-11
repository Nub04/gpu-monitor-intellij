package com.nubaid.gpumonitor

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections

/**
 * Waits, process starts, hashing and file deletes are marked with
 * [BlockingCheck]; the IDE points it at its "not on the EDT" assertion in
 * internal and test mode. Here a thread named "fake-edt" stands for the EDT.
 */
class BlockingCheckTest {

    private val tripped: MutableList<String> = Collections.synchronizedList(mutableListOf())

    init {
        BlockingCheck.hook = { what -> if (Thread.currentThread().name == "fake-edt") tripped += what }
    }

    @After
    fun tearDown() {
        BlockingCheck.hook = null
    }

    private fun onFakeEdt(block: () -> Unit) {
        val t = Thread(block, "fake-edt")
        t.start()
        t.join(10_000)
    }

    @Test
    fun `copying, checking, hashing and deleting are marked`() {
        val root = Files.createDirectories(Path.of("build/tmp/blocking-check-test")).toAbsolutePath()
        val bytes = "x".toByteArray()
        onFakeEdt {
            val c = PrivateCopy.create(root, "b-", "f.exe", ByteArrayInputStream(bytes), PrivateCopy.sha256(bytes), PrivateCopy.openOptions())
            c.check().lock?.close()
            c.delete()
        }
        assertTrue(tripped.toString(), tripped.containsAll(listOf("copy", "hash", "delete")))
    }

    @Test
    fun `what the IDE's dispose does on the EDT is not`() {
        val root = Files.createDirectories(Path.of("build/tmp/blocking-check-test")).toAbsolutePath()
        val bytes = "x".toByteArray()
        val make = { PrivateCopy.create(root, "b-", "f.exe", ByteArrayInputStream(bytes), PrivateCopy.sha256(bytes), PrivateCopy.openOptions()) }
        val sched = java.util.concurrent.Executors.newSingleThreadScheduledExecutor()
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val sup = SourceSupervisor(sched, hasDemand = { true }, launch = { AutoCloseable { BlockingCheck.check("wait") } })
            sup.demandChanged()
            Thread.sleep(200)
            // As the service sets them up: copies removed on a pooled thread.
            val later: (PrivateCopy) -> Unit = { c -> pool.execute { c.delete() } }
            val inUse = SharedCopy(later)
            val held = inUse.acquire(make)!!
            val idle = SharedCopy(later)
            val free = idle.acquire(make)!!
            idle.release()
            val helper = HelperCollector(
                bundle = null, folderRoot = root, lockOptions = PrivateCopy.openOptions(), environment = {},
                intervalMs = 2000, firstLineTimeoutMs = 30_000, log = {}, scheduler = sched, copy = inUse,
            )
            val windows = WindowsCollector(helper, { _, _ -> null }) {}
            var running: AutoCloseable? = null
            onFakeEdt {
                running = sup.detach()
                windows.dispose()
                inUse.dispose()
                idle.dispose()
            }
            assertEquals(emptyList<String>(), tripped)
            running!!.close()
            pool.submit {}.get()
            assertTrue("the copy still in use stays", Files.exists(held.dir))
            assertTrue("the free copy is removed on the pool", !Files.exists(free.dir))
            inUse.release()
            pool.submit {}.get()
            assertTrue("and the other once its run ends", !Files.exists(held.dir))
        } finally {
            sched.shutdownNow()
            pool.shutdownNow()
        }
    }
}
