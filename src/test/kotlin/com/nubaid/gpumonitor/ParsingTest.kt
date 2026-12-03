package com.nubaid.gpumonitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ParsingTest {

    @Test
    fun `parseNumber accepts plain decimals and rejects nvidia-smi placeholders`() {
        assertEquals(12.5, parseNumber(" 12.5 ")!!, 0.0)
        assertEquals(0.0, parseNumber("0")!!, 0.0)
        assertNull(parseNumber("[N/A]"))
        assertNull(parseNumber("[Not Supported]"))
        assertNull(parseNumber(""))
        assertNull(parseNumber(null))
        assertNull(parseNumber("-3"))
    }

    @Test
    fun `snapshot with collapsed single-element arrays is normalised`() {
        val line = """{"ts":1,"platform":"windows",""" +
            """"adapters":{"id":0,"name":"RTX","vendor":"nvidia","util":42.5,"engines":{"3D":42.5}},""" +
            """"processes":null}"""
        val snap = SnapshotParser.parse(line)!!
        assertEquals(1, snap.adapters.size)
        assertEquals("RTX", snap.adapters[0].name)
        assertEquals(42.5, snap.adapters[0].util, 0.0)
        assertEquals(42.5, snap.adapters[0].engines["3D"]!!, 0.0)
        assertEquals(0, snap.processes.size)
    }

    @Test
    fun `real collector output parses`() {
        // Captured from gpu-collector.ps1 on Windows (Intel Arc iGPU + RTX 5060 laptop GPU).
        val line = javaClass.getResourceAsStream("/collector-sample.jsonl")!!
            .readBytes().toString(Charsets.UTF_8).trim()
        val snap = SnapshotParser.parse(line)!!
        assertEquals("windows", snap.platform)
        assertEquals(2, snap.adapters.size)
        val (igpu, dgpu) = snap.adapters
        assertEquals(true, igpu.integrated)
        assertEquals("intel", igpu.vendor)
        assertEquals("nvidia", dgpu.vendor)
        assertEquals("dxgi+nvml+perf-counters", dgpu.source)
        assertEquals(8151.0, dgpu.memTotalMB!!, 0.0)
        assertNull(dgpu.fanPct)
        assertEquals(true, snap.processes.isNotEmpty())
    }

    @Test
    fun `non-json collector output is ignored`() {
        assertNull(SnapshotParser.parse("WARNING: something"))
        assertNull(SnapshotParser.parse(""))
        assertNull(SnapshotParser.parse("[1,2,3]"))
    }

    @Test
    fun `nvidia-smi gpu rows parse with N-A fields as null`() {
        val out = "0, NVIDIA GeForce RTX 5060 Laptop GPU, 3, 30, 352, 8151, 55.69, 9.87, [N/A], 180, 405, [N/A]\n" +
            "garbage line\n"
        val gpus = NvidiaSmiCsv.parseGpus(out)
        assertEquals(1, gpus.size)
        val g = gpus[0]
        assertEquals("NVIDIA GeForce RTX 5060 Laptop GPU", g.name)
        assertEquals(3.0, g.util, 0.0)
        assertEquals(352.0, g.memUsedMB!!, 0.0)
        assertEquals(55.69, g.tempC!!, 0.0)
        assertNull(g.powerLimitW)
        assertNull(g.fanPct)
        assertEquals(405.0, g.memClockMHz!!, 0.0)
    }

    @Test
    fun `nvidia-smi app rows skip headers and out-of-range pids instead of throwing`() {
        val out = "pid, process_name, used_memory\n" +
            "1234, /usr/bin/python3, 512\n" +
            "99999999999999, /x, 1\n"
        val apps = NvidiaSmiCsv.parseApps(out)
        assertEquals(1, apps.size)
        assertEquals(1234, apps[0].pid)
        assertEquals("python3", apps[0].name)
        assertEquals(512.0, apps[0].memMB, 0.0)
    }
}
