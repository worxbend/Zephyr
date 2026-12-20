import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.file.Directory
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.testing.Test
import org.gradle.process.CommandLineArgumentProvider
import org.gradle.process.JavaForkOptions

plugins {
    base
    // this is necessary to avoid the plugins to be loaded multiple times
    // in each subproject's classloader
    alias(libs.plugins.composeMultiplatform) apply false
    alias(libs.plugins.composeCompiler) apply false
    alias(libs.plugins.kotlinJvm) apply false
    alias(libs.plugins.kotlinMultiplatform) apply false
}

/**
 * Points an isolated JVM's preference tree, temporary directory, and user home at task-owned scratch roots. The
 * roots are internal: their absolute location never affects results, so build-cache keys stay relocatable.
 */
class IsolatedJvmScratchArguments(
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

val ambientEnvironmentVariablesToStrip =
    listOf(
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
    )

fun <T> T.configureIsolatedJvmExecution(
    fixtureRoot: Provider<Directory>,
    preferencesRoot: Provider<Directory>,
    homeRoot: Provider<Directory>,
    strippedEnvVars: List<String>,
) where T : Task, T : JavaForkOptions {
    val envVarsToStrip = strippedEnvVars.toList()
    jvmArgumentProviders.add(IsolatedJvmScratchArguments(fixtureRoot, preferencesRoot, homeRoot))
    // Shell fixtures, preference stores, and no-follow filesystem tests need the same task-owned root.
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
        for (variable in envVarsToStrip) {
            environment.remove(variable)
        }
    }
}

fun Task.registerVerificationMarker(taskName: String) {
    val marker = project.layout.buildDirectory.file("reports/verification/$taskName.ok")
    outputs.file(marker).withPropertyName("verificationMarker")
    doLast {
        val file = marker.get().asFile
        file.parentFile.mkdirs()
        file.writeText("ok\n")
    }
}

subprojects {
    val strippedEnvVars = ambientEnvironmentVariablesToStrip.toList()
    // Tests and probes must never consult or mutate the developer's ambient preference tree, home, or SDKMAN_DIR.
    tasks.withType<Test>().configureEach {
        configureIsolatedJvmExecution(
            fixtureRoot = layout.buildDirectory.dir("test-fixtures/$name"),
            preferencesRoot = layout.buildDirectory.dir("test-preferences/$name"),
            homeRoot = layout.buildDirectory.dir("test-home/$name"),
            strippedEnvVars = strippedEnvVars,
        )
    }
    tasks.withType<JavaExec>().matching { it.name == "performanceProbe" }.configureEach {
        configureIsolatedJvmExecution(
            fixtureRoot = layout.buildDirectory.dir("tmp/$name/fixtures"),
            preferencesRoot = layout.buildDirectory.dir("tmp/$name/preferences"),
            homeRoot = layout.buildDirectory.dir("tmp/$name/home"),
            strippedEnvVars = strippedEnvVars,
        )
    }
}

val architectureCheck by tasks.registering(Exec::class) {
    group = "verification"
    description = "Enforces common Kotlin package and platform dependency boundaries."
    workingDir(rootDir)
    commandLine("python3", "-B", "tools/architecture_check.py", "--root", ".")
    inputs
        .file("tools/architecture_check.py")
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .withPropertyName("checkerScript")
    inputs
        .files(fileTree("shared/src/commonMain/kotlin") { include("**/*.kt") })
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .withPropertyName("commonMainSources")
    inputs
        .files(fileTree("shared/src/jvmMain/kotlin") { include("**/*.kt") })
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .withPropertyName("jvmMainSources")
    registerVerificationMarker(name)
}

fun registerPythonUnittestTask(
    name: String,
    taskDescription: String,
    testPattern: String,
    scratchPath: String,
    configureInputs: Exec.() -> Unit,
) = tasks.register<Exec>(name) {
    group = "verification"
    description = taskDescription
    workingDir(rootDir)
    commandLine("python3", "-B", "-m", "unittest", "discover", "-s", "tools", "-p", testPattern, "-v")
    configureInputs()
    registerVerificationMarker(name)
    val scratch = layout.buildDirectory.dir(scratchPath)
    val envVarsToStrip = ambientEnvironmentVariablesToStrip.toList()
    doFirst {
        val scratchDir = scratch.get().asFile
        scratchDir.deleteRecursively()
        scratchDir.mkdirs()
        environment("TMPDIR", scratchDir.absolutePath)
        for (variable in envVarsToStrip) {
            environment.remove(variable)
        }
    }
}

val architectureCheckerTest =
    registerPythonUnittestTask(
        name = "architectureCheckerTest",
        taskDescription = "Runs hermetic regressions for the architecture boundary checker.",
        testPattern = "test_architecture_check.py",
        scratchPath = "architecture-tests/scratch",
    ) {
        inputs
            .files("tools/architecture_check.py", "tools/test_architecture_check.py")
            .withPathSensitivity(PathSensitivity.RELATIVE)
            .withPropertyName("testSources")
    }

val siteBuilderTest =
    registerPythonUnittestTask(
        name = "siteBuilderTest",
        taskDescription = "Runs hermetic release metadata and site output safety regressions.",
        testPattern = "test_site_build.py",
        scratchPath = "site-builder-tests/scratch",
    ) {
        inputs
            .files("tools/build_site.py", "tools/test_site_build.py")
            .withPathSensitivity(PathSensitivity.RELATIVE)
            .withPropertyName("testSources")
        inputs
            .files(
                "site/release.json",
                "site/index.html",
                fileTree("site/assets"),
            ).withPathSensitivity(PathSensitivity.RELATIVE)
            .withPropertyName("siteSources")
        inputs
            .files(
                "packaging/linux/com.worxbend.zephyr.png",
                "Screenshot-1.png",
                "Screenshot-2.png",
                "Screenshot-3.png",
            ).withPathSensitivity(PathSensitivity.RELATIVE)
            .withPropertyName("siteAssets")
    }

