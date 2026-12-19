package io.github.andreacovelli.abyssh.service.terminal

import io.github.andreacovelli.abyssh.model.EchoPredictionMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class EchoPredictorTest {
    private val predictor = EchoPredictor()

    /** A terminal showing [lines], padded to [cols] columns, with the cursor at ([cursorX], [cursorY]). */
    private fun screen(
        vararg lines: String,
        cursorX: Int,
        cursorY: Int = 0,
        scrollY: Int = 0,
        alternateScreen: Boolean = false,
        cols: Int = COLS,
    ): TerminalSnapshot = textSnapshot(
        *lines,
        cols = cols,
        cursorX = cursorX,
        cursorY = cursorY,
        cursorVisible = true,
        defaultBgArgb = BG,
        defaultFgArgb = FG,
        viewportScrollY = scrollY,
    ).copy(alternateScreen = alternateScreen)

    private fun type(text: String, screen: TerminalSnapshot, atMs: Long = 0L) =
        predictor.onInput(text.toByteArray(Charsets.UTF_8), screen, atMs)

    private fun TerminalSnapshot.line(row: Int): String =
        rowData[row].codepoints.joinToString("") { String(Character.toChars(it)) }.trimEnd()

    private fun TerminalSnapshot.isFaint(col: Int, row: Int = 0): Boolean =
        (flagsAt(row * cols + col) and TerminalSnapshot.CELL_FLAG_FAINT) != 0

    /** Types "a", echoes it after [latencyMs], and returns the screen it leaves. */
    private fun confirmFirst(latencyMs: Long = 100L): TerminalSnapshot {
        type("a", screen("$ ", cursorX = 2))
        val echoed = screen("$ a", cursorX = 3)
        predictor.reconcile(echoed, latencyMs)
        return echoed
    }

    @Test
    fun `the first character waits for its echo`() {
        val prompt = screen("$ ", cursorX = 2)
        assertTrue(type("a", prompt))
        assertSame(prompt, predictor.overlay(prompt, EchoPredictionMode.Always))
    }

    @Test
    fun `characters typed after an echo show dimmed with the cursor after them`() {
        val echoed = confirmFirst()
        type("bc", echoed, atMs = 200L)

        val shown = predictor.overlay(echoed, EchoPredictionMode.Always)

        assertEquals("$ abc", shown.line(0))
        assertFalse(shown.isFaint(2))
        assertTrue(shown.isFaint(3))
        assertTrue(shown.isFaint(4))
        assertEquals(5, shown.cursorX)
    }

    @Test
    fun `an echo confirms a guess and a different character drops every guess`() {
        val echoed = confirmFirst()
        type("bc", echoed, atMs = 200L)

        predictor.reconcile(screen("$ ab", cursorX = 4), nowMs = 300L)
        assertTrue(predictor.hasPending)
        assertEquals("$ abc", predictor.overlay(screen("$ ab", cursorX = 4), EchoPredictionMode.Always).line(0))

        predictor.reconcile(screen("$ abX", cursorX = 5), nowMs = 310L)
        assertFalse(predictor.hasPending)
    }

    @Test
    fun `text typed after Enter stays hidden, as a password does`() {
        val echoed = confirmFirst()
        type("\r", echoed, atMs = 200L)
        val passwordPrompt = screen("$ a", "Password: ", cursorX = 10, cursorY = 1)
        predictor.reconcile(passwordPrompt, nowMs = 300L)

        type("secret", passwordPrompt, atMs = 400L)

        assertSame(passwordPrompt, predictor.overlay(passwordPrompt, EchoPredictionMode.Always))
        // The host never echoes it, so the guesses run out.
        predictor.reconcile(passwordPrompt, nowMs = 400L + EchoPredictor.TIMEOUT_MS + 1)
        assertFalse(predictor.hasPending)
    }

    @Test
    fun `a prompt without Enter needs its own echo even when it arrives with the last echo`() {
        val answer = screen("Continue? y", cursorX = 11)
        val prompt = screen("Continue? y", "Password: ", cursorX = 10, cursorY = 1)
        for (separateEcho in listOf(true, false)) {
            predictor.reset()
            type("y", screen("Continue? ", cursorX = 10))
            if (separateEcho) predictor.reconcile(answer, nowMs = 100L)
            predictor.reconcile(prompt, nowMs = 150L)

            type("abc", prompt, atMs = 200L)

            assertSame(prompt, predictor.overlay(prompt, EchoPredictionMode.Always))
        }
    }

    @Test
    fun `replacing the prompt at the same cursor position invalidates confirmation`() {
        confirmFirst()
        val prompt = screen("P: ", cursorX = 3)
        predictor.reconcile(prompt, nowMs = 150L)

        type("b", prompt, atMs = 200L)

        assertSame(prompt, predictor.overlay(prompt, EchoPredictionMode.Auto))
    }

    @Test
    fun `a matching character on a replacement line cannot confirm the rest of the input`() {
        type("ab", screen("$ ", cursorX = 2))
        val replaced = screen("# a", cursorX = 3)

        predictor.reconcile(replaced, nowMs = 100L)

        assertFalse(predictor.hasPending)
        assertSame(replaced, predictor.overlay(replaced, EchoPredictionMode.Always))
    }

    @Test
    fun `a prompt that follows the echo on the same row needs its own confirmation`() {
        type("a", screen("$ ", cursorX = 2))
        val prompt = screen("$ a Password: ", cursorX = 14)
        predictor.reconcile(prompt, nowMs = 100L)

        type("b", prompt, atMs = 200L)

        assertSame(prompt, predictor.overlay(prompt, EchoPredictionMode.Always))
    }

    @Test
    fun `Backspace clears the overlay even when the echo and erasure arrive together`() {
        for (key in listOf("\u007f", "\b")) {
            predictor.reset()
            val echoed = confirmFirst()
            type("bc", echoed, atMs = 200L)
            type(key, echoed, atMs = 210L)
            assertFalse(predictor.hasPending)

            val erased = screen("$ ab", cursorX = 4)
            predictor.reconcile(erased, nowMs = 300L)
            assertSame(erased, predictor.overlay(erased, EchoPredictionMode.Always))
            type("d", erased, atMs = 400L)
            assertSame(erased, predictor.overlay(erased, EchoPredictionMode.Always))
            val fresh = screen("$ abd", cursorX = 5)
            predictor.reconcile(fresh, nowMs = 500L)
            type("e", fresh, atMs = 600L)
            assertEquals("$ abde", predictor.overlay(fresh, EchoPredictionMode.Always).line(0))
        }
    }

    @Test
    fun `shrinking past a pending column and reflowing the line drops the guess`() {
        val original = screen("123456", cursorX = 6)
        type("a", original)
        val narrower = screen("1234", "56", cols = 4, cursorX = 2, cursorY = 1)

        predictor.reconcile(narrower, nowMs = 100L)

        assertFalse(predictor.hasPending)
        assertSame(narrower, predictor.overlay(narrower, EchoPredictionMode.Always))
    }

    @Test
    fun `changing width invalidates guesses even when they still fit`() {
        val echoed = confirmFirst()
        type("b", echoed, atMs = 200L)
        val wider = screen("$ a", cols = COLS + 1, cursorX = 3)

        predictor.reconcile(wider, nowMs = 300L)

        assertFalse(predictor.hasPending)
        type("c", wider, atMs = 400L)
        assertSame(wider, predictor.overlay(wider, EchoPredictionMode.Always))
    }

    @Test
    fun `guesses time out from the oldest one the host hasn't answered`() {
        assertEquals(null, predictor.nextTimeoutMs)
        val echoed = confirmFirst()
        assertEquals(null, predictor.nextTimeoutMs)

        type("b", echoed, atMs = 200L)
        type("c", echoed, atMs = 300L)
        assertEquals(200L + EchoPredictor.TIMEOUT_MS, predictor.nextTimeoutMs)
        assertFalse(predictor.dropExpired(nowMs = 200L + EchoPredictor.TIMEOUT_MS))

        predictor.reconcile(screen("$ ab", cursorX = 4), nowMs = 400L)
        assertEquals(300L + EchoPredictor.TIMEOUT_MS, predictor.nextTimeoutMs)
        assertTrue(predictor.dropExpired(nowMs = 300L + EchoPredictor.TIMEOUT_MS + 1))
        assertFalse(predictor.hasPending)
    }

    @Test
    fun `auto waits until echoes take long enough`() {
        val fast = confirmFirst(latencyMs = 5L)
        type("b", fast, atMs = 200L)
        assertSame(fast, predictor.overlay(fast, EchoPredictionMode.Auto))
        assertEquals("$ ab", predictor.overlay(fast, EchoPredictionMode.Always).line(0))

        val slow = EchoPredictor()
        slow.onInput("a".toByteArray(), screen("$ ", cursorX = 2), 0L)
        val echoed = screen("$ a", cursorX = 3)
        slow.reconcile(echoed, nowMs = 120L)
        slow.onInput("b".toByteArray(), echoed, 200L)
        assertEquals("$ ab", slow.overlay(echoed, EchoPredictionMode.Auto).line(0))
        assertSame(echoed, slow.overlay(echoed, EchoPredictionMode.Off))
    }

    @Test
    fun `typing in the middle of a line is not guessed`() {
        confirmFirst()
        val midLine = screen("$ a word", cursorX = 3)
        assertFalse(type("b", midLine, atMs = 200L))
        assertFalse(predictor.hasPending)
    }

    @Test
    fun `a full-screen program gets no guesses`() {
        val vim = screen("~", cursorX = 0, alternateScreen = true)
        assertFalse(type("i", vim))
    }

    @Test
    fun `guesses stay on their line when output scrolls the screen`() {
        type("a", screen("older", "$ ", cursorX = 2, cursorY = 1))
        val echoed = screen("older", "$ a", cursorX = 3, cursorY = 1)
        predictor.reconcile(echoed, nowMs = 100L)
        type("b", echoed, atMs = 200L)

        // The prompt's line moves to the top row, with the history a row longer.
        val scrolled = screen("$ a", "", cursorX = 3, cursorY = 0, scrollY = 1)
        predictor.reconcile(scrolled, nowMs = 250L)

        val shown = predictor.overlay(scrolled, EchoPredictionMode.Always)
        assertEquals("$ ab", shown.line(0))
        assertEquals("", shown.line(1))
        assertEquals(0, shown.cursorY)
    }

    @Test
    fun `characters typed before an unguessable key's effect arrives wait for it`() {
        val echoed = confirmFirst()
        type("b", echoed, atMs = 200L)
        type("\t", echoed, atMs = 210L)
        assertFalse(type("c", echoed, atMs = 220L))

        // The echo of "b" arrives before the effect of Tab. Nothing is left to check.
        predictor.reconcile(screen("$ ab", cursorX = 4), nowMs = 300L)
        assertFalse(predictor.hasPending)
    }

    private companion object {
        const val COLS = 20
        const val FG = 0xFFDDDDDD.toInt()
        const val BG = 0xFF000000.toInt()
    }
}
