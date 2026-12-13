package com.worxbend.zephyr.sdkman

import java.nio.file.Files
import java.nio.file.Path

internal fun sdkmanTestDirectory(prefix: String): Path =
    Files
        .createTempDirectory(
            Path.of(System.getenv("TMPDIR") ?: System.getenv("RUNNER_TEMP") ?: System.getProperty("java.io.tmpdir")),
            prefix,
        ).toRealPath()
