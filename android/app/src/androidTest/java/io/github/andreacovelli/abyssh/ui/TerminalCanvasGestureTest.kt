package io.github.andreacovelli.abyssh.ui

import androidx.compose.animation.core.calculateTargetValue
import androidx.compose.animation.splineBasedDecay
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.andreacovelli.abyssh.R
import io.github.andreacovelli.abyssh.service.terminal.TerminalSnapshot
import io.github.andreacovelli.abyssh.ui.screens.terminal.TerminalZoomIndicator
import io.github.andreacovelli.abyssh.ui.terminal.TerminalCanvas
import io.github.andreacovelli.abyssh.ui.terminal.TerminalSelection
import io.github.andreacovelli.abyssh.ui.theme.AbyssTheme
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TerminalCanvasGestureTest {
    @get:Rule val compose = createComposeRule()

    private var cellWidth = 0
    private var cellHeight = 0
    private val linkTaps = mutableListOf<String?>()
    private val clicks = mutableListOf<Offset>()
    private val scrolls = mutableListOf<Int>()
    private val flingScrolls = mutableListOf<Int>()

    // Whether the terminal stops a fling at its first step, as it does with nothing left to scroll.
    private var refusesFlings = false
    private val selections = mutableListOf<TerminalSelection?>()

    private fun snapshot(appTracksMouse: Boolean, vararg rows: String): TerminalSnapshot {
        val cols = 40
        val text = rows.joinToString("") { it.padEnd(cols) }
        return TerminalSnapshot.fromCells(
            cols = cols,
            rows = rows.size,
            cursorX = 0,
            cursorY = rows.size - 1,
            cursorVisible = false,
            defaultBgArgb = 0xFF000000.toInt(),
            defaultFgArgb = 0xFFFFFFFF.toInt(),
            codepoints = IntArray(text.length) { text[it].code },
            fgArgb = IntArray(text.length) { 0xFFFFFFFF.toInt() },
            bgArgb = IntArray(text.length) { 0xFF000000.toInt() },
            flags = ByteArray(text.length),
            appTracksMouse = appTracksMouse,
        )
    }

    private fun show(snapshot: TerminalSnapshot) {
        compose.setContent {
            TerminalCanvas(
                snapshot = { snapshot },
                modifier = Modifier.size(360.dp, 200.dp).testTag("canvas"),
                onResize = { _, _, w, h, _, _ ->
                    cellWidth = w
                    cellHeight = h
                },
                onLinkTap = { _, _, url, noLink -> if (url == null) noLink() else linkTaps += url },
                onPrimaryClick = { _, x, y -> clicks += Offset(x, y) },
                onScroll = { delta, _, _, fling ->
                    if (fling == null) scrolls += delta else flingScrolls += delta
                    if (refusesFlings) fling?.cancel()
                },
                onSelectionChange = { selections += it },
            )
        }
        compose.waitUntil { cellWidth > 0 && cellHeight > 0 }
    }

    private fun cell(col: Int, row: Int) = Offset((col + 0.5f) * cellWidth, (row + 0.5f) * cellHeight)

    @Test
    fun tapOnUrlReportsTheLinkAndElsewhereClicks() {
        show(snapshot(appTracksMouse = false, "https://example.com/x", "plain text"))
        compose.onNodeWithTag("canvas").performTouchInput { click(cell(3, 0)) }
        compose.runOnIdle {
            assertEquals(listOf<String?>("https://example.com/x"), linkTaps)
            assertTrue(clicks.isEmpty())
        }

        // Wait out the double-tap window so this is a tap of its own.
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithTag("canvas").performTouchInput { click(cell(2, 1)) }
        compose.runOnIdle {
            assertEquals(1, linkTaps.size)
            assertEquals(1, clicks.size)
        }
    }

    @Test
    fun tapGoesToTheAppWhenItTracksTheMouse() {
        show(snapshot(appTracksMouse = true, "https://example.com/x"))
        compose.onNodeWithTag("canvas").performTouchInput { click(cell(3, 0)) }
        compose.runOnIdle {
            assertTrue(linkTaps.isEmpty())
            assertEquals(1, clicks.size)
        }
    }

    @Test
    fun doubleTapSelectsAWordAndTripleTapItsLine() {
        show(snapshot(appTracksMouse = false, "  git log --oneline", "next"))
        compose.onNodeWithTag("canvas").performTouchInput {
            click(cell(7, 0))
            advanceEventTime(100)
            click(cell(7, 0))
            advanceEventTime(100)
            click(cell(7, 0))
        }
        compose.runOnIdle {
            assertEquals(listOf(TerminalSelection(6, 8), TerminalSelection(2, 18)), selections)
            // Only the first tap clicks; the others select.
            assertEquals(1, clicks.size)
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun mouseWheelScrollsThreeRowsPerNotch() {
        show(snapshot(appTracksMouse = false, "a", "b", "c"))
        compose.onNodeWithTag("canvas").performMouseInput {
            moveTo(cell(1, 1))
            scroll(1f)
        }
        compose.waitUntil { scrolls.isNotEmpty() }
        assertEquals(3, kotlin.math.abs(scrolls.sum()))
    }

    @Test
    fun fastSwipeFlingsOnAndATouchStopsItWithoutClicking() {
        show(snapshot(appTracksMouse = false, "a", "b", "c"))
        compose.mainClock.autoAdvance = false
        compose.onNodeWithTag("canvas").performTouchInput {
            swipeDown(startY = top + 1f, endY = bottom - 1f, durationMillis = 60)
        }
        compose.mainClock.advanceTimeBy(150)
        assertTrue(scrolls.sum() < 0)
        assertTrue(flingScrolls.isNotEmpty())
        assertTrue(flingScrolls.all { it < 0 })

        compose.onNodeWithTag("canvas").performTouchInput { click(center) }
        compose.mainClock.advanceTimeBy(50)
        val stoppedAt = flingScrolls.size
        compose.mainClock.advanceTimeBy(2_000)
        assertEquals(stoppedAt, flingScrolls.size)
        assertTrue(clicks.isEmpty())
    }

    @Test
    fun aTapAfterTheTerminalStoppedTheFlingClicks() {
        refusesFlings = true
        show(snapshot(appTracksMouse = false, "a", "b", "c"))
        compose.mainClock.autoAdvance = false
        compose.onNodeWithTag("canvas").performTouchInput {
            swipeDown(startY = top + 1f, endY = bottom - 1f, durationMillis = 60)
        }
        compose.mainClock.advanceTimeBy(150)
        assertEquals(1, flingScrolls.size)

        compose.onNodeWithTag("canvas").performTouchInput { click(center) }
        compose.mainClock.advanceTimeBy(50)
        assertEquals(1, clicks.size)
        assertEquals(1, flingScrolls.size)
    }

    @Test
    fun aLiftSendsTheLastDraggedRowsWithoutWaitingForTheFrame() {
        show(snapshot(appTracksMouse = false, "a", "b", "c"))
        compose.mainClock.autoAdvance = false
        compose.onNodeWithTag("canvas").performTouchInput {
            down(Offset(centerX, top + 1f))
            // All in one frame, whose first request goes out at once and the rest at its end.
            repeat(4) { moveBy(Offset(0f, cellHeight.toFloat()), delayMillis = 1) }
            up()
        }
        assertEquals(-4, scrolls.sum())
    }

    @Test
    fun aTapAfterTheLastRowOfAFlingClicks() {
        show(snapshot(appTracksMouse = false, "a", "b", "c"))
        val pxPerMs = 2f
        val distance = splineBasedDecay<Float>(compose.density).calculateTargetValue(0f, pxPerMs * 1_000)
        val rows = (distance / cellHeight).toInt()
        compose.mainClock.autoAdvance = false
        compose.onNodeWithTag("canvas").performTouchInput {
            down(Offset(centerX, top + 1f))
            repeat(8) { moveBy(Offset(0f, pxPerMs * 16), delayMillis = 16) }
            up()
        }
        compose.mainClock.advanceTimeUntil(timeoutMillis = 5_000) { -flingScrolls.sum() >= rows }

        compose.onNodeWithTag("canvas").performTouchInput { click(center) }
        compose.mainClock.advanceTimeBy(50)
        assertEquals(1, clicks.size)
    }

    @Test
    fun aFlingStartsAtTheSpeedTheFingerHad() {
        show(snapshot(appTracksMouse = false, "a", "b", "c"))
        val pxPerMs = 2f
        compose.onNodeWithTag("canvas").performTouchInput {
            down(Offset(centerX, top + 1f))
            repeat(8) { moveBy(Offset(0f, pxPerMs * 16), delayMillis = 16) }
            // The lift repeats the last position a little later, as on a touchscreen.
            advanceEventTime(8)
            up()
        }
        compose.mainClock.advanceTimeBy(5_000)
        val distance = splineBasedDecay<Float>(compose.density).calculateTargetValue(0f, pxPerMs * 1_000)
        assertEquals(distance / cellHeight, -flingScrolls.sum().toFloat(), 1.5f)
    }

    @Test
    fun liftingAfterHoldingStillDoesNotFling() {
        show(snapshot(appTracksMouse = false, "a", "b", "c"))
        compose.onNodeWithTag("canvas").performTouchInput {
            down(Offset(centerX, top + 1f))
            moveBy(Offset(0f, height / 2f))
            advanceEventTime(300)
            up()
        }
        compose.mainClock.advanceTimeBy(2_000)
        assertTrue(scrolls.sum() < 0)
        assertTrue(flingScrolls.isEmpty())
    }

    @Test
    fun wobblingSwipeScrollsAllItsRows() {
        show(snapshot(appTracksMouse = false, "a", "b", "c"))
        val rows = 6
        compose.onNodeWithTag("canvas").performTouchInput {
            down(Offset(centerX, top + 1f))
            moveBy(Offset(0f, cellHeight.toFloat()))
            // Each move after the first goes further sideways than down, but the swipe as a
            // whole goes down.
            repeat((rows - 1) * 2) { step ->
                val sideways = if (step % 2 == 0) cellHeight * 0.8f else -cellHeight * 0.8f
                moveBy(Offset(sideways, cellHeight / 2f))
            }
            up()
        }
        compose.runOnIdle { assertEquals(-rows, scrolls.sum()) }
    }

    @Test
    fun sidewaysSwipeDoesNotScroll() {
        show(snapshot(appTracksMouse = false, "a", "b", "c"))
        compose.onNodeWithTag("canvas").performTouchInput {
            down(Offset(left + 1f, top + 1f))
            repeat(10) { moveBy(Offset(cellWidth * 2f, cellHeight / 4f)) }
            up()
        }
        compose.runOnIdle { assertTrue(scrolls.isEmpty()) }
    }

    @Test
    fun pinchShowsTheFontSizeUntilItHoldsStill() {
        val snapshot = snapshot(appTracksMouse = false, "a", "b", "c")
        var fontSize by mutableFloatStateOf(14f)
        var steps by mutableIntStateOf(0)
        compose.setContent {
            AbyssTheme {
                Box {
                    TerminalCanvas(
                        snapshot = { snapshot },
                        modifier = Modifier.size(360.dp, 200.dp).testTag("canvas"),
                        fontSizeSp = fontSize,
                        onResize = { _, _, w, h, _, _ ->
                            cellWidth = w
                            cellHeight = h
                        },
                        onFontSizeChange = {
                            fontSize = it
                            steps++
                        },
                    )
                    TerminalZoomIndicator(
                        text = stringResource(R.string.terminal_zoom_font_size, fontSize.roundToInt()),
                        changes = steps,
                    )
                }
            }
        }
        compose.waitUntil { cellWidth > 0 }
        compose.onNodeWithText("Font size", substring = true).assertDoesNotExist()

        compose.mainClock.autoAdvance = false
        compose.onNodeWithTag("canvas").performTouchInput {
            val apart = Offset(60f, 0f)
            pinch(center - apart, center - apart * 2f, center + apart, center + apart * 2f)
        }
        compose.mainClock.advanceTimeBy(300)
        assertTrue(fontSize > 14f)
        compose.onNodeWithText("Font size ${fontSize.roundToInt()}").assertExists()

        compose.mainClock.advanceTimeBy(2_000)
        compose.onNodeWithText("Font size", substring = true).assertDoesNotExist()
    }
}
