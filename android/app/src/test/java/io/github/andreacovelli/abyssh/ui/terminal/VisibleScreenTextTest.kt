package io.github.andreacovelli.abyssh.ui.terminal

import io.github.andreacovelli.abyssh.service.terminal.TerminalSnapshot
import io.github.andreacovelli.abyssh.service.terminal.textSnapshot
import org.junit.Assert.assertEquals
import org.junit.Test

class VisibleScreenTextTest {

    private fun screen(vararg lines: String, cols: Int = 6): TerminalSnapshot =
        textSnapshot(*lines, cols = cols, fillCodepoint = 0)

    @Test
    fun `reads each row and drops the blank rows below the output`() {
        assertEquals("$ ls\na  b", visibleScreenText(screen("$ ls", "a  b", "", "")))
    }

    @Test
    fun `an empty screen has no text`() {
        assertEquals("", visibleScreenText(screen("", "")))
    }
}
