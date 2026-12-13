package com.worxbend.zephyr

import com.worxbend.zephyr.data.isValidHttpsUrl
import com.worxbend.zephyr.domain.isValidSdkmanVersion
import com.worxbend.zephyr.domain.javaProviderCode
import com.worxbend.zephyr.domain.jdkVendorKnowledge

internal fun releaseNotesUrl(
    candidate: String,
    targetVersion: String,
): String? {
    if (!isValidSdkmanVersion(targetVersion)) return null
    val url =
        when (candidate) {
            "java" -> {
                jdkVendorKnowledge(javaProviderCode(targetVersion))?.releaseNotesUrl
            }

            "gradle" -> {
                "https://docs.gradle.org/$targetVersion/release-notes.html"
            }

            "kotlin" -> {
                "https://github.com/JetBrains/kotlin/releases"
            }

            "maven" -> {
                "https://maven.apache.org/docs/history.html"
            }

            "scala" -> {
                "https://github.com/scala/scala/releases"
            }

            "groovy" -> {
                "https://groovy-lang.org/changelogs.html"
            }

            "sbt" -> {
                "https://github.com/sbt/sbt/releases"
            }

            else -> {
                null
            }
        }
    return url?.takeIf(::isValidHttpsUrl)
}
