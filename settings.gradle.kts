plugins {
    // Auto-downloads the JDK 21 toolchain (kotlin.jvmToolchain) when it is not installed.
    // 0.8.0 fails on Gradle 9 ("JvmVendorSpec does not have member field IBM_SEMERU").
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "gpu-monitor"
