plugins {
    id("org.jetbrains.kotlin.jvm") version "2.3.21"
    id("org.jetbrains.intellij.platform") version "2.16.0"
}

group = "com.nubaid"
version = "0.1.1"

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    intellijPlatform {
        intellijIdea("2026.1.4")
    }
    // Declared explicitly rather than relying on the copy the IDE happens to
    // ship in lib/. Jars in lib/ are an unversioned implementation detail, not
    // plugin API; when one is relocated or shaded this would fail at runtime
    // with NoClassDefFoundError during service construction.
    implementation("com.google.code.gson:gson:2.11.0")
}

intellijPlatform {
    pluginConfiguration {
        ideaVersion {
            sinceBuild.set("261")
            untilBuild.set(provider { null })
        }
    }
    buildSearchableOptions = false
}

kotlin {
    jvmToolchain(21)
}
