package io.github.andreacovelli.abyssh.service.terminal

// How much of a pane's output waits for its tab.
private const val MAX_EARLY_BYTES = 64 * 1024

/**
 * The end of what panes have printed before a tab shows them, for the notifications in it.
 * Each pane's output is kept in runs that nothing is missing within.
 */
internal class TmuxEarlyOutput {
    private val panes = mutableMapOf<Int, ArrayDeque<ByteArray>>()

    fun add(paneId: Int, data: ByteArray) {
        val runs = panes.getOrPut(paneId) { ArrayDeque(listOf(byteArrayOf())) }
        runs[runs.lastIndex] += data
        var excess = runs.sumOf { it.size } - MAX_EARLY_BYTES
        while (excess > 0) {
            val first = runs.removeFirst()
            if (first.size > excess) runs.addFirst(first.copyOfRange(excess, first.size))
            excess -= first.size
        }
    }

    /** Some of pane [paneId]'s output is missing before the next. */
    fun skip(paneId: Int) {
        val runs = panes[paneId] ?: return
        if (runs.last().isNotEmpty()) runs += byteArrayOf()
    }

    /** Has [view], which now shows pane [paneId]'s window, read what the pane printed so far. */
    fun moveTo(view: TmuxPaneView, paneId: Int) {
        panes.remove(paneId)?.forEachIndexed { index, run ->
            if (index > 0) view.outputSkipped(paneId)
            if (run.isNotEmpty()) view.scanOutput(paneId, run)
        }
    }

    /** Forgets the output of every pane but [paneIds]. */
    fun keepOnly(paneIds: Set<Int>) {
        panes.keys.retainAll(paneIds)
    }

    fun clear() = panes.clear()
}
