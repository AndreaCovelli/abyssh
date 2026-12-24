package io.github.andreacovelli.abyssh.service.terminal

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SessionResizeTest {

    private fun newResizer(
        scope: CoroutineScope,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        sendRemote: (TerminalGeometry) -> Boolean,
    ): SessionResize {
        val emulator =
            TerminalEmulator(
                bridge = GhosttyBridge(),
                scope = scope,
                dispatcher = dispatcher,
                state = MutableStateFlow(SessionState()),
                publishClipboardText = {},
                publishNotifications = {},
                publishProgress = {},
                publishKitty = {},
                scrollbackLimitBytes = { 0 },
            )
        return SessionResize(
            scope = scope,
            dispatcher = dispatcher,
            emulator = emulator,
            viewSize = TerminalViewSize { 0L },
            sendRemote = sendRemote,
            flushPtyWrites = {},
            onFailed = { fail("Unexpected resize failure: $it") },
        )
    }

    @Test
    fun `blocked resize retries when transport becomes writable and clears once sent`() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val sent = mutableListOf<TerminalGeometry>()
        var allowSend = false
        val resizer = newResizer(backgroundScope, dispatcher) { geometry ->
            sent += geometry
            allowSend
        }

        val initial = TerminalGeometry(cols = 80, rows = 24)
        val resized = TerminalGeometry(cols = 120, rows = 40)
        resizer.opened(initial)
        resizer.onViewResized(resized)

        resizer.sync()
        assertEquals(listOf(resized), sent)

        allowSend = true
        resizer.onTransportWritable()
        assertEquals(listOf(resized, resized), sent)

        resizer.onTransportWritable()
        assertEquals(listOf(resized, resized), sent)
    }

    @Test
    fun `remoteClosed clears pending retry so onTransportWritable does not resend`() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val sent = mutableListOf<TerminalGeometry>()
        var allowSend = false
        val resizer = newResizer(backgroundScope, dispatcher) { geometry ->
            sent += geometry
            allowSend
        }

        resizer.opened(TerminalGeometry(cols = 80, rows = 24))
        resizer.onViewResized(TerminalGeometry(cols = 100, rows = 30))
        resizer.sync()
        assertEquals(1, sent.size)

        resizer.remoteClosed()
        allowSend = true
        resizer.onTransportWritable()
        assertEquals(1, sent.size)
    }

    @Test
    fun `cancel clears pending retry so onTransportWritable does not resend`() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val sent = mutableListOf<TerminalGeometry>()
        var allowSend = false
        val resizer = newResizer(backgroundScope, dispatcher) { geometry ->
            sent += geometry
            allowSend
        }

        resizer.opened(TerminalGeometry(cols = 80, rows = 24))
        resizer.onViewResized(TerminalGeometry(cols = 100, rows = 30))
        resizer.sync()
        assertEquals(1, sent.size)

        resizer.cancel()
        allowSend = true
        resizer.onTransportWritable()
        assertEquals(1, sent.size)
    }
}
