package io.github.andreacovelli.abyssh.service.terminal

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** What the native terminal says a scroll did, which decides whether a fling goes on. */
@RunWith(AndroidJUnit4::class)
class NativeScrollTest {
    private val bridge = GhosttyBridge()
    private var handle = 0L

    @Before
    fun createTerminal() {
        handle = bridge.nativeCreate(COLUMNS, ROWS, SCROLLBACK_BYTES)
        write((1..LINES).joinToString(separator = "\r\n") { "line $it" })
    }

    @After
    fun destroyTerminal() {
        bridge.nativeDestroy(handle)
    }

    @Test
    fun theScrollbackRefusesToScrollPastItsEnds() {
        assertEquals(ScrollResult.REFUSED, fling(1))
        assertEquals(ScrollResult.SCROLLED, fling(-1))
        // The last step before the top is shorter than asked, but still scrolls.
        assertEquals(ScrollResult.REACHED_END, fling(-LINES))
        assertEquals(LINES - ROWS, bridge.nativeViewportRowsAboveBottom(handle))
        assertEquals(ScrollResult.REFUSED, fling(-1))
        assertEquals(ScrollResult.SCROLLED, fling(1))
        assertEquals(ScrollResult.REACHED_END, fling(LINES))
        assertEquals(0, bridge.nativeViewportRowsAboveBottom(handle))
    }

    @Test
    fun rowsShortOfAWheelEventKeepTheFlingGoing() {
        write("\u001b[?1000h\u001b[?1006h")
        assertEquals(ScrollResult.PENDING, finger(1))
        assertEquals(ScrollResult.PENDING, fling(1))
        assertEquals(ScrollResult.SCROLLED, fling(1))
    }

    @Test
    fun aProgramThatTakesNoScrollingRefusesTheFling() {
        write("\u001b[?1049h\u001b[?1007l")
        assertEquals(ScrollResult.REFUSED, finger(1))
        assertEquals(ScrollResult.REFUSED, fling(1))
    }

    @Test
    fun aProgramRefusesTheFlingOnceItsTimeIsUp() {
        write("\u001b[?1049h\u001b[?1007h")
        assertEquals(ScrollResult.SCROLLED, finger(1))
        assertEquals(ScrollResult.SCROLLED, fling(1))
        Thread.sleep(FLING_WINDOW_MS + 100)
        assertEquals(ScrollResult.REFUSED, fling(1))
    }

    private fun write(output: String) = bridge.nativeWriteRemote(handle, output.toByteArray(Charsets.UTF_8))

    private fun finger(rows: Int) = bridge.nativeScroll(handle, rows, 0f, 0f, momentum = false)

    private fun fling(rows: Int) = bridge.nativeScroll(handle, rows, 0f, 0f, momentum = true)

    private companion object {
        const val COLUMNS = 20
        const val ROWS = 5
        const val LINES = 40
        const val SCROLLBACK_BYTES = 1024 * 1024

        // window_ms in scroll_momentum.zig.
        const val FLING_WINDOW_MS = 1_000L
    }
}
