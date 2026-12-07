import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.api.tasks.testing.logging.TestLogEvent
import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType
import java.security.MessageDigest

plugins {
    id("org.jetbrains.kotlin.jvm") version "2.5.0"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = "com.nubaid"
version = "0.2.0"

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
    implementation("com.google.code.gson:gson:2.11.0") {
        // Compile-time annotations only; nothing reads them at run time.
        exclude(group = "com.google.errorprone", module = "error_prone_annotations")
    }

    // Plain JUnit 4 unit tests for the platform-free parts (parsing, the
    // collector process wrapper, the start/stop supervisor).
    testImplementation("junit:junit:4.13.2")
}

intellijPlatform {
    pluginConfiguration {
        ideaVersion {
            sinceBuild.set("261")
            untilBuild.set(provider { null })
        }
    }
    buildSearchableOptions = false

    // The plugin verifier (verifyPlugin) against the oldest IDE the plugin
    // supports (sinceBuild 261: IntelliJ IDEA 2026.1) and the newest release
    // when this was written. -PverifyIdes=<version>,<version> to choose others.
    pluginVerification {
        ides {
            providers.gradleProperty("verifyIdes").orElse("2026.1,2026.3.1").get()
                .split(',').map { it.trim() }.filter { it.isNotEmpty() }
                .forEach { create(IntelliJPlatformType.IntellijIdea, it) }
        }
    }
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        // The default ("enable") writes a bridge into every class that
        // implements a platform interface, one per default method, calling the
        // interface's own body. Each bridge is a call to the method it forwards
        // to, so the jar used ToolWindowFactory's deprecated isApplicable and
        // isDoNotActivateOnStart, the deprecated
        // StatusBarWidget.getPresentation(PlatformType), and the experimental
        // getAnchor, getIcon and manage, none of which this plugin needs; the
        // plugin verifier reports such uses.
        jvmDefault.set(org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode.NO_COMPATIBILITY)
    }
}

tasks.test {
    maxHeapSize = "256m"
    // Every test's result and the totals in the log, so a CI log shows which
    // tests ran on which system: the Windows-only ones are skipped elsewhere.
    testLogging {
        events(TestLogEvent.PASSED, TestLogEvent.SKIPPED, TestLogEvent.FAILED)
        exceptionFormat = TestExceptionFormat.FULL
    }
    val os = System.getProperty("os.name")
    // Lines a test prints as "[report] ...", such as what the JDK reports for
    // a Windows junction, go to the build log; other test output does not.
    addTestOutputListener(object : TestOutputListener {
        override fun onOutput(testDescriptor: TestDescriptor, outputEvent: TestOutputEvent) {
            if (outputEvent.message.startsWith("[report] ")) print(outputEvent.message)
        }
    })
    addTestListener(object : TestListener {
        override fun beforeSuite(suite: TestDescriptor) {}
        override fun beforeTest(testDescriptor: TestDescriptor) {}
        override fun afterTest(testDescriptor: TestDescriptor, result: TestResult) {}
        override fun afterSuite(suite: TestDescriptor, result: TestResult) {
            if (suite.parent == null) {
                println(
                    "Tests on $os: ${result.testCount} run, ${result.successfulTestCount} passed, " +
                        "${result.failedTestCount} failed, ${result.skippedTestCount} skipped"
                )
            }
        }
    })
}

// RealHelperTest as a plain JUnit run, outside the IntelliJ Platform test
// task. That task stops on Windows on Arm because the IDE it downloads
// declares no aarch64 launcher; the helper code it tests uses no IDE classes.
// The Kotlin runtime is otherwise left out (the IDE provides it), so this
// run gets its own copy.
val realHelperTestRuntime: Configuration by configurations.creating
dependencies {
    realHelperTestRuntime("org.jetbrains.kotlin:kotlin-stdlib:2.5.0")
}

tasks.register<JavaExec>("realHelperTest") {
    group = "verification"
    description = "Starts a bundled gpumon.exe through the plugin's launch code (RealHelperTest)."
    dependsOn(tasks.named("testClasses"))
    classpath = sourceSets["test"].runtimeClasspath + realHelperTestRuntime
    mainClass.set("org.junit.runner.JUnitCore")
    args("com.nubaid.gpumonitor.RealHelperTest")
    maxHeapSize = "256m"
}

// The simulated-day soak (src/test/kotlin/com/nubaid/gpumonitor/soak): a
// plain program, not a test, so neither `test` nor `check` runs it. It
// starts each of its runs in a JVM of its own with the serial collector.
// ./gradlew soak, or ./gradlew soak --args="--runs 5" for the median of
// five runs. Linux only: the programs it starts are bash stand-ins.
tasks.register<JavaExec>("soak") {
    group = "verification"
    description = "Replays a simulated day through the plugin's collector code and checks that nothing grows (see the README)."
    dependsOn(tasks.named("testClasses"))
    classpath = sourceSets["test"].runtimeClasspath + realHelperTestRuntime
    mainClass.set("com.nubaid.gpumonitor.soak.SoakKt")
    maxHeapSize = "64m"
    val dir = layout.buildDirectory.dir("tmp/soak")
    argumentProviders.add(CommandLineArgumentProvider { listOf("--dir", dir.get().asFile.absolutePath) })
}

