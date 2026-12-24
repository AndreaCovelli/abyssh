package io.github.andreacovelli.abyssh.service.terminal

import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxControlCommands
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxControlEvent
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxPaneResize
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxPaneSize
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxPaneState
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxWindowLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TmuxWindowBindingsTest {
    private val sink = FakeSink()
    private val tabs = FakeTabs()
    private var attached = true
    private val bindings = TmuxWindowBindings(sink, tabs, attached = { attached }, onThread = { it() })

    @Test
    fun attachingCapturesOnlyTheShownTab() {
        val first = FakeView()
        bindings.attach(first, windowId = null, shown = true)

        answerWindows(window(1, active = true, pane = 1), window(2, active = false, pane = 2))

        assertEquals(listOf(1), first.windows)
        assertEquals(listOf(2 to false), tabs.opened)
        assertEquals(listOf(1), sink.captured())
    }

    @Test
    fun aTabNothingHasShownKeepsItsPanesPausedUntilShown() {
        bindings.attach(FakeView(), windowId = null, shown = true)
        answerWindows(window(1, active = true, pane = 1), window(2, active = false, pane = 2))
        sink.clear()
        val hidden = FakeView()

        bindings.attach(hidden, windowId = 2, shown = false)

        assertEquals(listOf(TmuxControlCommands.pausePane(2)), sink.sent)
        sink.clear()

        bindings.show(hidden)

        assertEquals(TmuxControlCommands.continuePane(2), sink.sent.first())
        assertEquals(listOf(2), sink.captured())
    }

    @Test
    fun tmuxPausingAHiddenTabsPaneLeavesItPaused() {
        val hidden = FakeView()
        bindings.attach(hidden, windowId = 1, shown = false)
        answerWindows(window(1, active = true, pane = 1))
        sink.clear()

        bindings.paused(1)

        assertTrue(sink.sent.isEmpty())
    }

    @Test
    fun aCaptureFillsThePaneAndDropsTheOutputBeforeIt() {
        val view = shownWindow()

        bindings.output(1, byteArrayOf(1))
        answerCapture(1, TmuxPaneSize(80, 24))
        bindings.output(1, byteArrayOf(2))

        assertEquals(listOf(1 to TmuxPaneSize(80, 24)), view.panes)
        assertEquals(listOf(2.toByte()), view.output.map { it.single() })
    }

    @Test
    fun aResizeCapturesAgainAndDropsTheStaleCapture() {
        val view = shownWindow()

        bindings.layoutChanged(1, layout(pane = 1, cols = 80, rows = 12))
        answerCapture(1, TmuxPaneSize(80, 24))
        answerCapture(1, TmuxPaneSize(80, 12))

        assertEquals(listOf(1 to TmuxPaneSize(80, 12)), view.panes)
    }

    @Test
    fun aHeightChangeCapturesOnlyTheScreensAndKeepsTheHistory() {
        val view = shownWindow()
        answerCapture(1, TmuxPaneSize(80, 24))
        sink.clear()

        bindings.layoutChanged(1, layout(pane = 1, cols = 80, rows = 12))

        assertEquals(TmuxControlCommands.captureResizedPane(1, TmuxPaneResize.checkedRows(24, 12)), sink.sent)
        answerCapture(1, TmuxPaneSize(80, 12))

        assertEquals(listOf(1 to TmuxPaneSize(80, 24)), view.panes)
        assertEquals(listOf(1 to TmuxPaneSize(80, 12)), view.resized)
    }

    @Test
    fun aHistoryTheTerminalCannotKeepIsCapturedInFull() {
        val view = shownWindow()
        answerCapture(1, TmuxPaneSize(80, 24))
        view.keepsHistory = false
        bindings.layoutChanged(1, layout(pane = 1, cols = 80, rows = 12))
        answerCapture(1, TmuxPaneSize(80, 12))
        sink.clear()

        view.mismatch?.invoke()

        assertEquals(TmuxControlCommands.capturePane(1), sink.sent)
    }

    @Test
    fun aWidthChangeCapturesInFull() {
        shownWindow()
        answerCapture(1, TmuxPaneSize(80, 24))
        sink.clear()

        bindings.layoutChanged(1, layout(pane = 1, cols = 60, rows = 24))

        assertEquals(TmuxControlCommands.capturePane(1), sink.sent)
    }

    @Test
    fun aHeightChangeBeforeTheFirstCaptureLandsCapturesInFull() {
        shownWindow()
        sink.clear()

        bindings.layoutChanged(1, layout(pane = 1, cols = 80, rows = 12))

        assertEquals(TmuxControlCommands.capturePane(1), sink.sent)
    }

    @Test
    fun anUnchangedLayoutCapturesNothing() {
        shownWindow()
        answerCapture(1, TmuxPaneSize(80, 24))
        sink.clear()

        bindings.layoutChanged(1, layout(pane = 1, cols = 80, rows = 24))

        assertTrue(sink.sent.isEmpty())
    }

    @Test
    fun aQuietTabPausesItsPanesAndCapturesThemWhenShownAgain() {
        val view = shownWindow()
        answerCapture(1, TmuxPaneSize(80, 24))
        sink.clear()

        bindings.setQuiet(view, true)

        assertEquals(listOf(TmuxControlCommands.pausePane(1)), sink.sent)
        sink.clear()

        bindings.setQuiet(view, false)

        assertEquals(TmuxControlCommands.continuePane(1), sink.sent.first())
        assertEquals(listOf(1), sink.captured())
    }

    @Test
    fun tmuxPausingAPaneContinuesAndCapturesItAgain() {
        shownWindow()
        answerCapture(1, TmuxPaneSize(80, 24))
        sink.clear()

        bindings.paused(1)

        assertEquals(TmuxControlCommands.continuePane(1), sink.sent.first())
        assertEquals(listOf(1), sink.captured())
    }

    @Test
    fun detachingResumesThePanesTheTabPaused() {
        val hidden = FakeView()
        bindings.attach(hidden, windowId = 1, shown = false)
        answerWindows(window(1, active = true, pane = 1))
        sink.clear()

        bindings.detach(hidden)

        assertEquals(listOf(TmuxControlCommands.continuePane(1)), sink.sent)
    }

    @Test
    fun aWindowThatIsGoneClosesItsTab() {
        val first = FakeView()
        val second = FakeView()
        bindings.attach(first, windowId = 1, shown = true)
        bindings.attach(second, windowId = 2, shown = true)

        answerWindows(window(1, active = true, pane = 1))

        assertEquals(listOf(second), tabs.closed)
    }

    @Test
    fun nothingIsSentBeforeTmuxAttaches() {
        attached = false

        bindings.attach(FakeView(), windowId = 1, shown = true)

        assertTrue(sink.sent.isEmpty())
    }

    @Test
    fun afterAReconnectEveryPaneIsCapturedAgain() {
        shownWindow()
        answerCapture(1, TmuxPaneSize(80, 24))
        sink.clear()

        bindings.forgetPanes()
        bindings.listWindows()
        answerWindows(window(1, active = true, pane = 1))

        assertEquals(listOf(1), sink.captured())
    }

    @Test
    fun focusingATabSelectsItsWindow() {
        val view = shownWindow()
        sink.clear()

        bindings.focus(view)

        assertEquals(listOf(TmuxControlCommands.selectWindow(1)), sink.sent)
    }

    @Test
    fun aWindowThisClientCreatedOpensSelected() {
        bindings.attach(FakeView(), windowId = 1, shown = true)

        bindings.created(2)
        bindings.listWindows()
        answerWindows(window(1, active = true, pane = 1), window(2, active = false, pane = 2))

        assertEquals(listOf(2 to true), tabs.opened)
    }

    @Test
    fun aTabIsLabelledWithItsWindowsNumberAndName() {
        val view = FakeView()
        bindings.attach(view, windowId = null, shown = true)

        answerWindows(window(1, active = true, pane = 1, index = 3, name = "build logs"))

        assertEquals(listOf("3:build logs"), view.labels)
    }

    @Test
    fun aRenamedWindowRelabelsItsTab() {
        val view = shownWindow()

        bindings.windowRenamed(1, "editor")
        bindings.windowRenamed(2, "unknown")

        assertEquals(listOf("1:zsh", "1:editor"), view.labels)
    }

    @Test
    fun tabsFollowTheWindowsNumbersOnlyWhenTheOrderChanges() {
        val first = FakeView()
        val second = FakeView()
        bindings.attach(first, windowId = 1, shown = true)
        bindings.attach(second, windowId = 2, shown = true)

        answerWindows(window(1, active = true, pane = 1, index = 5), window(2, active = false, pane = 2, index = 0))
        bindings.listWindows()
        answerWindows(window(1, active = true, pane = 1, index = 5), window(2, active = false, pane = 2, index = 0))

        assertEquals(listOf(listOf<TmuxPaneView>(second, first)), tabs.orders)
    }

    @Test
    fun tabsTakeTheirWindowsNumbersAndFollowARenumbering() {
        val first = FakeView()
        val second = FakeView()
        bindings.attach(first, windowId = null, shown = true)
        answerWindows(window(4, active = true, pane = 1, index = 4), window(1, active = false, pane = 2, index = 1))
        bindings.attach(second, windowId = 1, shown = false)

        bindings.listWindows()
        answerWindows(window(4, active = true, pane = 1, index = 2), window(1, active = false, pane = 2, index = 1))
        bindings.windowRenamed(4, "editor")

        assertEquals(listOf<Pair<TmuxPaneView, Int>>(first to 4, second to 1, first to 2), tabs.numbers)
    }

    @Test
    fun forgettingTheWindowsLetsTheTabsTakeWhatTmuxShowsNext() {
        val view = shownWindow()

        bindings.forgetWindows()
        bindings.listWindows()
        answerWindows(window(7, active = true, pane = 9))

        assertEquals(listOf(1, 7), view.windows)
        assertTrue(tabs.closed.isEmpty())
    }

    @Test
    fun outputDroppedWhileACaptureIsPendingStillTurnsTheCarryOver() {
        // shownWindow() leaves pane 1's capture on its way, so its output is dropped.
        val view = shownWindow()

        bindings.output(1, "\u001b[?1004l".toByteArray())

        assertTrue(view.output.isEmpty())
        assertEquals(listOf(1 to false), view.remembered)

        // The switch was seen in real output, so the capture on its way trusts the
        // carry-over and lands with the mode the program set.
        answerCapture(1, TmuxPaneSize(80, 24))

        assertEquals(listOf(1 to true), view.carried)
    }

    @Test
    fun outputDroppedForAPaneZoomedOutStillTurnsTheCarryOver() {
        val view = FakeView()
        bindings.attach(view, windowId = null, shown = true)
        answerWindows(window(1, active = true, pane = 1, layoutText = "0000,80x24,0,0{40x24,0,0,1,40x24,40,0,2}"))
        answerCapture(1, TmuxPaneSize(80, 24))
        answerCapture(2, TmuxPaneSize(80, 24))
        // The zoom hides pane 2, whose tab keeps owning it.
        bindings.layoutChanged(1, "0000,80x24,0,0,1")

        bindings.output(2, "\u001b[?1004h".toByteArray())

        assertTrue(view.output.isEmpty())
        assertEquals(listOf(2 to true), view.remembered)

        // The switch was seen in real output, so the pane's mode is known again and the
        // capture the unzoom starts trusts it, where a carry-over alone would not.
        bindings.layoutChanged(1, "0000,80x24,0,0{44x24,0,0,1,44x24,44,0,2}")
        answerCapture(1, TmuxPaneSize(44, 24))
        answerCapture(2, TmuxPaneSize(44, 24))

        assertEquals(listOf(1 to true, 2 to true), view.carried.takeLast(2))
    }

    @Test
    fun tmuxPausingAPaneZoomedOutClearsTheCarryOver() {
        val view = FakeView()
        bindings.attach(view, windowId = null, shown = true)
        answerWindows(window(1, active = true, pane = 1, layoutText = "0000,80x24,0,0{40x24,0,0,1,40x24,40,0,2}"))
        answerCapture(1, TmuxPaneSize(80, 24))
        answerCapture(2, TmuxPaneSize(80, 24))
        bindings.layoutChanged(1, "0000,80x24,0,0,1")

        // tmux pauses the zoomed-out pane, and what it sent while zoomed is dropped:
        // the pane's mode is no longer known, so no tab may carry it. No capture seeds
        // while no layout shows the pane.
        bindings.paused(2)
        sink.clear()

        bindings.layoutChanged(1, "0000,80x24,0,0{44x24,0,0,1,44x24,44,0,2}")
        answerCapture(1, TmuxPaneSize(44, 24))
        answerCapture(2, TmuxPaneSize(44, 24))

        assertEquals(listOf(1 to true, 2 to false), view.carried.takeLast(2))
    }

    @Test
    fun aPaneThatMovedWindowsLosesTheTabItLeftsTrust() {
        val first = FakeView()
        bindings.attach(first, windowId = null, shown = true)
        answerWindows(
            window(1, active = true, pane = 1, layoutText = "0000,80x24,0,0{40x24,0,0,1,40x24,40,0,2}"),
            window(2, active = false, pane = 3),
        )
        answerCapture(1, TmuxPaneSize(40, 24))
        answerCapture(2, TmuxPaneSize(40, 24))
        val second = FakeView()
        bindings.attach(second, windowId = 2, shown = true)
        answerCapture(3, TmuxPaneSize(80, 24))
        sink.clear()

        // break-pane moves pane 2 to window 2 — both windows report layouts — and
        // join-pane brings it back, at a size that captures it again. The tab it left
        // can't know its mode since the move.
        bindings.layoutChanged(1, "0000,80x24,0,0,1")
        bindings.layoutChanged(2, "0000,80x24,0,0{40x24,0,0,3,40x24,40,0,2}")
        answerCapture(2, TmuxPaneSize(40, 24))
        bindings.layoutChanged(1, "0000,80x24,0,0{44x24,0,0,1,44x24,44,0,2}")
        answerCapture(1, TmuxPaneSize(44, 24))
        answerCapture(2, TmuxPaneSize(44, 24))

        assertEquals(2 to false, first.carried.last())
    }

    @Test
    fun aTabNothingShowsParksItsPanesReporting() {
        val hidden = FakeView()
        bindings.attach(hidden, windowId = 1, shown = false)
        answerWindows(window(1, active = true, pane = 1))

        assertEquals(listOf(1 to false), hidden.parked)
    }

    /** A tab showing window 1, an 80x24 pane 1, whose capture is on its way. */
    private fun shownWindow(): FakeView {
        val view = FakeView()
        bindings.attach(view, windowId = 1, shown = true)
        answerWindows(window(1, active = true, pane = 1))
        return view
    }

    private fun answerWindows(vararg lines: String) {
        sink.answer(TmuxControlCommands.LIST_WINDOWS, listOf(reply(lines.toList())))
    }

    private fun answerCapture(paneId: Int, size: TmuxPaneSize) {
        sink.answer(
            TmuxControlCommands.capturePane(paneId).first(),
            listOf(reply(listOf(paneState(size))), reply(emptyList()), reply(emptyList()), reply(emptyList())),
        )
    }

    private fun window(
        id: Int,
        active: Boolean,
        pane: Int,
        cols: Int = 80,
        rows: Int = 24,
        index: Int = id,
        name: String = "zsh",
        layoutText: String? = null,
    ): String = "@$id $index ${if (active) 1 else 0} %$pane $cols $rows ${layoutText ?: layout(pane, cols, rows)} $name"

    private fun layout(pane: Int, cols: Int, rows: Int): String = "0000,${cols}x$rows,0,0,$pane"

    // A line of TmuxPaneState.FORMAT: the size, then modes that are off but for wrap.
    private fun paneState(size: TmuxPaneSize): String =
        "${size.cols} ${size.rows} 0 0 0 0 0 1 0 0 0 0 0 0 0 0 1 0 0 ${size.rows - 1} 0 0"

    private fun reply(lines: List<String>) = TmuxControlEvent.Reply(lines, failed = false)

    /** Keeps what was sent and answers each batch of commands when the test says so. */
    private class FakeSink : TmuxCommandSink {
        val sent = mutableListOf<String>()
        private val waiting = mutableListOf<Pair<List<String>, (List<TmuxControlEvent.Reply>) -> Unit>>()

        override fun send(command: String, onReply: (TmuxControlEvent.Reply) -> Unit) = sendAll(listOf(command)) {
            onReply(it.single())
        }

        override fun sendAll(commands: List<String>, onReplies: (List<TmuxControlEvent.Reply>) -> Unit) {
            sent += commands
            waiting += commands to onReplies
        }

        /** Answers the oldest batch that starts with [command]. */
        fun answer(command: String, replies: List<TmuxControlEvent.Reply>) {
            val index = waiting.indexOfFirst { it.first.first() == command }
            check(index >= 0) { "Nothing waits for $command" }
            waiting.removeAt(index).second(replies)
        }

        /** The panes whose capture was sent since the last [clear]. */
        fun captured(): List<Int> = sent.filter { it.startsWith("display-message -p -t %") }
            .map { it.removePrefix("display-message -p -t %").substringBefore(' ').toInt() }

        fun clear() = sent.clear()
    }

    private class FakeTabs : TmuxWindowTabs {
        val opened = mutableListOf<Pair<Int, Boolean>>()
        val closed = mutableListOf<TmuxPaneView>()

        override fun open(windowId: Int, select: Boolean) {
            opened += windowId to select
        }

        override fun close(view: TmuxPaneView) {
            closed += view
        }

        override fun select(view: TmuxPaneView) = Unit

        override fun order(views: List<TmuxPaneView>) {
            orders += listOf(views)
        }

        val orders = mutableListOf<List<TmuxPaneView>>()

        override fun number(view: TmuxPaneView, number: Int) {
            numbers += view to number
        }

        val numbers = mutableListOf<Pair<TmuxPaneView, Int>>()
    }

    private class FakeView : TmuxPaneView {
        val windows = mutableListOf<Int>()
        val panes = mutableListOf<Pair<Int, TmuxPaneSize>>()
        val carried = mutableListOf<Pair<Int, Boolean>>()
        val parked = mutableListOf<Pair<Int, Boolean>>()
        val resized = mutableListOf<Pair<Int, TmuxPaneSize>>()
        val output = mutableListOf<ByteArray>()
        val remembered = mutableListOf<Pair<Int, Boolean>>()

        private var bound: Int? = null

        override val windowId: Int?
            get() = bound

        // Whether the pane's terminal follows tmux on a resize, and the call it makes when it doesn't.
        var keepsHistory = true
        var mismatch: (() -> Unit)? = null

        override fun bindWindow(windowId: Int) {
            bound = windowId
            windows += windowId
        }

        override fun nameWindow(label: String) {
            labels += label
        }

        val labels = mutableListOf<String>()

        override fun showLayout(layout: TmuxWindowLayout, activePane: Int) = Unit

        override fun showPane(paneId: Int, size: TmuxPaneSize, seed: ByteArray, carryFocus: Boolean) {
            panes += paneId to size
            carried += paneId to carryFocus
        }

        override fun resizePane(
            paneId: Int,
            state: TmuxPaneState,
            historyTail: List<String>,
            normalScreen: List<String>,
            screen: List<String>,
            onMismatch: () -> Unit,
        ) {
            if (keepsHistory) resized += paneId to state.size else mismatch = onMismatch
        }

        override fun paneOutput(paneId: Int, data: ByteArray) {
            output += data
        }

        override fun rememberFocus(paneId: Int, reporting: Boolean) {
            remembered += paneId to reporting
        }

        override fun setFocusReporting(paneId: Int, on: Boolean) {
            parked += paneId to on
        }
    }
}