val dependencyAuditTest =
    registerPythonUnittestTask(
        name = "dependencyAuditTest",
        taskDescription = "Checks dependency inventory parsing and fail-closed OSV response handling without network IO.",
        testPattern = "test_audit_dependencies.py",
        scratchPath = "dependency-audit-tests/scratch",
    ) {
        inputs
            .files("tools/audit_dependencies.py", "tools/test_audit_dependencies.py")
            .withPathSensitivity(PathSensitivity.RELATIVE)
            .withPropertyName("testSources")
    }

// Role-based configurations: ktlintTool only declares the pinned CLI, ktlint only resolves it.
val ktlintTool = configurations.dependencyScope("ktlintTool")
val ktlint =
    configurations.resolvable("ktlint") {
        extendsFrom(ktlintTool.get())
        isTransitive = false
    }
dependencies.add(ktlintTool.name, "com.pinterest.ktlint:ktlint-cli:${libs.versions.ktlint.get()}:all")

val ktlintTargetGlobs =
    listOf(
        "shared/src/**/*.kt",
        "desktopApp/src/**/*.kt",
        "*.gradle.kts",
        "shared/*.gradle.kts",
        "desktopApp/*.gradle.kts",
    )

val kotlinFormatCheck by tasks.registering(JavaExec::class) {
    group = "verification"
    description = "Checks all Kotlin sources and build scripts with pinned, Compose-aware ktlint."
    classpath = files(ktlint)
    mainClass.set("com.pinterest.ktlint.Main")
    workingDir(rootDir)
    args(listOf("--reporter=plain") + ktlintTargetGlobs)
    inputs
        .file(".editorconfig")
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .withPropertyName("editorconfig")
    inputs
        .files(fileTree("shared/src") { include("**/*.kt") })
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .withPropertyName("sharedSources")
    inputs
        .files(fileTree("desktopApp/src") { include("**/*.kt") })
        .withPathSensitivity(PathSensitivity.RELATIVE)
        .withPropertyName("desktopAppSources")
    inputs
        .files(
            fileTree(layout.projectDirectory) {
                include("*.gradle.kts", "shared/*.gradle.kts", "desktopApp/*.gradle.kts")
                exclude(
                    ".git/**",
                    ".gradle/**",
                    "build/**",
                    "shared/build/**",
                    "desktopApp/build/**",
                    "shared/src/**",
                    "desktopApp/src/**",
                )
            },
        ).withPathSensitivity(PathSensitivity.RELATIVE)
        .withPropertyName("gradleScripts")
    registerVerificationMarker(name)
}

val kotlinFormat by tasks.registering(JavaExec::class) {
    group = "formatting"
    description = "Formats Kotlin sources and build scripts; review this separately from behavioral changes."
    classpath = files(ktlint)
    mainClass.set("com.pinterest.ktlint.Main")
    workingDir(rootDir)
    args(listOf("--format") + ktlintTargetGlobs)
}

val dependencyInventory by tasks.registering {
    group = "verification"
    description = "Exports resolved runtime, test, tooling, and build-plugin coordinates for advisory review."
    notCompatibleWithConfigurationCache("Resolves the selected configuration graphs at execution time.")
    val report = layout.buildDirectory.file("reports/dependencies/inventory.tsv")
    outputs.file(report)
    outputs.upToDateWhen { false }
    doLast {
        val rows = sortedSetOf<String>()
        val settingsRows =
            rootProject.extensions.extraProperties
                .takeIf { it.has("settingsBuildscriptInventory") }
                ?.get("settingsBuildscriptInventory") as? List<*>
        settingsRows?.forEach { entry ->
            if (entry is String) rows += entry
        }
        val names =
            setOf(
                "jvmCompileClasspath",
                "jvmRuntimeClasspath",
                "jvmTestCompileClasspath",
                "jvmTestRuntimeClasspath",
                "compileClasspath",
                "runtimeClasspath",
                "testCompileClasspath",
                "testRuntimeClasspath",
                "jacocoAgent",
                "jacocoAnt",
                "ktlint",
                "kotlinCompilerClasspath",
                "kotlinBuildToolsApiClasspath",
                "kotlinKlibCommonizerClasspath",
            )
        allprojects.forEach { owner ->
            val selected =
                owner.configurations.filter { configuration ->
                    configuration.isCanBeResolved &&
                        (
                            configuration.name in names ||
                                configuration.name.startsWith("kotlinCompilerPluginClasspath")
                        )
                } + owner.buildscript.configurations.filter { it.isCanBeResolved && it.name == "classpath" }
            selected.forEach { configuration ->
                configuration.incoming.resolutionResult.allComponents.forEach { component ->
                    val id = component.id as? ModuleComponentIdentifier
                    if (id != null) rows += "${id.group}\t${id.module}\t${id.version}\t${owner.path}:${configuration.name}"
                }
            }
        }
        val destination = report.get().asFile
        destination.parentFile.mkdirs()
        destination.writeText(rows.joinToString("\n", postfix = "\n"))
        println("Dependency inventory: ${rows.size} coordinate/scope entries in $destination")
    }
}

tasks.named("check") {
    dependsOn(
        architectureCheck,
        architectureCheckerTest,
        siteBuilderTest,
        dependencyAuditTest,
        kotlinFormatCheck,
        ":shared:check",
        ":desktopApp:check",
    )
}
