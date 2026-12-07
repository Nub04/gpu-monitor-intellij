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
    fun `detaching the supervisor and marking the collector disposed are not`() {
        val sched = java.util.concurrent.Executors.newSingleThreadScheduledExecutor()
        try {
            val sup = SourceSupervisor(sched, hasDemand = { true }, launch = { AutoCloseable { BlockingCheck.check("wait") } })
            sup.demandChanged()
            Thread.sleep(200)
            var running: AutoCloseable? = null
            onFakeEdt { running = sup.detach() }
            assertEquals(emptyList<String>(), tripped)
            running!!.close()
        } finally {
            sched.shutdownNow()
        }
    }
}
