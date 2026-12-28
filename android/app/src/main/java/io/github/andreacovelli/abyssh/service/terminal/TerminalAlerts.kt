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
 * [publish], and progress. [handle] is the native terminal, 0 while none is open, and
 * [readTitle] returns its title, once it has published one that the output just set.
 * [attention] says which notifications the user has no need of right now. Calls run on the session thread, [dispatcher], as does [onProgressChanged], which hears of
 * every change but the terminal's closing.
 */
internal class TerminalAlerts(
    private val bridge: GhosttyBridge,
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher,
    private val handle: () -> Long,
    private val readTitle: () -> String?,
    private val attention: () -> TerminalAttention,
    private val publish: (List<TerminalNotification>) -> Unit,
    private val onProgressChanged: (TerminalProgress?) -> Unit,
) {
    /** The progress a program last reported, or null. */
    var progress: TerminalProgress? = null
        private set
    private var expiry: Job? = null

    /** Publishes what the output just written asked for. The terminal must be open. */
    fun read() {
        val handle = handle()
        val reports = bridge.nativePollProgress(handle)
        val notifications = bridge.nativeDrainNotifications(handle)
        if (reports == null && notifications == null) return
        // Their cards show the title, which the same output may have just set.
        val title = readTitle()
        val previous = progress
        reports?.let { update(TerminalProgress.next(previous, it)?.copy(title = title)) }
        if (progress != previous) onProgressChanged(progress)
        if (notifications == null) return
        val attention = attention()
        val wanted = decodeTerminalNotifications(notifications).mapNotNull { it.forAttention(attention) }
        if (wanted.isNotEmpty()) publish(wanted)
    }

    /** Reads what [data] asks for without drawing it. The terminal must be open. */
    fun scan(data: ByteArray) {
        bridge.nativeScanNotifications(handle(), data)
        read()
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
    fun moveTo(to: Long) = bridge.nativeCarryNotifications(handle(), to)

    /** Forgets the notifications still waiting for their last chunk. The finished ones are read already. */
    fun dropUnfinished() {
        if (handle() != 0L) bridge.nativeResetNotifications(handle())
    }

    /** Forgets the progress and the unfinished notifications of programs that are gone. */
    fun forget() {
        if (handle() == 0L) return
        dropUnfinished()
        update(null)
        onProgressChanged(progress)
    }

    /** Forgets the progress of a closing terminal. */
    fun close() = update(null)

    private fun update(reported: TerminalProgress?) {
        progress = reported
        expiry?.cancel()
        expiry = if (reported == null) {
            null
        } else {
            scope.launch(dispatcher) {
                delay(PROGRESS_TIMEOUT_MS)
                progress = null
                onProgressChanged(progress)
            }
        }
    }
}
