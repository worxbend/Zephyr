package com.worxbend.zephyr.sdkman

import com.worxbend.zephyr.testScratchDirectory
import java.nio.file.Path

internal fun sdkmanTestDirectory(prefix: String): Path = testScratchDirectory(prefix)
