import org.gradle.language.jvm.tasks.ProcessResources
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
                shortcut = true
                menuGroup = "Development"
                appCategory = "Development"
                rpmLicenseType = "MIT"
            }
        }
    }
}
