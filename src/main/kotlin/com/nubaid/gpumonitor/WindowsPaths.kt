package com.nubaid.gpumonitor

/**
 * Where the Windows programs this plugin starts live. They are always started
 * by absolute path: Windows looks for a bare program name in the current
 * directory before System32, so an IDE started inside an untrusted checkout
 * would run that checkout's powershell.exe or nvidia-smi.exe.
 *
 * Platform-free (the environment is passed in) so it can be tested anywhere.
 */
internal object WindowsPaths {

    private fun windowsRoot(env: Map<String, String>): String =
        listOf("SystemRoot", "windir").firstNotNullOfOrNull { env[it]?.trim()?.takeIf(String::isNotEmpty) } ?: "C:\\Windows"

    fun system32(env: Map<String, String>): String = windowsRoot(env) + "\\System32"

    fun powerShell(env: Map<String, String>): String = system32(env) + "\\WindowsPowerShell\\v1.0\\powershell.exe"

    /** Where the NVIDIA driver installs nvidia-smi, in the order to look. PATH is never searched. */
    fun nvidiaSmiCandidates(env: Map<String, String>): List<String> {
        val programFiles = listOf("ProgramW6432", "ProgramFiles")
            .firstNotNullOfOrNull { env[it]?.trim()?.takeIf(String::isNotEmpty) } ?: "C:\\Program Files"
        return listOf(
            system32(env) + "\\nvidia-smi.exe",
            programFiles + "\\NVIDIA Corporation\\NVSMI\\nvidia-smi.exe",
        )
    }
}
