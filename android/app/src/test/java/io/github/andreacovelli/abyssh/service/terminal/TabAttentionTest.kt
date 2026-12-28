package io.github.andreacovelli.abyssh.service.terminal

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TabAttentionTest {
    @Test
    fun `only the pane that gets the keys has the focus, and the file browser hides them all`() = runTest {
        val attention = TabAttention(backgroundScope, StandardTestDispatcher(testScheduler))
        fun paid(): Pair<TerminalAttention, TerminalAttention> {
            runCurrent()
            return attention.paidTo(getsKeys = true) to attention.paidTo(getsKeys = false)
        }

        assertEquals(TerminalAttention.Visible to TerminalAttention.Visible, paid())
        attention.setFocused(true)
        assertEquals(TerminalAttention.Focused to TerminalAttention.Visible, paid())
        attention.setCovered(true)
        assertEquals(TerminalAttention.Hidden to TerminalAttention.Hidden, paid())
        attention.setCovered(false)
        assertEquals(TerminalAttention.Focused to TerminalAttention.Visible, paid())
    }
}
