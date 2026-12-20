import org.gradle.process.CommandLineArgumentProvider
import org.gradle.testing.jacoco.plugins.JacocoTaskExtension
import org.gradle.testing.jacoco.tasks.JacocoReport

plugins {
    jacoco
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

kotlin {
    jvm()

    compilerOptions {
        allWarningsAsErrors.set(true)
    }

    sourceSets {
        commonMain.dependencies {
            implementation(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.material3)
            implementation(libs.compose.ui)
            implementation(libs.compose.components.resources)
            implementation(libs.compose.uiToolingPreview)
            implementation(libs.kotlinx.coroutinesCore)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.compose.uiTest)
            implementation(libs.kotlinx.coroutinesTest)
        }
        jvmMain.dependencies {
            implementation(libs.okio)
        }
        jvmTest.dependencies {
            implementation(compose.desktop.currentOs)
        }
    }
}

jacoco {
    toolVersion = "0.8.15"
}

val jvmCoverageReport by tasks.registering(JacocoReport::class) {
    group = "verification"
    description = "Reports measured shared JVM line and branch coverage without inventing a threshold."
    // Both inputs carry their producing tasks, so jvmTest and the JVM main compilation run first.
    executionData(
        tasks.named<Test>("jvmTest").map { test ->
            requireNotNull(test.extensions.getByType<JacocoTaskExtension>().destinationFile)
        },
    )
    classDirectories.from(
        kotlin.targets
            .getByName("jvm")
            .compilations
            .getByName("main")
            .output.classesDirs,
    )
    sourceDirectories.from(files("src/commonMain/kotlin", "src/jvmMain/kotlin"))
    reports {
        xml.required.set(true)
        html.required.set(true)
        csv.required.set(true)
    }
}

tasks.named("check") { dependsOn(jvmCoverageReport) }

tasks.register<JavaExec>("performanceProbe") {
    val testCompilation =
        kotlin.targets
            .getByName("jvm")
            .compilations
            .getByName("test")
    val performanceTemp = layout.buildDirectory.dir("tmp/performanceProbe")
    group = "verification"
    description = "Report synthetic filtering, search, bounded-read, and inventory baselines without timing gates."
    dependsOn("jvmTestClasses")
    classpath = files(testCompilation.output.allOutputs, testCompilation.runtimeDependencyFiles)
    mainClass.set("com.worxbend.zephyr.quality.PerformanceProbeKt")
    jvmArgumentProviders.add(
        CommandLineArgumentProvider {
            listOf("-Djava.io.tmpdir=${performanceTemp.get().asFile.absolutePath}")
        },
    )
    doFirst {
        val tempDir = performanceTemp.get().asFile
        tempDir.mkdirs()
        environment("TMPDIR", tempDir.absolutePath)
    }
}

/**
 * Points a test JVM's preference tree, temporary directory, and user home at task-owned scratch roots. The
 * roots are internal: their absolute location never affects results, so build-cache keys stay relocatable.
 */
class TestScratchArguments(
    @get:Internal val fixtureRoot: Provider<Directory>,
    @get:Internal val preferencesRoot: Provider<Directory>,
    @get:Internal val homeRoot: Provider<Directory>,
) : CommandLineArgumentProvider {
    override fun asArguments(): Iterable<String> =
        listOf(
            "-Djava.util.prefs.userRoot=${preferencesRoot.get().asFile.absolutePath}",
            "-Djava.io.tmpdir=${fixtureRoot.get().asFile.absolutePath}",
            "-Duser.home=${homeRoot.get().asFile.absolutePath}",
        )
}

// Tests must never consult or mutate the developer's ambient preference tree, home, or SDKMAN_DIR.
tasks.withType<Test>().configureEach {
    val fixtureRoot = layout.buildDirectory.dir("test-fixtures/$name")
    val preferencesRoot = layout.buildDirectory.dir("test-preferences/$name")
    val homeRoot = layout.buildDirectory.dir("test-home/$name")
    jvmArgumentProviders.add(TestScratchArguments(fixtureRoot, preferencesRoot, homeRoot))
    // Shell fixtures and no-follow filesystem tests need the same task-owned root.
    doFirst {
        val fixtures = fixtureRoot.get().asFile
        val preferences = preferencesRoot.get().asFile
        val home = homeRoot.get().asFile
        fixtures.deleteRecursively()
        preferences.deleteRecursively()
        home.deleteRecursively()
        val xdgConfig = home.resolve(".config")
        val xdgCache = home.resolve(".cache")
        val xdgState = home.resolve(".local/state")
        fixtures.mkdirs()
        preferences.mkdirs()
        xdgConfig.mkdirs()
        xdgCache.mkdirs()
        xdgState.mkdirs()
        environment("TMPDIR", fixtures.absolutePath)
        environment("HOME", home.absolutePath)
        environment("XDG_CONFIG_HOME", xdgConfig.absolutePath)
        environment("XDG_CACHE_HOME", xdgCache.absolutePath)
        environment("XDG_STATE_HOME", xdgState.absolutePath)
        for (variable in listOf(
            "SDKMAN_DIR",
            "GTK_THEME",
            "gtk_theme",
            "RUNNER_TEMP",
            "runner_temp",
            "HTTP_PROXY",
            "http_proxy",
            "HTTPS_PROXY",
            "https_proxy",
            "ALL_PROXY",
            "all_proxy",
            "NO_PROXY",
            "no_proxy",
        )) {
            environment.remove(variable)
        }
    }
}
