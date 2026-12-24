package io.github.andreacovelli.abyssh.service.terminal

import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxLayout
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxPaneSize
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxPaneState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class TmuxWindowPanesTest {
    // Two panes side by side, columns 0-2 and 4-6, with 10x20 pixel cells.
    private val layout = TmuxLayout.parse("0000,7x2,0,0{3x2,0,0,1,3x2,4,0,2}")!!

    @Test
    fun `a press picks the pane under it and a drag stays with it`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val selected = mutableListOf<Int>()
        val panes = TmuxWindowPanes(
            scope = backgroundScope,
            dispatcher = dispatcher,
            state = MutableStateFlow(SessionState()),
            newEmulator = { state, onPublished ->
                TerminalEmulator(GhosttyBridge(), backgroundScope, dispatcher, state, {}, { 0 }, onPublished)
            },
            sendKeys = { _, _ -> },
            selectPane = { selected += it },
        )
        panes.showLayout(layout, activePane = 1)
        panes.resize(TerminalGeometry(cols = 7, rows = 2, cellWidth = 10, cellHeight = 20))

        panes.pointer(55f, 5f, TerminalMouseAction.Press)
        panes.pointer(5f, 5f, TerminalMouseAction.Motion)
        panes.pointer(5f, 5f, TerminalMouseAction.Release)
        // Pane 2 is active now, so pressing it again selects nothing.
        panes.pointer(45f, 25f, TerminalMouseAction.Press)
        // A press on the border between the panes.
        panes.pointer(35f, 5f, TerminalMouseAction.Press)
        panes.pointer(5f, 5f, action = null)
        panes.pointer(5f, 5f, TerminalMouseAction.Press)

        assertEquals(listOf(2, 1), selected)
    }

    @Test
    fun `the window reports each time something starts showing it`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        var shown = 0
        val panes = TmuxWindowPanes(
            scope = backgroundScope,
            dispatcher = dispatcher,
            state = MutableStateFlow(SessionState()),
            newEmulator = { state, onPublished ->
                TerminalEmulator(GhosttyBridge(), backgroundScope, dispatcher, state, {}, { 0 }, onPublished)
            },
            sendKeys = { _, _ -> },
            selectPane = {},
            onShown = { shown++ },
        )

        panes.addViewer()
        panes.addViewer()
        panes.removeViewer()
        panes.removeViewer()
        panes.addViewer()

        assertEquals(2, shown)
    }

    @Test
    fun `a pane whose emulator never opened leaves the remembered focus alone`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val panes = TmuxWindowPanes(
            scope = backgroundScope,
            dispatcher = dispatcher,
            state = MutableStateFlow(SessionState()),
            newEmulator = { state, onPublished ->
                TerminalEmulator(GhosttyBridge(), backgroundScope, dispatcher, state, {}, { 0 }, onPublished)
            },
            sendKeys = { _, _ -> },
            selectPane = {},
        )
        // The JVM tests build no native handles, so every emulator here is unopened, as
        // a pane recreated by an unzoom is before its capture lands.
        panes.showLayout(layout, activePane = 1)
        panes.rememberFocus(2, reporting = true)

        panes.showLayout(TmuxLayout.parse("0000,3x2,0,0,1")!!, activePane = 1)

        assertEquals(true, panes.rememberedFocus[2])
    }

    @Test
    fun `a resize that cannot follow tmux leaves the remembered focus alone`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val panes = TmuxWindowPanes(
            scope = backgroundScope,
            dispatcher = dispatcher,
            state = MutableStateFlow(SessionState()),
            newEmulator = { state, onPublished ->
                TerminalEmulator(GhosttyBridge(), backgroundScope, dispatcher, state, {}, { 0 }, onPublished)
            },
            sendKeys = { _, _ -> },
            selectPane = {},
        )
        panes.showLayout(layout, activePane = 1)
        panes.rememberFocus(2, reporting = true)

        // The JVM emulators never open, so the resize always fails here — and a failed
        // resize must not consume the value the full capture's carry-over still needs.
        val followed = panes.resizePane(2, TmuxPaneState(TmuxPaneSize(3, 2)), emptyList(), emptyList(), emptyList())

        assertEquals(false, followed)
        assertEquals(true, panes.rememberedFocus[2])
    }
}
