package io.github.andreacovelli.abyssh.service.terminal

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Runs [compose] for a tmux window when its panes publish, at most once per [intervalMs],
 * so panes that publish together compose once, and counts the bells they ring in between.
 * Every call must run on [dispatcher].
 */
internal class TmuxWindowPace(
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher,
    private val intervalMs: () -> Long,
    private val compose: () -> Unit,
) {
    private var bells = 0
    private var composedAtMs: Long? = null
    private var scheduled = false

    /** A pane published, with [bells] rung since its last time. */
    fun panePublished(bells: Int) {
        this.bells += bells
        val elapsed = composedAtMs?.let { monotonicMillis() - it }
        val interval = intervalMs()
        if (elapsed == null || elapsed >= interval) {
            compose()
            return
        }
        if (scheduled) return
        scheduled = true
        scope.launch(dispatcher) {
            delay((interval - elapsed).coerceAtLeast(1L))
            scheduled = false
            compose()
        }
    }

    /** The window is composed now; returns the bells rung since the last time. */
    fun composed(): Int {
        composedAtMs = monotonicMillis()
        return bells.also { bells = 0 }
    }

    /** Forgets the bells of panes that are gone. */
    fun reset() {
        bells = 0
    }
}
