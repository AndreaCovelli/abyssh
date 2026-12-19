package io.github.andreacovelli.abyssh.service.terminal

import io.github.andreacovelli.abyssh.model.EchoPredictionMode

/**
 * Guesses the echo of what the user types, as VS Code's terminal does, so text
 * appears before the round trip to the host ends. A guess is a character expected at a
 * cell, and only typing at the end of a line is guessed. The terminal's snapshots check
 * the guesses against the text added at the real cursor.
 *
 * Input whose effect can't be guessed, such as Enter, Backspace, Tab, arrows, and Ctrl
 * keys, starts a new epoch. Guesses of an epoch show only after one of them proved
 * right. A new prompt can appear without a key like Enter, so confirmation lasts only
 * while the host continues the same line. A silent change of echo mode is undetectable.
 *
 * Calls run on the session thread. Nothing here reaches the terminal or the host: the
 * guesses change only the snapshot that is published, through [overlay].
 */
internal class EchoPredictor {
    // The real cursor and its immutable row, retained even after the last guess is
    // confirmed. Counting from the top of history keeps the line stable across scrolls.
    private data class InputLine(val col: Int, val screenRow: Int, val cells: TerminalRow)

    private class Guess(val codepoint: Int, val col: Int, val epoch: Int, val sentAtMs: Long)

    private var line: InputLine? = null
    private val pending = ArrayDeque<Guess>()
    private var epoch = 0

    // The latest epoch with a guess that proved right; guesses of later epochs are hidden.
    private var confirmedEpoch = -1

    /** How long echoes take, smoothed, or a negative number before the first one. */
    var echoLatencyMs: Double = -1.0
        private set

    val hasPending: Boolean get() = pending.isNotEmpty()

    /** When the oldest guess times out, or null when none is pending. */
    val nextTimeoutMs: Long? get() = pending.firstOrNull()?.let { it.sentAtMs + TIMEOUT_MS }

    /**
     * Records the guesses for [input], the bytes about to go to the host, on top of
     * [screen], the terminal's latest snapshot. Returns whether a guess was added.
     */
    fun onInput(input: ByteArray, screen: TerminalSnapshot, nowMs: Long): Boolean {
        val start = startOf(screen)
        if (start == null) {
            reset()
            return false
        }
        if (line != null && line != start) reset()
        val text = String(input, Charsets.UTF_8)
        var added = false
        var index = 0
        while (index < text.length) {
            val codepoint = text.codePointAt(index)
            index += Character.charCount(codepoint)
            val col = start.col + pending.size
            when {
                // The echo and its erasure may arrive in one snapshot, leaving no cell to confirm.
                codepoint == '\b'.code || codepoint == '\u007f'.code -> reset()

                !isPredictable(codepoint) -> newEpoch()

                // Earlier input moved the cursor in a way that can't be guessed, so this
                // waits for its echo, and a later character starts from the real cursor.
                pending.isNotEmpty() && pending.last().epoch != epoch -> Unit

                // The last column wraps, which this doesn't guess.
                col >= screen.cols - 1 -> newEpoch()

                else -> {
                    line = start
                    pending.addLast(Guess(codepoint, col, epoch, nowMs))
                    added = true
                }
            }
        }
        if (pending.size > MAX_PENDING) reset()
        return added
    }

    /** Checks the guesses against [screen], a snapshot of the real terminal. */
    fun reconcile(screen: TerminalSnapshot, nowMs: Long) {
        val before = line ?: return
        if (screen.alternateScreen || screen.cols != before.cells.codepoints.size) return reset()
        if (screen.scrolledBack || dropExpired(nowMs)) return
        val after = startOf(screen) ?: return reset()
        if (after == before) return

        // The last echo and a new prompt may share a frame. Only a contiguous echo
        // ending exactly at the new cursor can confirm this line.
        val advanced = after.col - before.col
        if (after.screenRow != before.screenRow || advanced !in 1..pending.size) return reset()
        for (col in 0 until before.col) {
            if (before.cells.codepoints[col] != after.cells.codepoints[col] ||
                !before.cells.graphemeExtras[col].contentEquals(after.cells.graphemeExtras[col])
            ) {
                return reset()
            }
        }
        repeat(advanced) {
            val guess = pending.removeFirst()
            if (after.cells.codepoints[guess.col] != guess.codepoint) return reset()
            if (guess.epoch > confirmedEpoch) confirmedEpoch = guess.epoch
            recordLatency((nowMs - guess.sentAtMs).toDouble())
        }
        line = after
    }

