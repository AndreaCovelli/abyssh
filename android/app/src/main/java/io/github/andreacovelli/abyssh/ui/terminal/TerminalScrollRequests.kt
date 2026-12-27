package io.github.andreacovelli.abyssh.ui.terminal

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel

/** Rows to scroll at a point; a step of a [fling] after the finger lifted has the job to cancel to stop it. */
internal data class TerminalScrollDelta(val delta: Int, val x: Float, val y: Float, val fling: Job? = null)

/**
 * Scroll requests on their way to [onScroll], merged so it gets about one per frame. The
 * merged request counts as a fling's only when every request in it does, so a finger's
 * rows are never dropped.
 */
internal class TerminalScrollRequests(private val onScroll: (TerminalScrollDelta) -> Unit) {
    private var pending: TerminalScrollDelta? = null
    private val added = Channel<Unit>(Channel.CONFLATED)

    fun add(request: TerminalScrollDelta) {
        val earlier = pending
        pending = when {
            earlier == null -> request

            else -> request.copy(
                delta = earlier.delta + request.delta,
                fling = if (earlier.fling == null) null else request.fling,
            )
        }
        added.trySend(Unit)
    }

    /**
     * Passes on what is pending without waiting for the frame. A lift does so before its
     * fling, since a drag that arrived after a key or a tab switch would let the fling go on.
     */
    fun flush() {
        val request = pending ?: return
        pending = null
        if (request.delta != 0) onScroll(request)
    }

    suspend fun flushEachFrame() {
        while (true) {
            added.receive()
            flush()
            withFrameNanos { }
        }
    }
}

@Composable
internal fun rememberTerminalScrollRequests(
    onScroll: (delta: Int, x: Float, y: Float, fling: Job?) -> Unit,
): TerminalScrollRequests {
    val currentOnScroll = rememberUpdatedState(onScroll)
    val requests = remember {
        TerminalScrollRequests { currentOnScroll.value(it.delta, it.x, it.y, it.fling) }
    }
    LaunchedEffect(requests) { requests.flushEachFrame() }
    return requests
}
