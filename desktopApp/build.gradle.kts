import org.gradle.language.jvm.tasks.ProcessResources
import org.gradle.process.CommandLineArgumentProvider
import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

kotlin {
    compilerOptions {
        allWarningsAsErrors.set(true)
    }
}

dependencies {
    implementation(projects.shared)

    implementation(compose.desktop.currentOs)
    implementation(libs.kotlinx.coroutinesSwing)

    testImplementation(libs.kotlin.test)
}

tasks.named<ProcessResources>("processResources") {
    from(rootProject.layout.projectDirectory.file("packaging/linux/com.worxbend.zephyr.png"))
}

/**
 * Points a test JVM's preference tree, temporary directory, and user home at task-owned scratch roots. The
 * roots are internal: their absolute location never affects results, so build-cache keys stay relocatable.
 */
class DesktopTestScratchArguments(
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
    jvmArgumentProviders.add(DesktopTestScratchArguments(fixtureRoot, preferencesRoot, homeRoot))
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

compose.desktop {
    application {
        mainClass = "com.worxbend.zephyr.MainKt"
        jvmArgs("-Djdk.http.auth.tunneling.disabledSchemes=")

        nativeDistributions {
            targetFormats(TargetFormat.AppImage, TargetFormat.Deb, TargetFormat.Rpm)
            packageName = "com.worxbend.zephyr"
            packageVersion = providers.gradleProperty("zephyrVersion").get()
            description = "A desktop GUI for SDKMAN"
            vendor = "Worxbend"
            licenseFile.set(rootProject.file("LICENSE"))
            modules("java.net.http", "java.prefs", "jdk.crypto.ec")
            linux {
                iconFile.set(rootProject.file("packaging/linux/com.worxbend.zephyr.png"))
                debMaintainer = "balyszyn@gmail.com"
                appCategory = "Development"
                rpmLicenseType = "MIT"
            }
        }
    }
}
