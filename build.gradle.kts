import org.gradle.api.artifacts.component.ModuleComponentIdentifier

plugins {
    base
    // this is necessary to avoid the plugins to be loaded multiple times
    // in each subproject's classloader
    alias(libs.plugins.composeMultiplatform) apply false
    alias(libs.plugins.composeCompiler) apply false
    alias(libs.plugins.kotlinJvm) apply false
    alias(libs.plugins.kotlinMultiplatform) apply false
}

val architectureCheck by tasks.registering(Exec::class) {
    group = "verification"
    description = "Enforces common Kotlin package and platform dependency boundaries."
    workingDir(rootDir)
    commandLine("python3", "-B", "tools/architecture_check.py", "--root", rootDir.absolutePath)
}

fun registerPythonUnittestTask(
    name: String,
    taskDescription: String,
    testPattern: String,
    scratchPath: String,
) = tasks.register<Exec>(name) {
    group = "verification"
    description = taskDescription
    workingDir(rootDir)
    commandLine("python3", "-B", "-m", "unittest", "discover", "-s", "tools", "-p", testPattern, "-v")
    val scratch = layout.buildDirectory.dir(scratchPath)
    doFirst {
        environment(
            "TMPDIR",
            scratch
                .get()
                .asFile
                .apply { mkdirs() }
                .absolutePath,
        )
    }
}

val architectureCheckerTest =
    registerPythonUnittestTask(
        name = "architectureCheckerTest",
        taskDescription = "Runs hermetic regressions for the architecture boundary checker.",
        testPattern = "test_architecture_check.py",
        scratchPath = "architecture-tests/scratch",
    )

val siteBuilderTest =
    registerPythonUnittestTask(
        name = "siteBuilderTest",
        taskDescription = "Runs hermetic release metadata and site output safety regressions.",
        testPattern = "test_site_build.py",
        scratchPath = "site-builder-tests/scratch",
    )

val dependencyAuditTest =
    registerPythonUnittestTask(
        name = "dependencyAuditTest",
        taskDescription = "Checks dependency inventory parsing and fail-closed OSV response handling without network IO.",
        testPattern = "test_audit_dependencies.py",
        scratchPath = "dependency-audit-tests/scratch",
    )

// Role-based configurations: ktlintTool only declares the pinned CLI, ktlint only resolves it.
val ktlintTool = configurations.dependencyScope("ktlintTool")
val ktlint =
    configurations.resolvable("ktlint") {
        extendsFrom(ktlintTool.get())
        isTransitive = false
    }
dependencies.add(ktlintTool.name, "com.pinterest.ktlint:ktlint-cli:1.8.0:all")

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
