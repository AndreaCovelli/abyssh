package io.github.andreacovelli.abyssh.service.terminal

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// How long progress stays without a new report, as in Ghostty's own apps: a program that
// was killed never removes it.
private const val PROGRESS_TIMEOUT_MS = 15_000L

/**
 * What the programs in a terminal ask to show outside it: notifications, which go to
 * [publish], and progress. [handle] is the native terminal, 0 while none is open. Calls
 * run on the session thread, [dispatcher], as does [onProgressChanged],
 * which hears of the changes that [read] doesn't make.
 */
internal class TerminalAlerts(
    private val bridge: GhosttyBridge,
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher,
    private val handle: () -> Long,
    private val publish: (List<TerminalNotification>) -> Unit,
    private val onProgressChanged: () -> Unit,
) {
    /** The progress a program last reported, or null. */
    var progress: TerminalProgress? = null
        private set
    private var expiry: Job? = null

    /** Reads what the output asked for since the last call. The terminal must be open. */
    fun read() {
        val handle = handle()
        bridge.nativePollProgress(handle)?.let { update(TerminalProgress.next(progress, it)) }
        bridge.nativeDrainNotifications(handle)?.let { publish(decodeTerminalNotifications(it)) }
    }

    /** Reads what [data] asks for without drawing it. The terminal must be open. */
    fun scan(data: ByteArray) {
        val previous = progress
        bridge.nativeScanNotifications(handle(), data)
        read()
        if (progress != previous) onProgressChanged()
    }

    /** Replies to kitty notification queries, and close reports, which tmux leaves to the terminal. */
    fun drainReplies(): ByteArray {
        val handle = handle()
        return (if (handle == 0L) null else bridge.nativeDrainKittyReplies(handle)) ?: ByteArray(0)
    }

    /**
     * Hands over to the new terminal [to], which shows the same programs: their progress
     * stays, and so do the notifications still waiting for their last chunk.
     */
    fun moveTo(to: Long) {
        read()
        bridge.nativeCarryNotifications(handle(), to)
    }

    /** Publishes the finished notifications and forgets the rest, for a terminal whose programs are gone. */
    fun forget() {
        if (handle() == 0L) return
        read()
        bridge.nativeResetNotifications(handle())
        update(null)
        onProgressChanged()
    }

    /**
     * Publishes what a closing terminal still holds, since a program may notify right before
     * the shell exits, and forgets its progress.
     */
    fun close() {
        read()
        update(null)
    }

    private fun update(reported: TerminalProgress?) {
        progress = reported
        expiry?.cancel()
        expiry = if (reported == null) {
            null
        } else {
            scope.launch(dispatcher) {
                delay(PROGRESS_TIMEOUT_MS)
                progress = null
                onProgressChanged()
            }
        }
    }
}
