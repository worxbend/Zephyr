import org.gradle.testing.jacoco.plugins.JacocoTaskExtension
import org.gradle.testing.jacoco.tasks.JacocoReport
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    jacoco
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

kotlin {
    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_21)
        }
    }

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
    toolVersion = libs.versions.jacoco.get()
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

tasks.named<Test>("jvmTest") {
    jvmArgs("-Djdk.http.auth.tunneling.disabledSchemes=")
}

tasks.named("check") { dependsOn(jvmCoverageReport) }

tasks.register<JavaExec>("performanceProbe") {
    val testCompilation =
        kotlin.targets
            .getByName("jvm")
            .compilations
            .getByName("test")
    group = "verification"
    description = "Report synthetic filtering, search, bounded-read, and inventory baselines without timing gates."
    dependsOn("jvmTestClasses")
    classpath = files(testCompilation.output.allOutputs, testCompilation.runtimeDependencyFiles)
    mainClass.set("com.worxbend.zephyr.quality.PerformanceProbeKt")
}
