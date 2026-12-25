package io.github.andreacovelli.abyssh.service.terminal

/**
 * What the programs in a terminal ask to show outside it: notifications, which go to
 * [publish], and progress. [handle] is the native terminal, 0 while none is open. Calls
 * run on the session thread.
 */
internal class TerminalAlerts(
    private val bridge: GhosttyBridge,
    private val handle: () -> Long,
    private val publish: (List<TerminalAlert>) -> Unit,
) {
    /** The progress a program last reported, or null. */
    var progress: TerminalProgress? = null
        private set

    /** Reads what the output asked for since the last call. The terminal must be open. */
    fun read() {
        val handle = handle()
        bridge.nativePollProgress(handle)?.let { progress = TerminalProgress.next(progress, it[0], it[1]) }
        bridge.nativeDrainNotifications(handle)?.let { publish(decodeTerminalNotifications(it)) }
        bridge.nativeDrainKittyNotifications(handle)?.let { publish(decodeKittyNotifications(it)) }
    }

    /** Replies to kitty notification queries, which tmux leaves to the terminal. */
    fun drainReplies(): ByteArray {
        val handle = handle()
        return (if (handle == 0L) null else bridge.nativeDrainKittyReplies(handle)) ?: ByteArray(0)
    }

    /**
     * Publishes what a closing terminal still holds, since a program may notify right before
     * the shell exits. The progress goes: its program may have ended unseen, and otherwise
     * reports it again.
     */
    fun close() {
        read()
        progress = null
    }
}
