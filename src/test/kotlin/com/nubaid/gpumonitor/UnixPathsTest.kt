package com.nubaid.gpumonitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Linux and macOS programs come from fixed absolute paths, never from PATH. */
class UnixPathsTest {

    @Test
    fun `nvidia-smi is looked for only at fixed absolute paths, WSL's included`() {
        assertTrue(UnixPaths.NVIDIA_SMI.all { it.startsWith("/") && it.endsWith("/nvidia-smi") })
        assertTrue("/usr/lib/wsl/lib/nvidia-smi" in UnixPaths.NVIDIA_SMI)
        assertEquals("/usr/bin/nvidia-smi", UnixPaths.NVIDIA_SMI.first())
    }

    @Test
    fun `the first nvidia-smi that exists is used`() {
        assertEquals("/usr/lib/wsl/lib/nvidia-smi", UnixPaths.nvidiaSmi { it == "/usr/lib/wsl/lib/nvidia-smi" })
    }

    @Test
    fun `without nvidia-smi at any of them there are simply no NVIDIA sensors`() {
        assertNull(UnixPaths.nvidiaSmi { false })
    }

    @Test
    fun `ioreg is the system's own`() {
        assertEquals("/usr/sbin/ioreg", UnixPaths.ioreg { true })
        assertNull(UnixPaths.ioreg { false })
    }

    @Test
    fun `no program in the plugin is started by a bare name`() {
        for (f in File("src/main/kotlin").walk().filter { it.name.endsWith(".kt") }) {
            for (m in Regex("""\bexec\(\s*"([^"]*)"""").findAll(f.readText())) {
                assertTrue("${f.name}: exec(\"${m.groupValues[1]}\") is not an absolute path", m.groupValues[1].startsWith("/"))
            }
        }
    }
}
