package io.github.andreacovelli.abyssh.service.terminal

import java.nio.ByteBuffer

/** A notification a terminal program asked for. */
internal sealed interface TerminalAlert

/** A text notification a terminal program asked for through OSC 9 or OSC 777. */
internal data class TerminalNotification(val title: String, val body: String) : TerminalAlert

/**
 * A kitty (OSC 99) notification: [close] cancels the earlier one with the same [id];
 * [report] asks for an activation report when it is tapped; [closeReport] asks for
 * a close report when it goes away; [focus] opens its tab on a tap; [expireMs] is the
 * kitty w= auto-close after the given number of milliseconds (0 or less leaves it to
 * the system).
 */
internal data class KittyNotification(
    val id: String,
    val title: String,
    val body: String,
    val close: Boolean,
    val report: Boolean = false,
    val closeReport: Boolean = false,
    val focus: Boolean = true,
    val expireMs: Long = 0,
) : TerminalAlert

/** The progress a terminal program last reported (OSC 9;4); null once it removes it. */
data class TerminalProgress(val state: Int, val percent: Int) {
    companion object {
        // The state codes of [GhosttyBridge.nativePollProgress].
        const val REMOVE = 0
        const val SET = 1
        const val ERROR = 2
        const val INDETERMINATE = 3
        const val PAUSE = 4

        /**
         * The progress after a report of [state] and [percent]. Only [SET] moves the bar: an
         * error or a pause keeps the percentage [previous] had.
         */
        fun next(previous: TerminalProgress?, state: Int, percent: Int): TerminalProgress? = when (state) {
            REMOVE -> null
            SET -> TerminalProgress(state, percent.coerceAtLeast(0))
            else -> TerminalProgress(state, previous?.percent ?: 0)
        }
    }
}

/**
 * Decodes the buffer [GhosttyBridge.nativeDrainNotifications] returns: the count,
 * then per notification the big-endian length-prefixed UTF-8 title and body. A
 * malformed tail keeps what decoded before it.
 */
internal fun decodeTerminalNotifications(bytes: ByteArray): List<TerminalNotification> {
    val buffer = ByteBuffer.wrap(bytes)
    if (buffer.remaining() < Int.SIZE_BYTES) return emptyList()
    val count = buffer.int.coerceIn(0, 64)
    val result = ArrayList<TerminalNotification>(count)
    repeat(count) {
        val title = readLengthPrefixed(buffer) ?: return result
        val body = readLengthPrefixed(buffer) ?: return result
        result += TerminalNotification(title, body)
    }
    return result
}

private fun readLengthPrefixed(buffer: ByteBuffer): String? {
    if (buffer.remaining() < Int.SIZE_BYTES) return null
    val length = buffer.int
    if (length < 0 || length > buffer.remaining()) return null
    val chunk = ByteArray(length)
    buffer.get(chunk)
    return String(chunk, Charsets.UTF_8)
}

/**
 * Decodes the buffer [GhosttyBridge.nativeDrainKittyNotifications] returns: the count,
 * then per record the flags byte (bit 0 close request, bit 1 activation report,
 * bit 2 close report request, bit 3 no focus on a tap) and the length-prefixed id,
 * title, and body. A malformed tail keeps what decoded before it.
 */
internal fun decodeKittyNotifications(bytes: ByteArray): List<KittyNotification> {
    val buffer = ByteBuffer.wrap(bytes)
    if (buffer.remaining() < Int.SIZE_BYTES) return emptyList()
    val count = buffer.int.coerceIn(0, 64)
    val result = ArrayList<KittyNotification>(count)
    repeat(count) {
        if (buffer.remaining() < 1) return result
        val flags = buffer.get().toInt()
        val id = readLengthPrefixed(buffer) ?: return result
        val title = readLengthPrefixed(buffer) ?: return result
        val body = readLengthPrefixed(buffer) ?: return result
        // The trailing auto-expire in milliseconds as a signed i32: an
        // explicit w=0 (never expire) encodes as 0, an absent w and a
        // ghostty-clamped negative encode as -1 (OS policy); neither
        // sets a timeout. A truncated tail decodes as no timer.
        val expireMs = if (buffer.remaining() >= Int.SIZE_BYTES) buffer.int.toLong() else 0L
        result += KittyNotification(
            id,
            title,
            body,
            close = flags and 1 != 0,
            report = flags and 2 != 0,
            closeReport = flags and 4 != 0,
            focus = flags and 8 == 0,
            expireMs = expireMs,
        )
    }
    return result
}
