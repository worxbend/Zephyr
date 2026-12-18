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

    implementation(libs.compose.uiToolingPreview)

    testImplementation(libs.kotlin.test)
}

/**
 * Points a test JVM's preference tree and temporary directory at task-owned scratch roots. The roots are
 * internal: their absolute location never affects results, so build-cache keys stay relocatable.
 */
class DesktopTestScratchArguments(
    @get:Internal val fixtureRoot: Provider<Directory>,
    @get:Internal val preferencesRoot: Provider<Directory>,
) : CommandLineArgumentProvider {
    override fun asArguments(): Iterable<String> =
        listOf(
            "-Djava.util.prefs.userRoot=${preferencesRoot.get().asFile.absolutePath}",
            "-Djava.io.tmpdir=${fixtureRoot.get().asFile.absolutePath}",
        )
}

// Tests must never consult or mutate the developer's ambient preference tree.
tasks.withType<Test>().configureEach {
    val fixtureRoot = layout.buildDirectory.dir("test-fixtures/$name")
    val preferencesRoot = layout.buildDirectory.dir("test-preferences/$name")
    jvmArgumentProviders.add(DesktopTestScratchArguments(fixtureRoot, preferencesRoot))
    doFirst {
        val fixtures = fixtureRoot.get().asFile
        val preferences = preferencesRoot.get().asFile
        fixtures.mkdirs()
        preferences.mkdirs()
        environment("TMPDIR", fixtures.absolutePath)
    }
}

compose.desktop {
    application {
        mainClass = "com.worxbend.zephyr.MainKt"

        nativeDistributions {
            targetFormats(TargetFormat.AppImage, TargetFormat.Deb, TargetFormat.Rpm)
            packageName = "com.worxbend.zephyr"
            packageVersion = providers.gradleProperty("zephyrVersion").get()
            description = "A desktop GUI for SDKMAN"
            vendor = "Worxbend"
            licenseFile.set(rootProject.file("LICENSE"))
            linux {
                iconFile.set(rootProject.file("packaging/linux/com.worxbend.zephyr.png"))
                debMaintainer = "balyszyn@gmail.com"
                appCategory = "Utility"
                rpmLicenseType = "MIT"
            }
        }
    }
}
