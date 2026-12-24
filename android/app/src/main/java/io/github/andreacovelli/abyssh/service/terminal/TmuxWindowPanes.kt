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

// Re-enables the focus reporting a replaced terminal carried, which tmux doesn't report.
private val FOCUS_REPORTING_ON = "\u001b[?1004h".toByteArray()
private val FOCUS_REPORTING_OFF = "\u001b[?1004l".toByteArray()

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
    // A terminal that publishes to the given state and calls the given function after each update.
    private val newEmulator: (MutableStateFlow<SessionState>, () -> Unit) -> TerminalEmulator,
    private val sendKeys: (paneId: Int, data: ByteArray) -> Unit,
    private val selectPane: (paneId: Int) -> Unit,
    // The shortest time between two compositions of the window, read each time one is due.
    private val snapshotIntervalMs: () -> Long = { DEFAULT_SNAPSHOT_INTERVAL_MS },
    // Runs each time something starts showing the window after nothing did.
    private val onShown: () -> Unit = {},
) : TabTerminals {
    private class Pane(val emulator: TerminalEmulator, val state: MutableStateFlow<SessionState>) {
        val passthrough = TmuxPassthrough()
    }

    private val panes = mutableMapOf<Int, Pane>()

    // Focus reporting modes of the panes a zoomed layout dropped, which a pane hears
    // again when the zoom ends and it is captured again. A program that changes ?1004
    // while hidden slips past: the dropped pane has no terminal parsing its output.
    // The focus mode the pane's last open terminal had, for the next capture's carry-over.
    internal val rememberedFocus = mutableMapOf<Int, Boolean>()
    private val compositor = TmuxWindowCompositor()
    private var layout: TmuxWindowLayout? = null
    private var activePane: Int? = null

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

    /** Shows [layout] with [activePane] active: panes it leaves out close, and new ones wait for [showPane]. */
    fun showLayout(layout: TmuxWindowLayout, activePane: Int) {
        this.layout = layout
        this.activePane = activePane
        val paneIds = layout.panes.map { it.paneId }.toSet()
        panes.keys.filter { it !in paneIds }.forEach { paneId ->
            val pane = panes.remove(paneId)
            // An emulator that never opened never heard the program's mode. One that is
            // open may also be older than a switch the app dropped since the pane left,
            // so a value that is already remembered stays: the newer one wins.
            if (pane != null &&
                pane.emulator.isOpen
            ) {
                rememberedFocus.getOrPut(paneId) { pane.emulator.isFocusReporting }
            }
            pane?.emulator?.destroy()
        }
        paneIds.filter { it !in panes }.forEach { paneId -> panes[paneId] = newPane() }
        compose()
    }

    /**
     * Replaces pane [paneId]'s terminal with a blank one of [size], keeping its Kitty
     * images, and writes [seed] into it. A pane captured again, as after a resize, stays
     * the same number of rows from the bottom it was scrolled to.
     */
    fun showPane(
        paneId: Int,
        size: TmuxPaneSize,
        seed: ByteArray,
        carryFocus: Boolean,
        imagePrefix: String? = null,
        uncertain: ImageScope? = null,
    ) {
        val pane = panes[paneId] ?: return
        val emulator = pane.emulator
        val rowsAboveBottom = emulator.rowsAboveBottom()
        // A full capture replaces the terminal, and tmux doesn't report the pane's
        // focus reporting mode: carry it over while the pane's output was continuous,
        // or a program that turned ?1004 on receives no focus events from here on.
        // A mode remembered from a pane a zoom dropped serves a terminal captured
        // fresh after the zoom.
        val remembered = rememberedFocus.remove(paneId)
        val focusReporting = carryFocus && (remembered ?: emulator.isFocusReporting)
        pane.passthrough.reset()
        emulator.geometry = paneGeometry(size)
        // The pane's programs still count on the images they sent.
        emulator.open(carryImages = true, imagePrefix = imagePrefix, uncertain = uncertain)
        emulator.writeRemote(seed)
        if (focusReporting) emulator.writeRemote(FOCUS_REPORTING_ON)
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
        if (!emulator.isOpen || emulator.geometry.cols != state.size.cols) return false
        emulator.drainPtyWrites()
        emulator.writeRemote(TmuxPaneResize.CURSOR_REPORT)
        val cursorRow = TmuxPaneResize.cursorRow(emulator.drainPtyWrites()) ?: return false
        val prepare = TmuxPaneResize.prepare(emulator.geometry.rows, cursorRow, state) ?: return false
        pane.passthrough.reset()
        emulator.writeRemote(prepare)
        emulator.geometry = paneGeometry(state.size)
        emulator.applyGeometry()
        if (!TmuxPaneResize.historyMatches(historyTail, state.historySize, emulator::historyTail)) return false
        // The kept terminal never heard the switches in the output the resize capture
        // dropped, and a remembered value is stale once applied: write it and forget it.
        val remembered = rememberedFocus.remove(paneId)
        emulator.writeRemote(TmuxPaneSeed.redraw(state, normalScreen, screen))
        remembered?.let { emulator.writeRemote(if (it) FOCUS_REPORTING_ON else FOCUS_REPORTING_OFF) }
        emulator.drainPtyWrites()
        emulator.setMouseEncodingSize()
        emulator.requestSnapshot(force = true)
        return true
    }

    /** Remembers a focus-reporting mode switch the app dropped in [paneId]'s output, for the carry-over to trust. */
    fun rememberFocus(paneId: Int, reporting: Boolean) {
        rememberedFocus[paneId] = reporting
    }

    /** Parks pane [paneId]'s terminal at [on] focus reporting when its real mode is no longer known. */
    fun setFocusReporting(paneId: Int, on: Boolean) {
        val pane = panes[paneId]?.takeIf { it.emulator.isOpen } ?: return
        pane.emulator.writeRemote(if (on) FOCUS_REPORTING_ON else FOCUS_REPORTING_OFF)
        pane.emulator.drainPtyWrites()
    }

    // The terminal's replies are dropped, since tmux already answered the program.
    fun paneOutput(paneId: Int, data: ByteArray) {
        val pane = panes[paneId]?.takeIf { it.emulator.isOpen } ?: return
        val emulator = pane.emulator
        val wasImageLoading = emulator.isImageLoading()
        emulator.writeRemote(pane.passthrough.unwrap(data))
        emulator.drainPtyWrites()
        val isImageLoading = emulator.isImageLoading()
        when {
            wasImageLoading && !isImageLoading -> emulator.requestSnapshot(force = true)
            !isImageLoading -> emulator.requestSnapshot()
        }
    }

    /** Takes the view's cell size; each pane keeps its own grid until tmux resizes it. */
    fun resize(geometry: TerminalGeometry) {
        this.geometry = geometry
        panes.values.forEach { pane ->
            val emulator = pane.emulator
            emulator.geometry = paneGeometry(TmuxPaneSize(emulator.geometry.cols, emulator.geometry.rows))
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
        pointerPane = null
        pendingBells = 0
    }

    private fun newPane(): Pane {
        val paneState = MutableStateFlow(SessionState())
        lateinit var pane: Pane
        val emulator = newEmulator(paneState) { onPanePublished(pane) }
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
        val snapshot = compositor.compose(layout, snapshots, activePane ?: -1) ?: return
        val activeState = active?.state?.value
        val bellCount = pendingBells
        pendingBells = 0
        lastComposeAtMs = monotonicMillis()
        state.update {
            it.copy(
                snapshot = snapshot,
                title = windowLabel ?: activeState?.title,
                pwd = activeState?.pwd,
                bellCount = bellCount,
                handle = active?.emulator?.handle ?: 0L,
            )
        }
    }

    private fun target(paneId: Int): TerminalTarget? {
        val layout = layout ?: return null
        val rect = layout.pane(paneId) ?: return null
        val emulator = panes[paneId]?.emulator?.takeIf { it.isOpen } ?: return null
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

    private fun paneGeometry(size: TmuxPaneSize): TerminalGeometry = geometry.copy(
        cols = size.cols,
        rows = size.rows,
        screenWidth = size.cols * geometry.cellWidth,
        screenHeight = size.rows * geometry.cellHeight,
    )
}
