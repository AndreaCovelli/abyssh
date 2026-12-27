package io.github.andreacovelli.abyssh.ui

import androidx.compose.animation.core.calculateTargetValue
import androidx.compose.animation.splineBasedDecay
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.andreacovelli.abyssh.service.terminal.TerminalSnapshot
import io.github.andreacovelli.abyssh.ui.screens.terminal.TerminalZoomFrame
import io.github.andreacovelli.abyssh.ui.screens.terminal.TerminalZoomState
import io.github.andreacovelli.abyssh.ui.theme.AbyssTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TerminalZoomTest {
    @get:Rule val compose = createComposeRule()

    private val zoom = TerminalZoomState()

    /** Zooms in, pans up fast, ends the touch with [end], and returns how far the view went on by itself. */
    private fun panOnAfter(end: TouchInjectionScope.() -> Unit): Float {
        zoom.toggle()
        val snapshot = TerminalSnapshot.fromCells(
            cols = 1,
            rows = 1,
            cursorX = 0,
            cursorY = 0,
            cursorVisible = false,
            defaultBgArgb = 0xFF000000.toInt(),
            defaultFgArgb = 0xFFFFFFFF.toInt(),
            codepoints = intArrayOf(' '.code),
            fgArgb = intArrayOf(0xFFFFFFFF.toInt()),
            bgArgb = intArrayOf(0xFF000000.toInt()),
            flags = ByteArray(1),
            appTracksMouse = false,
        )
        compose.setContent {
            AbyssTheme {
                Box(Modifier.size(300.dp, 600.dp).testTag("frame")) {
                    TerminalZoomFrame(zoom = zoom, snapshot = { snapshot }, onTap = {}) {}
                }
            }
        }
        compose.waitForIdle()
        assertTrue(zoom.scale > 1f)
        compose.mainClock.autoAdvance = false
        compose.onNodeWithTag("frame").performTouchInput {
            down(center)
            repeat(5) { moveBy(Offset(0f, -PAN_PX_PER_MS * 16), delayMillis = 16) }
            end()
        }
        val lifted = zoom.offset.y
        compose.mainClock.advanceTimeBy(2_000)
        return lifted - zoom.offset.y
    }

    @Test
    fun aPanFlingsOnAtTheSpeedTheFingerHad() {
        val panned = panOnAfter {
            // The lift repeats the last position a little later, as on a touchscreen.
            advanceEventTime(8)
            up()
        }
        val distance = splineBasedDecay<Float>(compose.density).calculateTargetValue(0f, PAN_PX_PER_MS * 1_000)
        assertEquals(distance, panned, distance * 0.05f)
    }

    @Test
    fun aPanTheSystemCancelsStopsThere() = assertEquals(0f, panOnAfter { cancel() }, 0f)

    private companion object {
        const val PAN_PX_PER_MS = 1f
    }
}
