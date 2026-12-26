package io.github.andreacovelli.abyssh.service.terminal

import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxLayout
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

private const val FULL = "0000,7x2,0,0{3x2,0,0,1,3x2,4,0,2}"

class TmuxWindowPanesTest {
    // Two panes side by side, columns 0-2 and 4-6, with 10x20 pixel cells.
    private val layout = TmuxLayout.parse(FULL)!!

    @Test
    fun `a press picks the pane under it and a drag stays with it`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val selected = mutableListOf<Int>()
        val panes = TmuxWindowPanes(
            scope = backgroundScope,
            dispatcher = dispatcher,
            state = MutableStateFlow(SessionState()),
            newEmulator = { _, state, onPublished ->
                TerminalEmulator(GhosttyBridge(), backgroundScope, dispatcher, state, {}, {}, { 0 }, onPublished)
            },
            sendKeys = { _, _ -> },
            selectPane = { selected += it },
        )
        panes.showLayout(layout, activePane = 1, runId = "run", pids = emptyMap())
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
            newEmulator = { _, state, onPublished ->
                TerminalEmulator(GhosttyBridge(), backgroundScope, dispatcher, state, {}, {}, { 0 }, onPublished)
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
    fun `a pane's program is told by its session and process, also under a zoomed pane`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val panes = TmuxWindowPanes(
            scope = backgroundScope,
            dispatcher = dispatcher,
            state = MutableStateFlow(SessionState()),
            newEmulator = { _, state, onPublished ->
                TerminalEmulator(GhosttyBridge(), backgroundScope, dispatcher, state, {}, {}, { 0 }, onPublished)
            },
            sendKeys = { _, _ -> },
            selectPane = {},
        )
        val layout = checkNotNull(TmuxLayout.parse("0000,7x2,0,0,1", FULL))
        panes.showLayout(layout, activePane = 1, runId = "run", pids = mapOf(1 to 101, 2 to 102))

        assertEquals(TerminalProgram("run", TmuxPaneProcess(2, 102)), panes.programIn(2))
    }

    @Test
    fun `progress and other updates without a bell don't ring the last one again`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val window = MutableStateFlow(SessionState())
        lateinit var pane: MutableStateFlow<SessionState>
        lateinit var publish: (Int) -> Unit
        val panes = TmuxWindowPanes(
            scope = backgroundScope,
            dispatcher = dispatcher,
            state = window,
            newEmulator = { _, state, onPublished ->
                pane = state
                publish = onPublished
                TerminalEmulator(GhosttyBridge(), backgroundScope, dispatcher, state, {}, {}, { 0 }, onPublished)
            },
            sendKeys = { _, _ -> },
            selectPane = {},
            snapshotIntervalMs = { 0 },
        )
        panes.showLayout(TmuxLayout.parse("0000,3x2,0,0,1")!!, activePane = 1, runId = "run", pids = emptyMap())

        pane.value = SessionState(snapshot = textSnapshot("$ ", cols = 3), bellCount = 1)
        publish(1)
        assertEquals(1, window.value.bellCount)

        pane.value = pane.value.copy(progress = TerminalProgress(TerminalProgress.SET, 40))
        publish(0)
        assertEquals(0, window.value.bellCount)
        assertEquals(40, window.value.progress?.percent)
    }

    @Test
    fun `a zoomed pane covers the others without closing them`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val created = mutableListOf<Int>()
        val panes = TmuxWindowPanes(
            scope = backgroundScope,
            dispatcher = dispatcher,
            state = MutableStateFlow(SessionState()),
            newEmulator = { paneId, state, onPublished ->
                created += paneId
                TerminalEmulator(GhosttyBridge(), backgroundScope, dispatcher, state, {}, {}, { 0 }, onPublished)
            },
            sendKeys = { _, _ -> },
            selectPane = {},
        )
        panes.showLayout(layout, activePane = 1, runId = "run", pids = emptyMap())
        panes.showLayout(TmuxLayout.parse("0000,7x2,0,0,1", FULL)!!, activePane = 1, runId = "run", pids = emptyMap())
        panes.showLayout(layout, activePane = 1, runId = "run", pids = emptyMap())
        assertEquals(listOf(1, 2), created)

        panes.showLayout(TmuxLayout.parse("0000,7x2,0,0,1")!!, activePane = 1, runId = "run", pids = emptyMap())
        panes.showLayout(layout, activePane = 1, runId = "run", pids = emptyMap())
        assertEquals(listOf(1, 2, 2), created)
    }
}
