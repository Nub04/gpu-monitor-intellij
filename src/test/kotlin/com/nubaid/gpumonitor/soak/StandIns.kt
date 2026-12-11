package com.nubaid.gpumonitor.soak

import com.nubaid.gpumonitor.HelperCollector
import com.nubaid.gpumonitor.PrivateCopy
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path

/** How the bundled helper behaves for one service, that is one plugin load. */
internal enum class HelperMode(val script: String?) {
    /** Works. */
    OK("ok"),

    /** Works, then exits after a few hundred readings, again and again: restarted with back-off. */
    CRASH("crash"),

    /** Exits after its first line: the collector script takes over. */
    EXIT_EARLY("exit_early"),

    /** Prints nothing: ended at its first-line limit, then the collector script. */
    STALL("stall"),

    /** DXGI lists no adapter: ended, then the collector script. */
    NO_DXGI("no_dxgi"),

    /** Fails its SHA-256 check: the collector script. */
    BAD_HASH("ok"),

    /** Not in the plugin: the collector script. */
    MISSING(null),
}

/**
 * The bash stand-ins (src/test/resources/soak), filled in and written to
 * [dir]. The helper and the collector script are given as bytes, which the
 * plugin's code copies into private folders as it copies the real ones.
 * [helperStart]: the pattern step the helper starts at, or "random".
 */
internal class StandIns(val dir: Path, private val helperStart: String = "random") {
    private fun resource(name: String): String =
        requireNotNull(javaClass.getResourceAsStream("/soak/$name")) { "/soak/$name missing" }.use { it.readBytes().decodeToString() }

    private fun fill(text: String, vararg values: Pair<String, String>): String {
        var t = text
        for ((k, v) in values) t = t.replace("@$k@", v)
        check(!Regex("@[A-Z_]+@").containsMatchIn(t)) { "a placeholder is left in a stand-in" }
        return t
    }

    /** nvidia-smi: long-running with -lms for the helper path, one answer per call for the poller. */
    val nvidiaSmi: Path = dir.resolve("nvidia-smi").also {
        Files.writeString(it, fill(resource("nvidia-smi-standin.sh"), "PACE" to PACE))
        it.toFile().setExecutable(true, true)
    }

    /** A path where no nvidia-smi is, for a service without one. */
    val noNvidiaSmi: Path = dir.resolve("absent/nvidia-smi")

    val collectorBytes: ByteArray = fill(resource("collector-standin.sh"), "PACE" to PACE).toByteArray()

    private val helperBytes: Map<String, ByteArray> = HelperMode.entries.mapNotNull { it.script }.distinct().associateWith { mode ->
        fill(
            resource("gpumon-standin.sh"),
            "MODE" to mode,
            "START" to helperStart,
            "STARTS" to STARTS,
            "CRASH_AFTER" to CRASH_AFTER.toString(),
            "PACE" to PACE,
            "PATTERN" to PATTERN,
        ).toByteArray()
    }

    /** The bundle a service is given for [mode], as GpuMonitorService builds it from the plugin jar. */
    fun bundle(mode: HelperMode): HelperCollector.Bundle {
        val bytes = mode.script?.let { helperBytes.getValue(it) }
        val sha = when {
            bytes == null -> "0".repeat(64)
            mode == HelperMode.BAD_HASH -> PrivateCopy.sha256(bytes + 0x0a)
            else -> PrivateCopy.sha256(bytes)
        }
        return HelperCollector.Bundle("win-x64", sha) { bytes?.let { ByteArrayInputStream(it) } }
    }

    companion object {
        /** Seconds between stand-in lines. */
        const val PACE = "0.004"

        /** Readings before the CRASH helper exits: about a second, more than Timings.HEALTHY_RUN_MS. */
        const val CRASH_AFTER = 250

        /**
         * The NVIDIA GPU's load, power state and power source, one step per
         * reading (about 1.8 s of simulated time), about 40 minutes in all:
         * busy; awake and idle for 24 minutes (sensors pause after 30 s, a
         * 5-minute read after 5 minutes awake, then a pause again); asleep;
         * busy again, with a sleep state just after nvidia-smi starts; idle
         * on battery; no power state; asleep with the power source unknown.
         */
        private val SEGMENTS = listOf(
            "35:D0:f" to 40,
            "0:D0:f" to 800,
            "0:D3:f" to 120,
            "50:D0:f" to 20,
            "40:D3:f" to 4,
            "40:D0:f" to 10,
            "0:D0:t" to 200,
            "20:n:n" to 10,
            "0:n:n" to 60,
            "0:D3:n" to 60,
        )

        val PATTERN: String = SEGMENTS.flatMap { (step, count) -> List(count) { step } }.joinToString(" ")

        /** Where each segment starts: a helper started with START random begins at one of them. */
        val STARTS: String = SEGMENTS.runningFold(0) { at, (_, count) -> at + count }.dropLast(1).joinToString(" ")
    }
}
