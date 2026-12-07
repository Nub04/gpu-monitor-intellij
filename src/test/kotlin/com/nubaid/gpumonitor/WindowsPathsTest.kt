package com.nubaid.gpumonitor

import org.junit.Assert.assertEquals
import org.junit.Test

/** Programs on Windows are started by absolute path only, never by bare name or through PATH. */
class WindowsPathsTest {

    @Test
    fun `Windows PowerShell is found under SystemRoot`() {
        assertEquals(
            "D:\\Win\\System32\\WindowsPowerShell\\v1.0\\powershell.exe",
            WindowsPaths.powerShell(mapOf("SystemRoot" to "D:\\Win", "windir" to "E:\\Other")),
        )
    }

    @Test
    fun `windir and then C Windows stand in when SystemRoot is not set`() {
        assertEquals("E:\\Other\\System32\\WindowsPowerShell\\v1.0\\powershell.exe", WindowsPaths.powerShell(mapOf("windir" to "E:\\Other")))
        assertEquals("C:\\Windows\\System32\\WindowsPowerShell\\v1.0\\powershell.exe", WindowsPaths.powerShell(emptyMap()))
        assertEquals("C:\\Windows\\System32\\WindowsPowerShell\\v1.0\\powershell.exe", WindowsPaths.powerShell(mapOf("SystemRoot" to " ")))
    }

    @Test
    fun `nvidia-smi is looked for in System32 and then in the NVSMI folder only`() {
        val env = mapOf("SystemRoot" to "C:\\Windows", "ProgramW6432" to "C:\\Program Files", "ProgramFiles" to "C:\\Program Files (x86)")
        assertEquals(
            listOf(
                "C:\\Windows\\System32\\nvidia-smi.exe",
                "C:\\Program Files\\NVIDIA Corporation\\NVSMI\\nvidia-smi.exe",
            ),
            WindowsPaths.nvidiaSmiCandidates(env),
        )
        assertEquals(
            "D:\\PF\\NVIDIA Corporation\\NVSMI\\nvidia-smi.exe",
            WindowsPaths.nvidiaSmiCandidates(mapOf("ProgramFiles" to "D:\\PF"))[1],
        )
    }
}
