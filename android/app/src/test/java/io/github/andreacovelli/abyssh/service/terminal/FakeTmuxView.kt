package io.github.andreacovelli.abyssh.service.terminal

import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxPaneSize
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxPaneState
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxWindowLayout

/** Records what the control session tells a tab. */
internal class FakeTmuxView : TmuxPaneView {
    val windows = mutableListOf<Int>()
    val panes = mutableListOf<Pair<Int, TmuxPaneSize>>()
    val resized = mutableListOf<Pair<Int, TmuxPaneSize>>()
    val output = mutableListOf<ByteArray>()
    val scanned = mutableListOf<ByteArray>()

    // What was scanned, and the gaps, in order.
    val scans = mutableListOf<String>()

    // The pane fills and focus reports, in order.
    val calls = mutableListOf<String>()

    // Whether the pane's terminal follows tmux on a resize, and the call it makes when it doesn't.
    var keepsHistory = true
    var mismatch: (() -> Unit)? = null

    override fun bindWindow(windowId: Int) {
        windows += windowId
    }

    override fun nameWindow(label: String) {
        labels += label
    }

    val labels = mutableListOf<String>()

    override fun showLayout(layout: TmuxWindowLayout, activePane: Int, pids: Map<Int, Int>) {
        layouts += layout
        this.pids = pids
    }

    var pids = emptyMap<Int, Int>()

    val layouts = mutableListOf<TmuxWindowLayout>()

    override fun showPane(paneId: Int, size: TmuxPaneSize, seed: ByteArray) {
        panes += paneId to size
        calls += "showPane $paneId"
    }

    override fun resizePane(
        paneId: Int,
        state: TmuxPaneState,
        historyTail: List<String>,
        normalScreen: List<String>,
        screen: List<String>,
        onMismatch: () -> Unit,
    ) {
        if (keepsHistory) resized += paneId to state.size else mismatch = onMismatch
    }

    override fun paneOutput(paneId: Int, data: ByteArray) {
        output += data
    }

    override fun scanOutput(paneId: Int, data: ByteArray) {
        scanned += data
        scans += "scan $paneId ${data.take(8)}"
    }

    override fun outputSkipped(paneId: Int) {
        skipped += paneId
        scans += "skip $paneId"
    }

    val skipped = mutableListOf<Int>()

    override fun sendFocus(focused: Boolean) {
        calls += "sendFocus $focused"
    }
}