    /** [screen] with the guesses that show under [mode] drawn in, dimmed, and the cursor after them. */
    fun overlay(screen: TerminalSnapshot, mode: EchoPredictionMode): TerminalSnapshot {
        val start = line ?: return screen
        if (screen.alternateScreen || screen.scrolledBack || screen.cols != start.cells.codepoints.size) return screen
        val shown = shown(mode)
        if (shown.isEmpty()) return screen
        val row = start.screenRow - screen.viewportScrollY
        if (row !in 0 until screen.rows) return screen
        val rows = screen.rowData.toMutableList()
        rows[row] = rows[row].withGuesses(shown, screen.defaultFgArgb)
        return screen.copy(rowData = rows, cursorX = shown.last().col + 1, cursorY = row)
    }

    /** Whether [overlay] would draw anything under [mode]. */
    fun showsAny(mode: EchoPredictionMode): Boolean = shown(mode).isNotEmpty()

    /**
     * Drops every guess when the oldest has timed out, as [reconcile] does, without a
     * snapshot to check them against. Returns whether it dropped them.
     */
    fun dropExpired(nowMs: Long): Boolean {
        val oldest = pending.firstOrNull() ?: return false
        if (!isExpired(oldest, nowMs)) return false
        reset()
        return true
    }

    /** Forgets every guess, as when the terminal is replaced or prediction turns off. */
    fun reset() {
        line = null
        pending.clear()
        newEpoch()
    }

    private fun shown(mode: EchoPredictionMode): List<Guess> {
        val show = when (mode) {
            EchoPredictionMode.Off -> false
            EchoPredictionMode.Auto -> echoLatencyMs >= AUTO_THRESHOLD_MS
            EchoPredictionMode.Always -> true
        }
        if (!show) return emptyList()
        return pending.takeWhile { it.epoch <= confirmedEpoch }
    }

    private fun isExpired(guess: Guess, nowMs: Long): Boolean = nowMs - guess.sentAtMs > TIMEOUT_MS

    private fun newEpoch() {
        epoch++
    }

    private fun recordLatency(sampleMs: Double) {
        echoLatencyMs =
            if (echoLatencyMs < 0) sampleMs else echoLatencyMs + (sampleMs - echoLatencyMs) * LATENCY_SMOOTHING
    }

    /** Where the next character goes when no guess is pending, or null when this doesn't guess there. */
    private fun startOf(screen: TerminalSnapshot): InputLine? {
        if (screen.alternateScreen || screen.scrolledBack || !screen.cursorVisible) return null
        val row = screen.cursorY
        val col = screen.cursorX
        if (row !in 0 until screen.rows || col !in 0 until screen.cols) return null
        val cells = screen.rowData[row]
        // Typing in the middle of a line shifts the text after it, which this doesn't draw.
        for (c in col until screen.cols) {
            val codepoint = cells.codepoints[c]
            if (codepoint != 0 && codepoint != ' '.code) return null
        }
        return InputLine(col, screen.viewportScrollY + row, cells)
    }

    companion object {
        /** In [EchoPredictionMode.Auto], guesses show once echoes take this long, as in VS Code. */
        const val AUTO_THRESHOLD_MS = 30.0

        /** A guess the host hasn't confirmed by then is dropped, with every later one. */
        const val TIMEOUT_MS = 2_000L

        private const val MAX_PENDING = 256
        private const val LATENCY_SMOOTHING = 0.25
        private const val FIRST_LATIN_1 = 0xA0
        private const val SOFT_HYPHEN = 0xAD

        // The end of Latin Extended-B and the IPA and modifier letters. Combining marks
        // and wide characters start above, and their width isn't guessed.
        private const val LAST_NARROW = 0x2FF

        private fun isPredictable(codepoint: Int): Boolean = when (codepoint) {
            in ' '.code..'~'.code -> true
            SOFT_HYPHEN -> false
            in FIRST_LATIN_1..LAST_NARROW -> true
            else -> false
        }

        private fun TerminalRow.withGuesses(guesses: List<Guess>, fgArgb: Int): TerminalRow {
            val codepoints = codepoints.copyOf()
            val fg = this.fgArgb.copyOf()
            val flags = flags.copyOf()
            val decorations = decorations.copyOf()
            var extras = graphemeExtras
            for (guess in guesses) {
                val col = guess.col
                if (col !in codepoints.indices) continue
                codepoints[col] = guess.codepoint
                fg[col] = fgArgb
                flags[col] = TerminalSnapshot.CELL_FLAG_FAINT.toByte()
                decorations[col] = 0
                if (col in extras) extras = extras - col
            }
            return TerminalRow(codepoints, fg, bgArgb, flags, extras, decorations, underlineArgb)
        }
    }
}
