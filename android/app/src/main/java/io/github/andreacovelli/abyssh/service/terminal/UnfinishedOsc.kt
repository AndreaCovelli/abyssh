package io.github.andreacovelli.abyssh.service.terminal

private const val ESC: Byte = 0x1b
private const val OSC_START = ']'.code.toByte()

// BEL ends an OSC sequence, and CAN and SUB cancel it.
private val OSC_ENDS = byteArrayOf(0x07, 0x18, 0x1a)

// Far longer than a notification's text and options; more is a clipboard or an image.
private const val MAX_BYTES = 8192

/**
 * The OSC sequence that a program's output has started and not ended, which a parser that
 * takes over in the middle of the output needs to see first.
 */
internal class UnfinishedOsc {
    /** The sequence so far, or a lone ESC that may start one. Empty when there is none, or it is too long to keep. */
    var bytes = ByteArray(0)
        private set

    /** Reads the program's next [output]. */
    fun follow(output: ByteArray) {
        val all = if (bytes.isEmpty()) output else bytes + output
        val start = unfinishedStart(all)
        bytes = if (start < 0 || all.size - start > MAX_BYTES) ByteArray(0) else all.copyOfRange(start, all.size)
    }

    fun reset() {
        bytes = ByteArray(0)
    }

    /**
     * Where the sequence at the end of [output] starts, or -1. Any ESC ends the one before
     * it, which Ghostty reads without waiting for the backslash of an ST.
     */
    private fun unfinishedStart(output: ByteArray): Int {
        val last = output.lastIndexOf(ESC)
        if (last < 0 || last == output.lastIndex) return last
        val unfinished = output[last + 1] == OSC_START && (last until output.size).none { output[it] in OSC_ENDS }
        return if (unfinished) last else -1
    }
}
