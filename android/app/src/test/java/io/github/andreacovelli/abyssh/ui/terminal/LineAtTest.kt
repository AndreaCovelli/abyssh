package io.github.andreacovelli.abyssh.ui.terminal

import io.github.andreacovelli.abyssh.service.terminal.TerminalCellArea
import io.github.andreacovelli.abyssh.service.terminal.TerminalPane
import io.github.andreacovelli.abyssh.service.terminal.TerminalSnapshot
import io.github.andreacovelli.abyssh.service.terminal.textSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LineAtTest {
    private fun screen(vararg rows: String): TerminalSnapshot = textSnapshot(*rows)

    @Test
    fun `the line runs from the first to the last cell with text`() {
        val snapshot = screen("  ls -la   ", "next row   ")

        assertEquals(2..7, snapshot.lineAt(4))
        assertEquals(2..7, snapshot.lineAt(9))
    }

    @Test
    fun `a tap on another row selects that row`() {
        val snapshot = screen("first", "second")

        assertEquals(6..11, snapshot.lineAt(8))
    }

    @Test
    fun `a blank row has no line`() {
        assertNull(screen("text", "    ").lineAt(5))
    }

    @Test
    fun `a split tab keeps the line inside the pane tapped`() {
        val snapshot = screen("left pane │ right pane").copy(
            panes = listOf(
                TerminalPane(TerminalCellArea(0, 0, 10, 1), 0, appHandlesSelectionDrag = false, appTracksMouse = false),
                TerminalPane(
                    TerminalCellArea(12, 0, 10, 1),
                    0,
                    appHandlesSelectionDrag = false,
                    appTracksMouse = false,
                ),
            ),
        )

        assertEquals(12..21, snapshot.lineAt(14))
        assertEquals(0..8, snapshot.lineAt(2))
        assertEquals(0..21, snapshot.lineAt(10))
    }
}
