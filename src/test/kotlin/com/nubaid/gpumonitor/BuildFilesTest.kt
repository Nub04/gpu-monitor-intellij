package com.nubaid.gpumonitor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Properties

/** Checks on the build files themselves. Gradle runs tests in the project folder. */
class BuildFilesTest {

    private fun properties(path: String): Properties =
        Properties().apply { File(path).inputStream().use { load(it) } }

    @Test
    fun `the Gradle wrapper checks the distribution it downloads`() {
        // Without distributionSha256Sum the wrapper runs whatever zip the
        // distribution URL serves.
        val p = properties("gradle/wrapper/gradle-wrapper.properties")
        val url = p.getProperty("distributionUrl")
        assertTrue(url, url.endsWith("/gradle-9.9.3-bin.zip"))
        // The value services.gradle.org publishes for gradle-9.9.3-bin.zip.
        assertEquals(
            "4f2135b741f272acc88c168a52202a0a63fceee0cd61ee753da79694cd2b1e4b",
            p.getProperty("distributionSha256Sum"),
        )
    }
}
