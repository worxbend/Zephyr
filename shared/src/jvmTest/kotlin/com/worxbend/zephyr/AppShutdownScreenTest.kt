package com.worxbend.zephyr

import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import com.worxbend.zephyr.settings.TextScale
import com.worxbend.zephyr.settings.UiDensity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class AppShutdownScreenTest {
    @Test
    fun busyShutdownCannotBeMistakenForAcknowledgedExit() =
        runDesktopComposeUiTest {
            setContent { AppShutdownScreen(null, {}, {}) }
            val heading = SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)
            onNodeWithText("Closing Zephyr…").assertExists().assert(heading)
            onNodeWithText("Retry shutdown").assertDoesNotExist()
            onNodeWithText("Exit without confirmation").assertDoesNotExist()
        }

    @Test
    fun failedShutdownRequiresExplicitRetryOrUnconfirmedExit() =
        runDesktopComposeUiTest {
            var retries = 0
            var exits = 0
            setContent { AppShutdownScreen("Settings have not been durably saved.", { retries++ }, { exits++ }) }
            val heading = SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)
            onNodeWithText("Shutdown needs attention").assertExists().assert(heading)
            onNodeWithText("Settings have not been durably saved.").assertExists()
            onNodeWithText("Retry shutdown").performClick()
            runOnIdle {
                assertEquals(1, retries)
                assertEquals(0, exits)
            }
            onNodeWithText("Exit without confirmation").performClick()
            runOnIdle { assertEquals(1, exits) }
        }

    @Test
    fun shutdownScreenRespectsThemeAndReducedMotionSettings() =
        runDesktopComposeUiTest(width = 640, height = 400) {
            setContent {
                AppShutdownScreen(
                    failure = null,
                    onRetry = {},
                    onExitWithoutAcknowledgement = {},
                    darkTheme = true,
                    density = UiDensity.Comfortable,
                    textScale = TextScale.Percent150,
                    reducedMotion = true,
                )
            }
            onNodeWithText("Closing Zephyr…")
                .assertExists()
                .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
            onNodeWithContentDescription("In progress; reduced motion").assertExists()
            val pixels = onRoot().captureToImage().toPixelMap()
            val corner = pixels[4, 4]
            assertTrue(corner.luminance() < 0.2f, "Expected dark surface background, got $corner")
        }
}
