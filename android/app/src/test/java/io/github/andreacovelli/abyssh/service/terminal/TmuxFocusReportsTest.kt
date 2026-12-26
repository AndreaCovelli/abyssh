package io.github.andreacovelli.abyssh.service.terminal

import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxControlEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TmuxFocusReportsTest {
    private val first = FakeTmuxView()
    private val second = FakeTmuxView()
    private val bindings = listOf(binding(first, windowId = 1), binding(second, windowId = 2))
    private var current = true
    private val reports = TmuxFocusReports(bindings) { current }

    @Test
    fun aRepeatedReportIsPassedOnOnce() {
        reports.report(first, focused = true)
        reports.report(first, focused = true)
        reports.report(first, focused = false)

        assertEquals(listOf("sendFocus true", "sendFocus false"), first.calls)
    }

    @Test
    fun onlyTheLatestReportIsPassedOnOnceThePaneIsCurrent() {
        reports.report(first, focused = true)
        first.calls.clear()
        current = false
        reports.report(first, focused = false)
        reports.report(first, focused = true)

        current = true
        reports.settle(bindings[0])

        assertTrue(first.calls.isEmpty())
    }

    @Test
    fun returningFromATabOfAnotherSessionReportsTheFocusTmuxDoesNot() {
        reports.fromTmux = true
        reports.windowChanged(1)
        reports.report(first, focused = true)
        reports.report(first, focused = false)
        first.calls.clear()

        select(1)
        reports.report(first, focused = true)

        assertEquals(listOf("sendFocus true"), first.calls)
    }

    @Test
    fun returningFromATabThatNeverLoadedReportsNothingTwice() {
        reports.fromTmux = true
        reports.windowChanged(2)
        reports.report(second, focused = true)
        second.calls.clear()

        select(1)
        reports.report(second, focused = false)
        select(2)
        reports.report(second, focused = true)

        assertTrue(first.calls.isEmpty())
        assertTrue(second.calls.isEmpty())
    }

    @Test
    fun aSwitchWhileTheAppIsUnfocusedTakesBackTheFocusTmuxGave() {
        reports.fromTmux = true
        reports.windowChanged(1)

        select(2)
        reports.report(second, focused = false)

        assertEquals(listOf("sendFocus false"), second.calls)
    }

    @Test
    fun aSwitchByAnotherClientCountsAsHeard() {
        reports.fromTmux = true
        reports.windowChanged(1)
        reports.report(first, focused = true)
        first.calls.clear()

        reports.windowChanged(2)
        select(2)
        reports.report(first, focused = false)
        reports.report(second, focused = true)

        assertTrue(first.calls.isEmpty())
        assertTrue(second.calls.isEmpty())
    }

    @Test
    fun theNotificationOfAnOlderSelectChangesNothing() {
        reports.fromTmux = true
        reports.windowChanged(1)
        val toSecond = reports.selecting(2)
        val toFirst = reports.selecting(1)

        toSecond(reply())
        reports.windowChanged(2)
        toFirst(reply())
        reports.report(first, focused = true)

        assertTrue(first.calls.isEmpty())
    }

    @Test
    fun afterAFailedSelectTheCurrentWindowIsUnknown() {
        reports.fromTmux = true
        reports.windowChanged(1)
        reports.selecting(2)(reply(failed = true))
        reports.windowChanged(1)

        reports.report(first, focused = true)

        assertEquals(listOf("sendFocus true"), first.calls)
    }

    @Test
    fun aFailedSelectSendsTheReportThatTmuxDidNot() {
        reports.fromTmux = true
        reports.windowChanged(1)
        reports.report(first, focused = true)
        first.calls.clear()

        val answer = reports.selecting(2)
        reports.report(first, focused = false)
        assertTrue(first.calls.isEmpty())
        answer(reply(failed = true))

        assertEquals(listOf("sendFocus false"), first.calls)
    }

    @Test
    fun aFailedSelectAfterAnotherUnansweredOneSendsTheReportToo() {
        reports.fromTmux = true
        reports.windowChanged(1)
        reports.report(first, focused = true)
        first.calls.clear()

        val toSecond = reports.selecting(2)
        reports.report(first, focused = false)
        val toThird = reports.selecting(3)
        toSecond(reply(failed = true))
        toThird(reply(failed = true))

        assertEquals(listOf("sendFocus false"), first.calls)
    }

    @Test
    fun aSelectLostWithTheConnectionLeavesTheReportWaiting() {
        reports.fromTmux = true
        reports.windowChanged(1)
        reports.report(first, focused = true)
        first.calls.clear()

        reports.selecting(2)
        reports.report(first, focused = false)
        reports.forgetCurrentWindow()
        reports.settle(bindings[0])

        assertEquals(listOf("sendFocus false"), first.calls)
    }

    @Test
    fun anAnsweredSelectLeavesNoReportWaiting() {
        reports.fromTmux = true
        reports.windowChanged(1)
        reports.report(first, focused = true)
        first.calls.clear()

        val answer = reports.selecting(2)
        reports.report(first, focused = false)
        answer(reply())
        reports.windowChanged(1)
        reports.settle(bindings[0])

        assertTrue(first.calls.isEmpty())
    }

    private fun select(windowId: Int) = reports.selecting(windowId)(reply())

    private fun reply(failed: Boolean = false) = TmuxControlEvent.Reply(emptyList(), failed)

    private fun binding(view: TmuxPaneView, windowId: Int) =
        TmuxWindowBinding(view, shown = true, pauseHiddenOutput = false).also { it.windowId = windowId }
}
