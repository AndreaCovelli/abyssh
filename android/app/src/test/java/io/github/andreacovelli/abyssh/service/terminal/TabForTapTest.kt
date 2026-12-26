package io.github.andreacovelli.abyssh.service.terminal

import io.github.andreacovelli.abyssh.data.db.inMemoryDatabase
import io.github.andreacovelli.abyssh.model.MultiplexerType
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxPaneSize
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxWindowLayout
import io.github.andreacovelli.abyssh.ui.MainDispatcherRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TabForTapTest {
    @get:Rule val mainDispatcher = MainDispatcherRule()

    private val db = inMemoryDatabase()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val sessions = testSessionRepository(db, scope)

    @After
    fun tearDown() {
        sessions.disconnect()
        scope.cancel()
        db.close()
    }

    /** Opens a control-mode tab on tmux session [name] whose window holds pane [paneId]. */
    private fun tmuxTab(name: String, paneId: Int): TabSession {
        val spec = TabSpec(
            hostId = 1,
            multiplexer = MultiplexerType.Tmux,
            multiplexerSessionName = name,
            tmuxControlMode = true,
        )
        return sessions.openTab(spec).also { it.show(paneId) }
    }

    private fun TabSession.show(paneId: Int) = checkNotNull(engine.tmuxView)
        .showLayout(TmuxWindowLayout.single(paneId, TmuxPaneSize(80, 24)), paneId, mapOf(paneId to PID))

    private fun tabFor(origin: String, program: TerminalProgram) = sessions.tabs.value.tabFor(
        NotificationTap(origin, KittyReport(origin, program, "id", activated = true, closed = false)),
    )

    private fun TabSession.program(paneId: Int) =
        TerminalProgram(checkNotNull(engine.tmuxControl).runId, TmuxPaneProcess(paneId, PID))

    @Test
    fun `a tap opens the tab whose window has the pane now`() {
        val origin = tmuxTab("one", paneId = 1)
        val other = tmuxTab("two", paneId = 2)
        val program = other.program(paneId = 2)

        assertEquals(other, tabFor(origin.id, program))
        assertEquals(other, tabFor("closed", program))
    }

    @Test
    fun `a pane with the same number in another tmux session is another pane`() {
        val first = tmuxTab("one", paneId = 1)
        val second = tmuxTab("two", paneId = 1)

        assertEquals(second, tabFor("closed", second.program(paneId = 1)))
        assertNull(tabFor("closed", TerminalProgram("ended", TmuxPaneProcess(1, PID))))
        assertEquals(first, tabFor(first.id, TerminalProgram("ended", TmuxPaneProcess(1, PID))))
    }

    @Test
    fun `a tap on a card whose pane closed opens the tab it came from`() {
        val origin = tmuxTab("one", paneId = 1)
        val program = origin.program(paneId = 1)
        origin.show(paneId = 3)

        assertEquals(origin, tabFor(origin.id, program))
        assertNull(tabFor("closed", program))
    }

    @Test
    fun `a tab with its own connection is found by its id`() {
        val tab = sessions.openTab(TabSpec(hostId = 1, host = "one"))

        assertEquals(tab, tabFor(tab.id, TerminalProgram("run")))
        assertEquals(tab, sessions.tabs.value.tabFor(NotificationTap(tab.id, report = null)))
        assertNull(tabFor("closed", TerminalProgram("run")))
    }

    private companion object {
        const val PID = 4021
    }
}
