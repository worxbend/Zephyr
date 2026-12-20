import org.gradle.api.artifacts.component.ModuleComponentIdentifier

rootProject.name = "Zephyr"
enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

pluginManagement {
    repositories {
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        mavenCentral()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

include(":desktopApp")
include(":shared")

val settingsBuildscriptInventory =
    buildscript.configurations
        .filter { it.isCanBeResolved && it.name == "classpath" }
        .flatMap { configuration ->
            configuration.incoming.resolutionResult.allComponents.mapNotNull { component ->
                val id = component.id as? ModuleComponentIdentifier
                id?.let { "${it.group}\t${it.module}\t${it.version}\tsettings:${configuration.name}" }
            }
        }.sorted()

gradle.rootProject {
    extra["settingsBuildscriptInventory"] = settingsBuildscriptInventory
}
