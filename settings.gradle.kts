plugins {
    // Auto-downloads the JDK 17 toolchain if only a newer JDK (e.g. 25) is installed
    id("org.gradle.toolchains.foojay-resolver-convention") version "0.8.0"
}

rootProject.name = "gpu-monitor"
