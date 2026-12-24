package io.github.andreacovelli.abyssh.service.multiplexer.tmux

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TmuxPaneSeedTest {
    private val esc = "\u001b["

    @Test
    fun parsesTheDisplayFormat() {
        // Recorded from tmux 3.7c for a 40x5 pane running bash.
        val state = TmuxPaneState.parse("40 5 32 0 0 4294967295 4294967295 1 0 0 0 0 0 0 0 0 1 0 0 4 0 1 ")

        assertEquals(
            TmuxPaneState(size = TmuxPaneSize(40, 5), cursorX = 32, bracketedPaste = true),
            state,
        )
        assertNull(TmuxPaneState.parse("40 5"))
        assertEquals(23, TmuxPaneState.FORMAT.split(' ').size)
    }

    @Test
    fun readsMissingFieldsFromOlderTmuxAsOff() {
        val state = TmuxPaneState.parse("80 24 0 0 0 0 0 1 0 0 0 0  0 0 0 1 0 0 23 10  ")

        assertEquals(false, state?.mouseAll)
        assertEquals(false, state?.bracketedPaste)
        assertEquals(10, state?.historySize)
        assertNull(state?.focusReporting)
    }

    @Test
    fun readsFocusReportingFromThePrivateModes() {
        // Recorded from tmux 3.8a.
        fun focusReporting(modes: String) =
            TmuxPaneState.parse("80 24 0 0 0 0 0 1 0 0 0 0 0 0 0 0 1 0 0 23 0 0 $modes")?.focusReporting

        assertEquals(false, focusReporting("7,25"))
        assertEquals(true, focusReporting("7,25,1004"))
        assertEquals(true, focusReporting("7,25,1004,2004"))
    }

    @Test
    fun restoresFocusReportingInAFullCapture() {
        val state = TmuxPaneState(size = TmuxPaneSize(10, 2), focusReporting = true)

        val seed = String(TmuxPaneSeed.build(state, emptyList(), emptyList(), listOf("x")), Charsets.UTF_8)

        assertEquals("${esc}0m${esc}1;1Hx${esc}0m$esc?1004h${esc}1;1H", seed)
    }

    @Test
    fun redrawingSetsFocusReportingOnlyWhenTmuxTellsIt() {
        fun modes(focusReporting: Boolean?): List<String> {
            val state = TmuxPaneState(size = TmuxPaneSize(10, 2), focusReporting = focusReporting)
            val redraw = String(TmuxPaneSeed.redraw(state, emptyList(), listOf("x")), Charsets.UTF_8)
            return Regex("""\?1004[hl]""").findAll(redraw).map { it.value }.toList()
        }

        assertEquals(listOf("?1004l", "?1004h"), modes(focusReporting = true))
        assertEquals(listOf("?1004l"), modes(focusReporting = false))
        assertEquals(emptyList<String>(), modes(focusReporting = null))
    }

    @Test
    fun pushesHistoryIntoTheScrollbackThenDrawsTheScreen() {
        val state = TmuxPaneState(size = TmuxPaneSize(10, 3), cursorX = 2, cursorY = 1, historySize = 2)

        val seed =
            String(
                TmuxPaneSeed.build(state, listOf("old 1", "old 2"), emptyList(), listOf("a", "", "c")),
                Charsets.UTF_8,
            )

        assertEquals(
            "${esc}0mold 1\r\nold 2\r\n${esc}0m\n\n" +
                "${esc}0m${esc}1;1Ha${esc}3;1Hc${esc}0m" +
                "${esc}2;3H",
            seed,
        )
    }

    @Test
    fun redrawingClearsTheScreenAndTurnsOffModesThePaneDoesNotUse() {
        val state = TmuxPaneState(size = TmuxPaneSize(10, 2), cursorY = 1, mouseSgr = true)

        val redraw = String(TmuxPaneSeed.redraw(state, emptyList(), listOf("x")), Charsets.UTF_8)

        assertEquals(
            "${esc}0m${esc}H${esc}J" +
                "$esc?1l$esc?1000l$esc?1002l$esc?1003l$esc?1005l$esc?1006l$esc?2004l" +
                "$esc?7h${esc}4l$esc?25h\u001b>" +
                "${esc}0m${esc}1;1Hx${esc}0m$esc?1006h${esc}2;1H",
            redraw,
        )
    }

    @Test
    fun skipsTheHistoryCaptureWhenThePaneHasNone() {
        val state = TmuxPaneState(size = TmuxPaneSize(10, 2))

        val seed =
            String(TmuxPaneSeed.build(state, listOf("first screen line"), emptyList(), listOf("x")), Charsets.UTF_8)

        assertEquals("${esc}0m${esc}1;1Hx${esc}0m${esc}1;1H", seed)
    }

    @Test
    fun drawsTheNormalScreenBehindTheAlternateOneAndRestoresModes() {
        val state = TmuxPaneState(
            size = TmuxPaneSize(10, 4),
            cursorX = 0,
            cursorY = 3,
            alternateOn = true,
            alternateSavedX = 4,
            alternateSavedY = 1,
            cursorVisible = false,
            keypadCursor = true,
            mouseButton = true,
            mouseSgr = true,
            origin = true,
            scrollRegionUpper = 1,
            scrollRegionLower = 3,
            wrap = false,
        )

        val seed = String(TmuxPaneSeed.build(state, emptyList(), listOf("\$ vim"), listOf("~")), Charsets.UTF_8)

        assertEquals(
            "${esc}0m${esc}1;1H\$ vim${esc}0m${esc}2;5H$esc?1049h" +
                "${esc}0m${esc}1;1H~${esc}0m" +
                "${esc}2;4r$esc?1h$esc?6h$esc?1002h$esc?1006h$esc?7l${esc}3;1H$esc?25l",
            seed,
        )
    }
}
