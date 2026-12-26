package io.github.andreacovelli.abyssh.service.terminal

import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxPaneResize
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxPaneSeed
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxPaneSize
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxPaneState
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxPassthrough
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxWindowLayout
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

// Cancels the sequence a parser is in.
private const val CAN: Byte = 0x18

/**
 * The panes of a tab's tmux window, each with its own terminal at the pane's size,
 * drawn together into the tab's [state] by [TmuxWindowCompositor] at most once a frame.
 * Keys go to the active pane, and a press on another pane makes that one active through
 * [selectPane]. Every call runs on the tab's session thread, [dispatcher].
 */
internal class TmuxWindowPanes(
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher,
    private val state: MutableStateFlow<SessionState>,
    // The terminal of the given pane, which publishes to the given state and calls the given function after each update.
    private val newEmulator: (paneId: Int, MutableStateFlow<SessionState>, () -> Unit) -> TerminalEmulator,
    private val sendKeys: (paneId: Int, data: ByteArray) -> Unit,
    private val selectPane: (paneId: Int) -> Unit,
    // The shortest time between two compositions of the window, read each time one is due.
    private val snapshotIntervalMs: () -> Long = { DEFAULT_SNAPSHOT_INTERVAL_MS },
    // Runs each time something starts showing the window after nothing did.
    private val onShown: () -> Unit = {},
) : TabTerminals {
    private class Pane(val emulator: TerminalEmulator, val state: MutableStateFlow<SessionState>) {
        private val passthrough = TmuxPassthrough()
        private val unfinished = UnfinishedOsc()
        private var scanned = false
        private var redrawn = false
        private var cut = false

        /** The terminal was drawn again from a capture, so it no longer knows what sequence the output is in. */
        fun redrawn() {
            redrawn = true
        }

        /** The rest of the sequences the output left unfinished will never come. */
        fun forgetSequences() {
            passthrough.reset()
            unfinished.reset()
            cut = true
        }

        /**
         * The pane's next output, [data], unwrapped, to [scan] or to draw. Each has its own
         * parser, and a capture starts a new one, so the first output after a change begins
         * with the sequence the last one left unfinished.
         */
        fun next(data: ByteArray, scan: Boolean): ByteArray {
            val output = passthrough.unwrap(data)
            val changed = redrawn || scan != scanned
            val resumed = when {
                cut -> byteArrayOf(CAN) + output
                changed -> unfinished.bytes + output
                else -> output
            }
            cut = false
            redrawn = false
            scanned = scan
            unfinished.follow(output)
            return resumed
        }
    }

    private val panes = mutableMapOf<Int, Pane>()
    private val compositor = TmuxWindowCompositor()
    private var layout: TmuxWindowLayout? = null
    private var activePane: Int? = null

    /** The tmux session the panes' programs run in, as [TabConnection.runId] names it, or null before [showLayout]. */
    var runId: String? = null
        private set

    // The window's number and name, which the tab shows as its title instead of the pane's.
    private var windowLabel: String? = null

    // Bells the panes rang since the window was last composed, and when that was.
    private var pendingBells = 0
    private var lastComposeAtMs: Long? = null
    private var composeScheduled = false

    // The pane a drag started in, which gets the rest of the drag.
    private var pointerPane: Int? = null

    // The view's geometry, for its cell size, and what every pane's terminal shares.
    private var geometry = TerminalGeometry()
    private var viewers = 0
    private var isDark: Boolean? = null
    private var colors: TerminalColors? = null

    /** Titles the tab [label], the window's number and name, such as `0:zsh`. */
    fun nameWindow(label: String) {
        windowLabel = label
        state.update { it.copy(title = label) }
    }

    /**
     * Shows [layout] with [activePane] active: panes it leaves out close, and new ones wait
     * for [showPane]. Another [runId] than the last means that the panes' programs are new
     * ones, though tmux may number their panes the same.
     */
    fun showLayout(layout: TmuxWindowLayout, activePane: Int, runId: String) {
        this.layout = layout
        this.activePane = activePane
        val paneIds = layout.panes.map { it.paneId }.toSet()
        panes.keys.filter { it !in paneIds }.forEach { paneId -> panes.remove(paneId)?.emulator?.destroy() }
        if (runId != this.runId) {
            this.runId = runId
            panes.values.forEach {
                it.forgetSequences()
                it.emulator.alerts.forget()
            }
        }
        paneIds.filter { it !in panes }.forEach { paneId -> panes[paneId] = newPane(paneId) }
        compose()
    }

    /**
     * Replaces pane [paneId]'s terminal with a blank one of [size], keeping its Kitty
     * images and progress, and writes [seed] into it. A pane captured again, as after a
     * resize, stays the same number of rows from the bottom it was scrolled to.
     */
    fun showPane(
        paneId: Int,
        size: TmuxPaneSize,
        seed: ByteArray,
        imagePrefix: String? = null,
        uncertain: ImageScope? = null,
    ) {
        val pane = panes[paneId] ?: return
        val emulator = pane.emulator
        val rowsAboveBottom = emulator.rowsAboveBottom()
        pane.redrawn()
        emulator.geometry = geometry.forPane(size)
        // The pane's programs still run, and count on the images they sent.
        emulator.open(carry = true, imagePrefix = imagePrefix, uncertain = uncertain)
        emulator.writeRemote(seed)
        emulator.drainPtyWrites()
        if (rowsAboveBottom > 0) emulator.scrollToRowsAboveBottom(rowsAboveBottom)
        emulator.setMouseEncodingSize()
        emulator.requestSnapshot(force = true)
    }

    /**
     * Resizes pane [paneId]'s terminal to [state]'s height and draws its screens again
     * from [normalScreen] and [screen], keeping the history, which [TmuxPaneResize]
     * moves as tmux did. Returns false when the terminal can't follow tmux: the pane's
     * width changed, or its history no longer ends with [historyTail], tmux's last lines
     * of history. The pane then needs [showPane] with a full capture.
     */
    fun resizePane(
        paneId: Int,
        state: TmuxPaneState,
        historyTail: List<String>,
        normalScreen: List<String>,
        screen: List<String>,
    ): Boolean {
        val pane = panes[paneId] ?: return false
        val emulator = pane.emulator
        if (!emulator.isDrawn || emulator.geometry.cols != state.size.cols) return false
        emulator.drainPtyWrites()
        pane.redrawn()
        emulator.writeRemote(TmuxPaneResize.CURSOR_REPORT)
        val cursorRow = TmuxPaneResize.cursorRow(emulator.drainPtyWrites()) ?: return false
        val prepare = TmuxPaneResize.prepare(emulator.geometry.rows, cursorRow, state) ?: return false
        emulator.writeRemote(prepare)
        emulator.geometry = geometry.forPane(state.size)
        emulator.applyGeometry()
        if (!TmuxPaneResize.historyMatches(historyTail, state.historySize, emulator::historyTail)) return false
        emulator.writeRemote(TmuxPaneSeed.redraw(state, normalScreen, screen))
        emulator.drainPtyWrites()
        emulator.setMouseEncodingSize()
        emulator.requestSnapshot(force = true)
        return true
    }

    // The terminal's other replies are dropped, since tmux already answered the program.
    fun paneOutput(paneId: Int, data: ByteArray) {
        val pane = panes[paneId]?.takeIf { it.emulator.isOpen } ?: return
        val emulator = pane.emulator
        val wasImageLoading = emulator.isImageLoading()
        emulator.writeRemote(pane.next(data, scan = false))
        sendKittyReplies(paneId, emulator)
        emulator.drainPtyWrites()
        val isImageLoading = emulator.isImageLoading()
        when {
            wasImageLoading && !isImageLoading -> emulator.requestSnapshot(force = true)
            !isImageLoading -> emulator.requestSnapshot()
        }
    }

    /**
     * Reads the notifications and progress in [data] without drawing it, since the capture
     * on its way, or the one the window waits for until it is shown, has only its text.
     */
    fun scanOutput(paneId: Int, data: ByteArray) {
        val pane = panes[paneId] ?: return
        if (!pane.emulator.isOpen) pane.emulator.open(drawn = false)
        pane.emulator.alerts.scan(pane.next(data, scan = true))
        sendKittyReplies(paneId, pane.emulator)
    }

    /** Some of pane [paneId]'s output is missing before the next. */
    fun outputSkipped(paneId: Int) {
        val pane = panes[paneId] ?: return
        pane.forgetSequences()
        // Their last chunk may be what is missing, and a later notification may reuse the id.
        pane.emulator.alerts.dropUnfinished()
    }

    private fun sendKittyReplies(paneId: Int, emulator: TerminalEmulator) {
        emulator.alerts.drainReplies().takeIf { it.isNotEmpty() }?.let { sendKeys(paneId, it) }
    }

    /** Takes the view's cell size; each pane keeps its own grid until tmux resizes it. */
    fun resize(geometry: TerminalGeometry) {
        this.geometry = geometry
        panes.values.forEach { pane ->
            val emulator = pane.emulator
            emulator.geometry = geometry.forPane(TmuxPaneSize(emulator.geometry.cols, emulator.geometry.rows))
            if (!emulator.isOpen) return@forEach
            emulator.applyGeometry()
            emulator.drainPtyWrites()
            emulator.setMouseEncodingSize()
            emulator.requestSnapshot(force = true)
        }
    }

    override fun focused(): TerminalTarget? = activePane?.let(::target)

    override fun pointer(x: Float, y: Float, action: Int?): TerminalTarget? {
        val under = paneAt(x, y)
        val paneId = when (action) {
            TerminalMouseAction.Press -> under.also { pointerPane = it }
            TerminalMouseAction.Release -> (pointerPane ?: under).also { pointerPane = null }
            TerminalMouseAction.Motion -> pointerPane ?: under
            else -> under
        } ?: return null
        if (action == TerminalMouseAction.Press && paneId != activePane) select(paneId)
        return target(paneId)
    }

    override fun at(col: Int, row: Int): TerminalTarget? = layout?.paneAt(col, row)?.paneId?.let(::target)

    override fun sendTo(paneId: Int?, data: ByteArray) {
        if (paneId != null) sendKeys(paneId, data)
    }

    override fun addViewer() {
        viewers++
        panes.values.forEach { it.emulator.addViewer() }
        if (viewers == 1) onShown()
    }

    override fun removeViewer() {
        if (viewers == 0) return
        viewers--
        panes.values.forEach { it.emulator.removeViewer() }
    }

    override fun setColorScheme(isDark: Boolean) {
        this.isDark = isDark
        panes.values.forEach { it.emulator.setColorScheme(isDark) }
    }

    override fun setDefaultColors(colors: TerminalColors) {
        this.colors = colors
        panes.values.forEach { it.emulator.setDefaultColors(colors) }
    }

    override fun reset() {
        panes.values.forEach { it.emulator.reset() }
        panes.clear()
        layout = null
        activePane = null
        runId = null
        pointerPane = null
        pendingBells = 0
    }

    private fun newPane(paneId: Int): Pane {
        val paneState = MutableStateFlow(SessionState())
        lateinit var pane: Pane
        val emulator = newEmulator(paneId, paneState) { onPanePublished(pane) }
        pane = Pane(emulator, paneState)
        isDark?.let(emulator::setColorScheme)
        colors?.let(emulator::setDefaultColors)
        repeat(viewers) { emulator.addViewer() }
        return pane
    }

    private fun select(paneId: Int) {
        activePane = paneId
        selectPane(paneId)
        compose()
    }

    /**
     * Composes the window after [pane] published, now if a frame has passed since the last
     * composition and otherwise once it has, so panes that publish together compose once.
     */
    private fun onPanePublished(pane: Pane) {
        pendingBells += pane.state.value.bellCount
        val elapsed = lastComposeAtMs?.let { monotonicMillis() - it }
        val interval = snapshotIntervalMs()
        if (elapsed == null || elapsed >= interval) {
            compose()
            return
        }
        if (composeScheduled) return
        composeScheduled = true
        scope.launch(dispatcher) {
            delay((interval - elapsed).coerceAtLeast(1L))
            composeScheduled = false
            compose()
        }
    }

    /** Publishes the window to the tab, with the bells the panes rang since the last time. */
    private fun compose() {
        val layout = layout ?: return
        val active = activePane?.let(panes::get)
        val snapshots = panes.mapNotNull { (paneId, pane) -> pane.state.value.snapshot?.let { paneId to it } }.toMap()
        val activeState = active?.state?.value
        val progress = activeState?.progress ?: panes.values.firstNotNullOfOrNull { it.state.value.progress }
        val snapshot = compositor.compose(layout, snapshots, activePane ?: -1)
        if (snapshot == null) {
            // Nothing has shown the window yet, but its programs already report progress.
            state.update { it.copy(progress = progress) }
            return
        }
        val bellCount = pendingBells
        pendingBells = 0
        lastComposeAtMs = monotonicMillis()
        state.update {
            it.copy(
                snapshot = snapshot,
                title = windowLabel ?: activeState?.title,
                pwd = activeState?.pwd,
                bellCount = bellCount,
                progress = progress,
                handle = active?.emulator?.handle ?: 0L,
            )
        }
    }

    private fun target(paneId: Int): TerminalTarget? {
        val layout = layout ?: return null
        val rect = layout.pane(paneId) ?: return null
        val emulator = panes[paneId]?.emulator?.takeIf { it.isDrawn } ?: return null
        return TerminalTarget(
            emulator = emulator,
            col = rect.x,
            row = rect.y,
            fillsTab = layout.panes.size == 1,
            send = { data -> sendKeys(paneId, data) },
            flush = {
                val writes = emulator.drainPtyWrites()
                if (writes.isNotEmpty()) sendKeys(paneId, writes)
            },
        )
    }

    /** The pane under pixel ([x], [y]) of the view, or null on a border. */
    private fun paneAt(x: Float, y: Float): Int? {
        val col = (x / geometry.cellWidth.coerceAtLeast(1)).toInt()
        val row = (y / geometry.cellHeight.coerceAtLeast(1)).toInt()
        return layout?.paneAt(col, row)?.paneId
    }
}

/** This view's geometry for a pane of [size]. */
private fun TerminalGeometry.forPane(size: TmuxPaneSize): TerminalGeometry = copy(
    cols = size.cols,
    rows = size.rows,
    screenWidth = size.cols * cellWidth,
    screenHeight = size.rows * cellHeight,
)
