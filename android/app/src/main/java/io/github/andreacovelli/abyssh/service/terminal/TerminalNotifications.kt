package io.github.andreacovelli.abyssh.service.terminal

import java.nio.ByteBuffer

/**
 * A notification a terminal program asked for through OSC 9, OSC 777, or kitty's OSC 99.
 * Only kitty's sets more than the texts: [id] names it for updates, [close] cancels the
 * earlier one with the same [id], or with [closeReport] stands for one that will never
 * show, [report] asks to hear of a tap, [closeReport] asks to
 * hear when it goes away, [focus] opens its tab on a tap, [silent] suppresses sound,
 * vibration and the banner for this post only, [occasion] says when to show it, and
 * [expireMs] takes it away after that long: 0 means never, and -1 leaves it to the app.
 */
internal data class TerminalNotification(
    val title: String,
    val body: String,
    val id: String = "",
    val close: Boolean = false,
    val report: Boolean = false,
    val closeReport: Boolean = false,
    val focus: Boolean = true,
    val expireMs: Int = -1,
    val silent: Boolean = false,
    val occasion: Occasion = Occasion.Always,
) {
    /** When a program wants its notification shown: always, or only while its terminal isn't focused, or not visible. */
    enum class Occasion { Always, Unfocused, Invisible }

    /**
     * What to post while the user pays the terminal [attention], or null for nothing. One
     * that isn't wanted now will never show, so a program that asked to hear when it goes
     * away hears of it at once.
     */
    fun forAttention(attention: TerminalAttention): TerminalNotification? {
        val wanted = when (occasion) {
            Occasion.Always -> true
            Occasion.Unfocused -> attention != TerminalAttention.Focused
            Occasion.Invisible -> attention == TerminalAttention.Hidden
        }
        return if (wanted || close) this else copy(close = true).takeIf { closeReport }
    }
}

/** Whether the user sees a terminal, and whether it also has the focus. */
internal enum class TerminalAttention { Hidden, Visible, Focused }

/**
 * The progress a terminal program last reported (OSC 9;4), null once it removes it.
 * [percent] is null while no report had one. [title] is the terminal's title at that report,
 * so the same progress under a new title is a change, which its card shows.
 */
data class TerminalProgress(val state: Int, val percent: Int?, val title: String? = null) {
    companion object {
        // The state codes of [GhosttyBridge.nativePollProgress].
        const val REMOVE = 0
        const val SET = 1
        const val ERROR = 2
        const val INDETERMINATE = 3
        const val PAUSE = 4

        /**
         * The progress after a report of [state] and [percent], -1 when it has none. An error
         * or a pause without one keeps the percentage [previous] had.
         */
        fun next(previous: TerminalProgress?, state: Int, percent: Int): TerminalProgress? = when (state) {
            REMOVE -> null
            SET -> TerminalProgress(state, percent.coerceAtLeast(0))
            else -> TerminalProgress(state, percent.takeIf { it >= 0 } ?: previous?.percent)
        }

        /** The progress after the [reports] of [GhosttyBridge.nativePollProgress]; a malformed record changes nothing. */
        fun next(previous: TerminalProgress?, reports: IntArray): TerminalProgress? {
            if (reports.size % 2 != 0) return previous
            return reports.asList().chunked(2).fold(previous) { progress, (state, percent) ->
                next(progress, state, percent)
            }
        }
    }
}

/**
 * Decodes the buffer [GhosttyBridge.nativeDrainNotifications] returns. A malformed tail
 * keeps what decoded before it.
 */
internal fun decodeTerminalNotifications(bytes: ByteArray): List<TerminalNotification> {
    val buffer = ByteBuffer.wrap(bytes)
    if (buffer.remaining() < Int.SIZE_BYTES) return emptyList()
    val count = buffer.int
    return generateSequence { readNotification(buffer) }.take(count.coerceAtLeast(0)).toList()
}

private fun readNotification(buffer: ByteBuffer): TerminalNotification? {
    if (!buffer.hasRemaining()) return null
    val flags = buffer.get().toInt()
    val id = readText(buffer) ?: return null
    val title = readText(buffer) ?: return null
    val body = readText(buffer) ?: return null
    if (buffer.remaining() < Int.SIZE_BYTES) return null
    return TerminalNotification(
        title = title,
        body = body,
        id = id,
        close = flags and 1 != 0,
        report = flags and 2 != 0,
        closeReport = flags and 4 != 0,
        focus = flags and 8 == 0,
        silent = flags and 16 != 0,
        occasion = when {
            flags and 32 != 0 -> TerminalNotification.Occasion.Unfocused
            flags and 64 != 0 -> TerminalNotification.Occasion.Invisible
            else -> TerminalNotification.Occasion.Always
        },
        expireMs = buffer.int,
    )
}

private fun readText(buffer: ByteBuffer): String? {
    if (buffer.remaining() < Int.SIZE_BYTES) return null
    val length = buffer.int
    if (length < 0 || length > buffer.remaining()) return null
    val bytes = ByteArray(length)
    buffer.get(bytes)
    return String(bytes, Charsets.UTF_8)
}
