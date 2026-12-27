package io.github.andreacovelli.abyssh.service.terminal

import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxControlCommands
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxControlEvent
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxPaneResize
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxPaneSize
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TmuxWindowBindingsTest {
    private val sink = FakeTmuxSink()
    private val tabs = FakeTabs()
    private var attached = true
    private val bindings = TmuxWindowBindings(sink, tabs, attached = { attached }, onThread = { it() })

    @Test
    fun attachingCapturesOnlyTheShownTab() {
        val first = FakeTmuxView()
        bindings.attach(first, windowId = null, shown = true, pauseHiddenOutput = false)

        answerWindows(window(1, active = true, pane = 1), window(2, active = false, pane = 2))

        assertEquals(listOf(1), first.windows)
        assertEquals(listOf(2 to false), tabs.opened)
        assertEquals(listOf(1), sink.captured())
    }

    @Test
    fun aTabNothingHasShownKeepsItsPanesPausedUntilShown() {
        bindings.attach(FakeTmuxView(), windowId = null, shown = true, pauseHiddenOutput = false)
        answerWindows(window(1, active = true, pane = 1), window(2, active = false, pane = 2))
        sink.clear()
        val hidden = FakeTmuxView()

        bindings.attach(hidden, windowId = 2, shown = false, pauseHiddenOutput = true)

        assertEquals(listOf(TmuxControlCommands.pausePane(2)), sink.sent)
        sink.clear()

        bindings.show(hidden)

        assertEquals(TmuxControlCommands.continuePane(2), sink.sent.first())
        assertEquals(listOf(2), sink.captured())
    }

    @Test
    fun aTabNothingHasShownIsOnlyScannedUntilShownWhenHiddenOutputIsNotPaused() {
        val hidden = FakeTmuxView()
        bindings.attach(hidden, windowId = 1, shown = false, pauseHiddenOutput = false)
        answerWindows(window(1, active = true, pane = 1))
        bindings.output(1, byteArrayOf(1))

        assertEquals(emptyList<Int>(), sink.captured())
        assertTrue(sink.sent.none { it == TmuxControlCommands.pausePane(1) })
        assertEquals(listOf(1.toByte()), hidden.scanned.map { it.single() })

        bindings.show(hidden)
        assertEquals(listOf(1), sink.captured())
        answerCapture(1, TmuxPaneSize(80, 24))
        bindings.output(1, byteArrayOf(2))

        assertEquals(listOf(2.toByte()), hidden.output.map { it.single() })
    }

    @Test
    fun outputBeforeItsTabOpensIsScannedOnceItDoes() {
        bindings.attach(FakeTmuxView(), windowId = null, shown = true, pauseHiddenOutput = false)
        bindings.output(2, byteArrayOf(1))
        answerWindows(window(1, active = true, pane = 1), window(2, active = false, pane = 2))
        bindings.output(2, byteArrayOf(2))
        bindings.output(3, byteArrayOf(3))
        val opened = FakeTmuxView()

        bindings.attach(opened, windowId = 2, shown = false, pauseHiddenOutput = false)
        bindings.output(2, byteArrayOf(4))

        assertEquals(listOf(listOf<Byte>(1, 2), listOf<Byte>(4)), opened.scanned.map { it.toList() })
    }

    @Test
    fun outputEitherSideOfAPauseBeforeItsTabOpensIsScannedApart() {
        bindings.attach(FakeTmuxView(), windowId = null, shown = true, pauseHiddenOutput = false)
        bindings.output(2, byteArrayOf(1))
        bindings.paused(2)
        bindings.paused(2)
        bindings.output(2, byteArrayOf(2))
        answerWindows(window(1, active = true, pane = 1), window(2, active = false, pane = 2))
        val opened = FakeTmuxView()

        bindings.attach(opened, windowId = 2, shown = false, pauseHiddenOutput = false)

        assertEquals(listOf("scan 2 [1]", "skip 2", "scan 2 [2]"), opened.scans)
    }

    @Test
    fun outputBeforeItsTabOpensKeepsOnlyItsEnd() {
        bindings.attach(FakeTmuxView(), windowId = null, shown = true, pauseHiddenOutput = false)
        bindings.output(2, byteArrayOf(1, 2))
        bindings.paused(2)
        bindings.output(2, ByteArray(64 * 1024 - 1))
        answerWindows(window(1, active = true, pane = 1), window(2, active = false, pane = 2))
        val opened = FakeTmuxView()

        bindings.attach(opened, windowId = 2, shown = false, pauseHiddenOutput = false)

        assertEquals(listOf(1, 64 * 1024 - 1), opened.scanned.map { it.size })
        assertEquals(2.toByte(), opened.scanned.first().single())
    }

    @Test
    fun aPaneAZoomedOneCoversIsOnlyScannedAndCapturedAgainAfterwards() {
        val split = "0000,80x24,0,0{40x24,0,0,1,39x24,41,0,2}"
        val view = shownWindow()
        changeLayout(1, split)
        answerWindows(window(1, active = true, pane = 1, layout = split, pids = "%1=101/%2=102/"))
        answerCapture(2, TmuxPaneSize(39, 24))
        changeLayout(1, layout(pane = 1, cols = 80, rows = 24), split)
        sink.clear()

        bindings.output(2, byteArrayOf(1))
        bindings.paused(2)

        assertEquals(listOf(1.toByte()), view.scanned.map { it.single() })
        assertTrue(bindings.has(view, 2))
        assertEquals(listOf(TmuxControlCommands.continuePane(2)), sink.sent)
        assertEquals(listOf(2), view.skipped)

        bindings.setQuiet(view, quiet = true, pauseHiddenOutput = true)
        assertTrue(TmuxControlCommands.pausePane(2) in sink.sent)
        bindings.setQuiet(view, quiet = false, pauseHiddenOutput = true)
        assertTrue(2 !in sink.captured())

        changeLayout(1, split)
        assertTrue(2 in sink.captured())
    }

    @Test
    fun aPaneTmuxPausesContinuesWithoutACaptureUntilItsTabIsShown() {
        val hidden = FakeTmuxView()
        bindings.attach(hidden, windowId = 1, shown = false, pauseHiddenOutput = false)
        answerWindows(window(1, active = true, pane = 1))
        sink.clear()

        bindings.paused(1)

        assertEquals(listOf(TmuxControlCommands.continuePane(1)), sink.sent)
        assertEquals(listOf(1), hidden.skipped)
    }

    @Test
    fun outputIsSkippedWhileAPaneIsPausedAndAcrossAReconnect() {
        val view = shownWindow()
        answerCapture(1, TmuxPaneSize(80, 24))

        bindings.setQuiet(view, quiet = true, pauseHiddenOutput = true)
        assertTrue(view.skipped.isEmpty())
        bindings.setQuiet(view, quiet = false, pauseHiddenOutput = true)
        assertEquals(listOf(1), view.skipped)

        bindings.forgetPanes()
        assertEquals(listOf(1, 1), view.skipped)
    }

    @Test
    fun aTabAttachedRightAfterAReconnectWaitsForTheNewWindowList() {
        shownWindow()
        bindings.forgetPanes()
        val late = FakeTmuxView()

        bindings.attach(late, windowId = 2, shown = true, pauseHiddenOutput = false)
        assertTrue(late.layouts.isEmpty())
        val again = FakeTmuxView()
        bindings.attach(again, windowId = 1, shown = true, pauseHiddenOutput = false)
        assertTrue(again.layouts.isEmpty())

        answerWindows(window(1, active = true, pane = 1), window(2, active = false, pane = 2))
        assertEquals(1, late.layouts.size)
        assertEquals(1, again.layouts.size)
    }

    @Test
    fun aWindowListAskedForBeforeTmuxSwitchedSessionsLaysNothingOut() {
        val view = shownWindow()
        bindings.listWindows()
        bindings.forgetPanes()
        bindings.listWindows()
        view.layouts.clear()

        answerWindows(window(1, active = true, pane = 1))
        assertTrue(view.layouts.isEmpty())

        answerWindows(window(1, active = true, pane = 1))
        assertEquals(1, view.layouts.size)
    }

    @Test
    fun tmuxPausingAHiddenTabsPaneLeavesItPaused() {
        val hidden = FakeTmuxView()
        bindings.attach(hidden, windowId = 1, shown = false, pauseHiddenOutput = true)
        answerWindows(window(1, active = true, pane = 1))
        sink.clear()

        bindings.paused(1)

        assertTrue(sink.sent.isEmpty())
    }

    @Test
    fun aCaptureFillsThePaneAndTheOutputBeforeItIsOnlyScanned() {
        val view = shownWindow()

        bindings.output(1, byteArrayOf(1))
        answerCapture(1, TmuxPaneSize(80, 24))
        bindings.output(1, byteArrayOf(2))

        assertEquals(listOf(1 to TmuxPaneSize(80, 24)), view.panes)
        assertEquals(listOf(1.toByte()), view.scanned.map { it.single() })
        assertEquals(listOf(2.toByte()), view.output.map { it.single() })
    }

    @Test
    fun aResizeCapturesAgainAndDropsTheStaleCapture() {
        val view = shownWindow()

        changeLayout(1, layout(pane = 1, cols = 80, rows = 12))
        answerCapture(1, TmuxPaneSize(80, 24))
        answerCapture(1, TmuxPaneSize(80, 12))

        assertEquals(listOf(1 to TmuxPaneSize(80, 12)), view.panes)
    }

    @Test
    fun aHeightChangeCapturesOnlyTheScreensAndKeepsTheHistory() {
        val view = shownWindow()
        answerCapture(1, TmuxPaneSize(80, 24))
        sink.clear()

        changeLayout(1, layout(pane = 1, cols = 80, rows = 12))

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
        changeLayout(1, layout(pane = 1, cols = 80, rows = 12))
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

        changeLayout(1, layout(pane = 1, cols = 60, rows = 24))

        assertEquals(TmuxControlCommands.capturePane(1), sink.sent)
    }

    @Test
    fun aHeightChangeBeforeTheFirstCaptureLandsCapturesInFull() {
        shownWindow()
        sink.clear()

        changeLayout(1, layout(pane = 1, cols = 80, rows = 12))

        assertEquals(TmuxControlCommands.capturePane(1), sink.sent)
    }

    @Test
    fun anUnchangedLayoutCapturesNothing() {
        shownWindow()
        answerCapture(1, TmuxPaneSize(80, 24))
        sink.clear()

        changeLayout(1, layout(pane = 1, cols = 80, rows = 24))

        assertTrue(sink.sent.isEmpty())
    }

    @Test
    fun aQuietTabPausesItsPanesAndCapturesThemWhenShownAgain() {
        val view = shownWindow()
        answerCapture(1, TmuxPaneSize(80, 24))
        sink.clear()

        bindings.setQuiet(view, quiet = true, pauseHiddenOutput = true)

        assertEquals(listOf(TmuxControlCommands.pausePane(1)), sink.sent)
        sink.clear()

        bindings.setQuiet(view, quiet = false, pauseHiddenOutput = true)

        assertEquals(TmuxControlCommands.continuePane(1), sink.sent.first())
        assertEquals(listOf(1), sink.captured())
    }

    @Test
    fun aQuietTabPausesOnlyWhileTheUserWantsHiddenOutputPaused() {
        val view = shownWindow()
        answerCapture(1, TmuxPaneSize(80, 24))
        sink.clear()

        bindings.setQuiet(view, quiet = true, pauseHiddenOutput = false)

        assertTrue(sink.sent.isEmpty())
        assertTrue(bindings.allQuiet)

        bindings.setQuiet(view, quiet = true, pauseHiddenOutput = true)

        assertEquals(listOf(TmuxControlCommands.pausePane(1)), sink.sent)
        sink.clear()

        bindings.setQuiet(view, quiet = true, pauseHiddenOutput = false)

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
        val hidden = FakeTmuxView()
        bindings.attach(hidden, windowId = 1, shown = false, pauseHiddenOutput = true)
        answerWindows(window(1, active = true, pane = 1))
        sink.clear()

        bindings.detach(hidden)

        assertEquals(listOf(TmuxControlCommands.continuePane(1)), sink.sent)
    }

    @Test
    fun aWindowThatIsGoneClosesItsTab() {
        val first = FakeTmuxView()
        val second = FakeTmuxView()
        bindings.attach(first, windowId = 1, shown = true, pauseHiddenOutput = false)
        bindings.attach(second, windowId = 2, shown = true, pauseHiddenOutput = false)

        answerWindows(window(1, active = true, pane = 1))

        assertEquals(listOf(second), tabs.closed)
    }

    @Test
    fun nothingIsSentBeforeTmuxAttaches() {
        attached = false

        bindings.attach(FakeTmuxView(), windowId = 1, shown = true, pauseHiddenOutput = false)

        assertTrue(sink.sent.isEmpty())
    }

    @Test
    fun aLayoutChangeBeforeTmuxAttachesAgainIsLeftToTheListAfterIt() {
        val view = shownWindow()
        bindings.forgetPanes()
        attached = false
        sink.clear()
        view.calls.clear()

        changeLayout(1, layout(1, 80, 20))

        assertTrue(sink.sent.isEmpty())
        assertTrue(view.calls.isEmpty())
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
        bindings.attach(FakeTmuxView(), windowId = 1, shown = true, pauseHiddenOutput = false)

        bindings.created(2)
        bindings.listWindows()
        answerWindows(window(1, active = true, pane = 1), window(2, active = false, pane = 2))

        assertEquals(listOf(2 to true), tabs.opened)
    }

    @Test
    fun aTabIsLabelledWithItsWindowsNumberAndName() {
        val view = FakeTmuxView()
        bindings.attach(view, windowId = null, shown = true, pauseHiddenOutput = false)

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
        val first = FakeTmuxView()
        val second = FakeTmuxView()
        bindings.attach(first, windowId = 1, shown = true, pauseHiddenOutput = false)
        bindings.attach(second, windowId = 2, shown = true, pauseHiddenOutput = false)

        answerWindows(window(1, active = true, pane = 1, index = 5), window(2, active = false, pane = 2, index = 0))
        bindings.listWindows()
        answerWindows(window(1, active = true, pane = 1, index = 5), window(2, active = false, pane = 2, index = 0))

        assertEquals(listOf(listOf<TmuxPaneView>(second, first)), tabs.orders)
    }

    @Test
    fun tabsTakeTheirWindowsNumbersAndFollowARenumbering() {
        val first = FakeTmuxView()
        val second = FakeTmuxView()
        bindings.attach(first, windowId = null, shown = true, pauseHiddenOutput = false)
        answerWindows(window(4, active = true, pane = 1, index = 4), window(1, active = false, pane = 2, index = 1))
        bindings.attach(second, windowId = 1, shown = false, pauseHiddenOutput = true)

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
    fun aReportOnReturningToAPausedTabWaitsForItsCapture() {
        val view = shownWindow()
        answerCapture(1, TmuxPaneSize(80, 24))
        bindings.focusReports.report(view, focused = false)
        bindings.setQuiet(view, quiet = true, pauseHiddenOutput = true)
        view.calls.clear()

        bindings.setQuiet(view, quiet = false, pauseHiddenOutput = true)
        bindings.focusReports.report(view, focused = true)
        assertTrue(view.calls.isEmpty())
        answerCapture(1, TmuxPaneSize(80, 24), privateModes = "7,25,1004")

        assertEquals(listOf("showPane 1", "sendFocus true"), view.calls)
    }

    @Test
    fun aTmuxThatDoesNotTellTheModeHasTheOldTerminalDecide() {
        val view = shownWindow()
        answerCapture(1, TmuxPaneSize(80, 24))
        view.calls.clear()

        bindings.paused(1)
        bindings.focusReports.report(view, focused = true)
        answerCapture(1, TmuxPaneSize(80, 24), privateModes = "")

        assertEquals(listOf("sendFocus true", "showPane 1"), view.calls)
    }

    @Test
    fun aReportWhileDisconnectedWaitsForTheNextCapture() {
        val view = shownWindow()
        answerCapture(1, TmuxPaneSize(80, 24))
        view.calls.clear()

        attached = false
        bindings.focusReports.report(view, focused = true)
        assertTrue(view.calls.isEmpty())
        bindings.forgetPanes()
        attached = true
        bindings.listWindows()
        answerWindows(window(1, active = true, pane = 1))
        answerCapture(1, TmuxPaneSize(80, 24))

        assertEquals(listOf("showPane 1", "sendFocus true"), view.calls)
    }

    @Test
    fun switchingTabsLeavesTheReportsToTmuxWithFocusEventsOn() {
        val (first, second) = twoWindows()
        bindings.focusReports.fromTmux = true

        bindings.focus(second)
        bindings.focusReports.report(first, focused = false)
        bindings.focusReports.report(second, focused = true)

        assertTrue(first.calls.isEmpty())
        assertTrue(second.calls.isEmpty())
    }

    @Test
    fun switchingTabsReportsTheFocusWithFocusEventsOff() {
        val (first, second) = twoWindows()

        bindings.focus(second)
        bindings.focusReports.report(first, focused = false)
        bindings.focusReports.report(second, focused = true)

        assertEquals(listOf("sendFocus false"), first.calls)
        assertEquals(listOf("sendFocus true"), second.calls)
    }

    @Test
    fun aListOlderThanTheSelectDoesNotMoveTheCurrentWindowBack() {
        val (first, second) = twoWindows()
        bindings.focusReports.fromTmux = true

        bindings.listWindows()
        bindings.focus(second)
        answerWindows(window(1, active = true, pane = 1), window(2, active = false, pane = 2))
        sink.answer(TmuxControlCommands.selectWindow(2), listOf(reply(emptyList())))
        bindings.focusReports.report(second, focused = true)

        assertTrue(first.calls.isEmpty())
        assertTrue(second.calls.isEmpty())
    }

    /** Tabs showing windows 1 and 2, both captured, with window 1 tmux's current one and focused. */
    private fun twoWindows(): Pair<FakeTmuxView, FakeTmuxView> {
        val first = FakeTmuxView()
        val second = FakeTmuxView()
        bindings.attach(first, windowId = 1, shown = true, pauseHiddenOutput = false)
        bindings.attach(second, windowId = 2, shown = true, pauseHiddenOutput = false)
        answerWindows(window(1, active = true, pane = 1), window(2, active = false, pane = 2))
        answerCapture(1, TmuxPaneSize(80, 24))
        answerCapture(2, TmuxPaneSize(80, 24))
        bindings.focusReports.report(first, focused = true)
        first.calls.clear()
        second.calls.clear()
        return first to second
    }

    @Test
    fun aRespawnedPaneShowsItsNewProcessWithoutAnotherCapture() {
        val view = shownWindow()
        answerCapture(1, TmuxPaneSize(80, 24))
        assertEquals(mapOf(1 to 101), view.pids)
        sink.clear()

        bindings.listWindows()
        answerWindows(window(1, active = true, pane = 1, pids = "%1=999/"))

        assertEquals(mapOf(1 to 999), view.pids)
        assertEquals(listOf(TmuxWindow.LIST), sink.sent)
    }

    @Test
    fun aNewPaneShowsOnlyOnceItsProcessIsKnown() {
        val split = "0000,80x24,0,0{40x24,0,0,1,39x24,41,0,2}"
        val view = shownWindow()
        view.layouts.clear()

        changeLayout(1, split)
        bindings.output(2, byteArrayOf(1))
        assertTrue(view.layouts.isEmpty() && view.scanned.isEmpty())

        answerWindows(window(1, active = true, pane = 1, layout = split, pids = "%1=101/%2=102/"))
        assertEquals(mapOf(1 to 101, 2 to 102), view.pids)
        assertEquals(listOf(1.toByte()), view.scanned.map { it.single() })
    }

    @Test
    fun aPaneMovedToAnotherWindowShowsThere() {
        val from = shownWindow()
        val to = FakeTmuxView()
        bindings.attach(to, windowId = 2, shown = false, pauseHiddenOutput = false)
        val joined = "0000,80x24,0,0{40x24,0,0,2,39x24,41,0,1}"
        answerWindows(window(1, active = true, pane = 1), window(2, active = false, pane = 2))

        // `join-pane` took window 1's only pane, so the window closed.
        changeLayout(2, joined)
        answerWindows(window(2, active = true, pane = 1, layout = joined, pids = "%2=102/%1=101/"))

        assertEquals(listOf<TmuxPaneView>(from), tabs.closed)
        assertEquals(setOf(1, 2), to.layouts.last().paneIds)
        assertEquals(mapOf(1 to 101, 2 to 102), to.pids)
    }

    @Test
    fun aPausedPaneMovedOutOfAWindowThatClosedResumes() {
        shownWindow()
        bindings.attach(FakeTmuxView(), windowId = 2, shown = false, pauseHiddenOutput = true)
        answerWindows(window(1, active = true, pane = 1), window(2, active = false, pane = 2))
        assertTrue(TmuxControlCommands.pausePane(2) in sink.sent)

        // `join-pane` took window 2's only pane.
        val joined = "0000,80x24,0,0{40x24,0,0,1,39x24,41,0,2}"
        changeLayout(1, joined)
        answerWindows(window(1, active = true, pane = 2, layout = joined, pids = "%1=101/%2=102/"))

        assertEquals(1, sink.sent.count { it == TmuxControlCommands.continuePane(2) })
        assertTrue(sink.sent.indexOf(TmuxControlCommands.continuePane(2)) < sink.sent.indexOf(captureOf(2)))
    }

    @Test
    fun aPaneBrokenOutIntoItsOwnWindowShowsThere() {
        val split = "0000,80x24,0,0{40x24,0,0,1,39x24,41,0,2}"
        val from = FakeTmuxView()
        bindings.attach(from, windowId = 1, shown = true, pauseHiddenOutput = false)
        answerWindows(window(1, active = true, pane = 2, layout = split, pids = "%1=101/%2=102/"))

        // `break-pane` moves pane 2 to a new window.
        changeLayout(1, layout(1, cols = 80, rows = 24))
        answerWindows(window(1, active = false, pane = 1), window(2, active = true, pane = 2))
        assertEquals(listOf(2 to false), tabs.opened)
        bindings.output(2, byteArrayOf(1))
        val to = FakeTmuxView()
        bindings.attach(to, windowId = 2, shown = false, pauseHiddenOutput = false)

        assertEquals(mapOf(1 to 101), from.pids)
        assertEquals(mapOf(2 to 102), to.pids)
        assertTrue(from.scanned.isEmpty())
        assertEquals(listOf(1.toByte()), to.scanned.map { it.single() })
    }

    /** A tab showing window 1, an 80x24 pane 1, whose capture is on its way. */
    private fun shownWindow(): FakeTmuxView {
        val view = FakeTmuxView()
        bindings.attach(view, windowId = 1, shown = true, pauseHiddenOutput = false)
        answerWindows(window(1, active = true, pane = 1))
        return view
    }

    private fun answerWindows(vararg lines: String) {
        sink.answer(TmuxWindow.LIST, listOf(reply(lines.toList())))
    }

    private fun captureOf(paneId: Int): String = TmuxControlCommands.capturePane(paneId).first()

    private fun answerCapture(paneId: Int, size: TmuxPaneSize, privateModes: String = "7,25") {
        sink.answer(
            captureOf(paneId),
            listOf(
                reply(listOf(paneState(size, privateModes))),
                reply(emptyList()),
                reply(emptyList()),
                reply(emptyList()),
            ),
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
        layout: String = layout(pane, cols, rows),
        pids: String = "%$pane=${100 + pane}/",
    ): String = "@$id $index ${if (active) 1 else 0} %$pane $cols $rows $layout $layout $pids $name"

    private fun changeLayout(windowId: Int, visible: String, full: String = visible) =
        bindings.layoutChanged(windowId, visible, full)

    private fun layout(pane: Int, cols: Int, rows: Int): String = "0000,${cols}x$rows,0,0,$pane"

    // A line of TmuxPaneState.FORMAT: the size, then modes that are off but for wrap.
    private fun paneState(size: TmuxPaneSize, privateModes: String): String =
        "${size.cols} ${size.rows} 0 0 0 0 0 1 0 0 0 0 0 0 0 0 1 0 0 ${size.rows - 1} 0 0 $privateModes"

    private fun reply(lines: List<String>) = TmuxControlEvent.Reply(lines, failed = false)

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
}
