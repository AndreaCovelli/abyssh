package io.github.andreacovelli.abyssh.service.terminal

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** The working directory a shell reports, from the native library to the session's state. */
@RunWith(AndroidJUnit4::class)
class WorkingDirectoryTest {
    private val state = MutableStateFlow(SessionState())
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val terminal = TerminalEmulator(
        bridge = GhosttyBridge(),
        scope = scope,
        dispatcher = Dispatchers.Unconfined,
        state = state,
        publishClipboardText = {},
        publishNotifications = {},
        scrollbackLimitBytes = { 0 },
        snapshotIntervalMs = { 0 },
    )

    @Before
    fun openTerminal() {
        terminal.open()
        // Without one, only the first snapshot publishes the path at once.
        terminal.addViewer()
    }

    @After
    fun closeTerminal() {
        terminal.destroy()
        scope.cancel()
    }

    private fun pwdAfter(osc: String): String? {
        terminal.writeRemote("\u001b]$osc\u001b\\".toByteArray())
        terminal.requestSnapshot(force = true)
        return state.value.pwd
    }

    @Test
    fun aFileUrlBecomesItsPath() {
        assertEquals("/home/u/a b", pwdAfter("7;file://host/home/u/a%20b"))
    }

    @Test
    fun aPlainPathStaysAsItIs() {
        assertEquals("/home/u", pwdAfter("1337;CurrentDir=/home/u"))
    }

    @Test
    fun anUnknownReportKeepsThePathAndAnEmptyOneClearsIt() {
        pwdAfter("7;file://host/home/u")
        assertEquals("/home/u", pwdAfter("7;http://host/tmp"))
        assertEquals("", pwdAfter("7;"))
    }
}
