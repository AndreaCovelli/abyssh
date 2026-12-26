package io.github.andreacovelli.abyssh.service.terminal

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxLayout
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxPaneSize
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

private const val PANE = 1

/** A tmux pane's output as it moves between its terminal and the scan for notifications, each with its own native parser. */
@RunWith(AndroidJUnit4::class)
class TmuxPaneOutputTest {
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val notifications = mutableListOf<String>()
    private val layout = TmuxLayout.parse("0000,80x24,0,0,$PANE")!!
    private val panes = TmuxWindowPanes(
        scope = scope,
        dispatcher = Dispatchers.Unconfined,
        state = MutableStateFlow(SessionState()),
        newEmulator = { _, state, onPublished ->
            TerminalEmulator(
                bridge = GhosttyBridge(),
                scope = scope,
                dispatcher = Dispatchers.Unconfined,
                state = state,
                publishClipboardText = {},
                publishNotifications = { posted -> notifications += posted.map { it.title + it.body } },
                scrollbackLimitBytes = { 0 },
                onPublished = onPublished,
            )
        },
        sendKeys = { _, _ -> },
        selectPane = {},
    )

    @Before
    fun showLayout() = panes.showLayout(layout, PANE, runId = "run", pids = emptyMap())

    @After
    fun close() {
        panes.reset()
        scope.cancel()
    }

    private fun capture() = panes.showPane(PANE, TmuxPaneSize(80, 24), "captured".toByteArray())

    private fun draw(output: String) = panes.paneOutput(PANE, output.toByteArray())

    private fun scan(output: String) = panes.scanOutput(PANE, output.toByteArray())

    @Test
    fun aNotificationSplitWhereACaptureStartsAndEndsArrivesOnce() {
        capture()
        draw("\u001b]99;;Bui")
        scan("ld do")
        capture()
        draw("ne\u001b\\")

        assertEquals(listOf("Build done"), notifications)
    }

    @Test
    fun aNotificationSplitInsideItsTerminatorArrivesOnce() {
        capture()
        draw("\u001b]9;One\u001b")
        scan("\\\u001b]9;Two\u001b")
        capture()
        draw("\\")

        assertEquals(listOf("One", "Two"), notifications)
    }

    @Test
    fun aNotificationWhoseEndWasSkippedTakesNoLaterText() {
        scan("\u001b]99;;Build")
        panes.outputSkipped(PANE)
        scan("$ make\u0007\u001b]9;Next\u0007")

        assertEquals(listOf("Next"), notifications)
    }

    @Test
    fun aNotificationWhoseLastChunkWasSkippedIsNotFinishedByALaterOne() {
        capture()
        draw("\u001b]99;i=a:d=0;Old\u001b\\")
        panes.outputSkipped(PANE)
        draw("\u001b]99;i=a;New\u001b\\")

        assertEquals(listOf("New"), notifications)
    }

    @Test
    fun aPaneNotifiesWhileAZoomedOneCoversIt() {
        capture()
        draw("\u001b]99;i=a:d=0;Build\u001b\\")

        val full = "0000,80x24,0,0{40x24,0,0,$PANE,39x24,41,0,2}"
        panes.showLayout(TmuxLayout.parse("0000,80x24,0,0,2", full)!!, activePane = 2, runId = "run", pids = emptyMap())
        scan("\u001b]99;i=a:p=body; done\u001b\\")

        assertEquals(listOf("Build done"), notifications)
    }

    @Test
    fun aPaneTakesInputOnlyOnceItsScreenIsKnown() {
        scan("text")
        assertNull(panes.focused())

        capture()
        assertNotNull(panes.focused())
    }
}
