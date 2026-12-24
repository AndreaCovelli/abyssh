package io.github.andreacovelli.abyssh.ui.screens.terminal

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The dedup between the view-focus and window-focus reports of one terminal. */
class FocusGateTest {
    @Test
    fun `the first report passes and a repeat of it does not`() {
        val gate = FocusGate()
        assertTrue(gate.pass(true))
        assertFalse(gate.pass(true))
    }

    @Test
    fun `a flip passes once and then blocks its own repeat`() {
        val gate = FocusGate()
        gate.pass(true)
        assertTrue(gate.pass(false))
        assertFalse(gate.pass(false))
    }

    @Test
    fun `an unfocused first report is a transition too`() {
        val gate = FocusGate()
        assertTrue(gate.pass(false))
    }
}
