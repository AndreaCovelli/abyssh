package io.github.andreacovelli.abyssh.service.terminal

private const val ESC: Byte = 0x1b
private const val OSC_START = ']'.code.toByte()

// BEL ends an OSC sequence, and CAN and SUB cancel it.
private val OSC_ENDS = byteArrayOf(0x07, 0x18, 0x1a)

// Longer than any notification Ghostty reads.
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

    /** Where the sequence at the end of [output] starts, or -1. Any ESC ends the one before it. */
    private fun unfinishedStart(output: ByteArray): Int {
        val last = output.lastIndexOf(ESC)
        if (last < 0) return -1
        if (last < output.lastIndex) return if (opensOsc(output, last, output.size)) last else -1
        // The output ends in an ESC, which may be half of the ST that ends a sequence.
        val previous = (last - 1 downTo 0).firstOrNull { output[it] == ESC } ?: return last
        return if (opensOsc(output, previous, last)) previous else last
    }

    /** Whether the ESC at [start] opens an OSC sequence that nothing ends before [end]. */
    private fun opensOsc(output: ByteArray, start: Int, end: Int): Boolean =
        output[start + 1] == OSC_START && (start until end).none { output[it] in OSC_ENDS }
}