// ---------- The bundled helper, gpumon.exe ----------
//
// Prebuilt helpers are picked up from helpers/<rid>/gpumon.exe, or from
// another folder given as -PgpumonHelpers=<dir>, for rid win-x64 and
// win-arm64. Each one found is packed into the plugin jar as
// /helpers/<rid>/gpumon.exe, and its SHA-256 is compiled into the plugin
// (HelperHashes). With none given, the build works the same and the plugin
// has no bundled helper. CI builds the two helpers from collector/ and
// packages with -PrequireHelpers, which fails the build unless both are there.

abstract class BundleHelpers : DefaultTask() {
    @get:Internal
    abstract val helpersDir: DirectoryProperty

    @get:Input
    abstract val rids: ListProperty<String>

    /** Fail unless every rid has a helper (-PrequireHelpers). */
    @get:Input
    abstract val requireHelpers: Property<Boolean>

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    val helperFiles: FileTree
        get() = helpersDir.asFileTree.matching { rids.get().forEach { include("$it/gpumon.exe") } }

    @get:OutputDirectory
    abstract val resourcesDir: DirectoryProperty

    @get:OutputDirectory
    abstract val sourcesDir: DirectoryProperty

    @TaskAction
    fun bundle() {
        val res = resourcesDir.get().asFile.apply { deleteRecursively(); mkdirs() }
        val src = sourcesDir.get().asFile.apply { deleteRecursively(); mkdirs() }
        val hashes = rids.get().associateWith { rid ->
            val exe = helpersDir.get().file("$rid/gpumon.exe").asFile
            if (!exe.isFile || exe.length() == 0L) {
                ""
            } else {
                exe.copyTo(File(res, "helpers/$rid/gpumon.exe"))
                MessageDigest.getInstance("SHA-256").digest(exe.readBytes())
                    .joinToString("") { "%02x".format(it) }
            }
        }
        hashes.forEach { (rid, sha) -> logger.lifecycle("gpumon.exe for $rid: ${sha.ifEmpty { "not bundled" }}") }
        val missing = hashes.filterValues { it.isEmpty() }.keys
        if (requireHelpers.get() && missing.isNotEmpty()) {
            throw GradleException(
                "-PrequireHelpers: no gpumon.exe (or an empty one) for ${missing.joinToString(", ")} in ${helpersDir.get().asFile}"
            )
        }
        val consts = hashes.entries.joinToString("\n") { (rid, sha) ->
            "    const val ${rid.uppercase().replace('-', '_')}: String = \"$sha\""
        }
        val cases = hashes.keys.joinToString("\n") { rid ->
            "        \"$rid\" -> ${rid.uppercase().replace('-', '_')}"
        }
        File(src, "com/nubaid/gpumonitor").mkdirs()
        File(src, "com/nubaid/gpumonitor/HelperHashes.kt").writeText(
            """
            |// Generated by the bundleHelpers task in build.gradle.kts. Do not edit.
            |package com.nubaid.gpumonitor
            |
            |/** SHA-256 of each gpumon.exe bundled in this build, by Windows CPU type; empty when none is bundled. */
            |internal object HelperHashes {
            |$consts
            |
            |    fun forRid(rid: String): String = when (rid) {
            |$cases
            |        else -> ""
            |    }
            |}
            |""".trimMargin()
        )
    }
}

val bundleHelpers = tasks.register<BundleHelpers>("bundleHelpers") {
    helpersDir.set(layout.projectDirectory.dir(providers.gradleProperty("gpumonHelpers").orElse("helpers")))
    rids.set(listOf("win-x64", "win-arm64"))
    // -PrequireHelpers alone means true.
    requireHelpers.set(providers.gradleProperty("requireHelpers").map { it != "false" }.orElse(false))
    resourcesDir.set(layout.buildDirectory.dir("generated/helpers/resources"))
    sourcesDir.set(layout.buildDirectory.dir("generated/helpers/kotlin"))
}

sourceSets.named("main") {
    resources.srcDir(bundleHelpers.flatMap { it.resourcesDir })
}

kotlin.sourceSets.named("main") {
    kotlin.srcDir(bundleHelpers.flatMap { it.sourcesDir })
}

tasks.processResources {
    // The plugin's own licence, in the jar ...
    from(layout.projectDirectory.file("LICENSE")) { into("META-INF") }
}

tasks.prepareSandbox {
    // ... and at the top of the plugin zip.
    from(layout.projectDirectory.file("LICENSE")) { into(pluginName) }
}
