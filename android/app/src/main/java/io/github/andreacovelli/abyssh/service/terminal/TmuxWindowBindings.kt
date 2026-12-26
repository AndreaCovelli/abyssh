package io.github.andreacovelli.abyssh.service.terminal

import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxControlCommands
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxLayout
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxPaneSize
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxWindow
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxWindowLayout

/** What [TmuxWindowBindings] asks of the tabs; the control session passes each call to the main thread. */
internal interface TmuxWindowTabs {
    fun open(windowId: Int, select: Boolean)

    fun close(view: TmuxPaneView)

    fun select(view: TmuxPaneView)

    /** Puts the session's tabs, which show [views], in that order, in the places they hold among the app's tabs. */
    fun order(views: List<TmuxPaneView>)

    /** Gives [view]'s tab [number], the number tmux gives its window. */
    fun number(view: TmuxPaneView, number: Int)
}

/** A tab's view, the tmux window it shows, and where that window's panes sit. */
internal class TmuxWindowBinding(val view: TmuxPaneView, var shown: Boolean, var pauseHiddenOutput: Boolean) {
    var windowId: Int? = null
    var layout: TmuxWindowLayout? = null
    var activePane: Int? = null

    // The process tmux started in each pane.
    var pids: Map<Int, Int> = emptyMap()
    private var label: String? = null

    // The number the tab was last given, which tmux gave its window.
    private var number: Int? = null

    // The size each pane was last captured at.
    val captured = mutableMapOf<Int, TmuxPaneSize>()

    // Whether the tab has been hidden for a while, and the panes this client paused.
    var quiet = false
    val paused = mutableSetOf<Int>()

    // The tab's last focus report, until it is passed on, and what the window's program
    // last heard of its focus, from the app or from tmux.
    var focusReport: Boolean? = null
    var focusHeard: Boolean? = null

    // Whether the tab's panes stay paused.
    val held: Boolean get() = pauseHiddenOutput && (quiet || !shown)

    fun shows(paneId: Int): Boolean = layout?.pane(paneId) != null

    /** Whether [paneId] is in the tab's window, also while a zoomed pane covers it. */
    fun has(paneId: Int): Boolean = layout?.let { paneId in it.paneIds } == true

    /** Labels the tab with [window]'s number and name, and has [tabs] give it that number, when they changed. */
    fun nameAfter(window: TmuxWindow?, tabs: TmuxWindowTabs) {
        window ?: return
        if (window.label != label) {
            label = window.label
            view.nameWindow(window.label)
        }
        if (window.index != number) {
            number = window.index
            tabs.number(view, window.index)
        }
    }
}

/**
 * Which tab shows which tmux window, and where the window's panes sit. Keeps the tabs in
 * step with the session's windows: closes tabs whose window is gone, asks [tabs] to
 * open one for each new window, labels, numbers, and orders them as tmux numbers the
 * windows, and fills each pane in from `capture-pane` when it appears or its size
 * changes. The panes of a tab nothing has shown yet are captured once the tab is shown, so
 * attaching to a session with many windows downloads only the windows the user looks at;
 * until then their output is only read for notifications, as is that of the panes a zoomed
 * one covers. When the user wants hidden output paused, tmux sends nothing for the panes of
 * those tabs, nor for a quiet tab's.
 *
 * When only a pane's height changes, as when the keyboard
 * shows or hides, its terminal keeps the history and only the screens are captured.
 * Every call runs on the control session's thread, which [onThread] runs a block on;
 * commands go out only while [attached] says tmux has reported the session.
 */
internal class TmuxWindowBindings(
    private val link: TmuxCommandSink,
    private val tabs: TmuxWindowTabs,
    private val attached: () -> Boolean,
    private val onThread: (() -> Unit) -> Unit,
) {
    private val bindings = mutableListOf<TmuxWindowBinding>()
    private var windows: Map<Int, TmuxWindow> = emptyMap()

    // Windows whose tab is on its way, and windows this client created and wants to show.
    private val opening = mutableSetOf<Int>()
    private val requested = mutableSetOf<Int>()

    // What panes have printed before a tab shows them, as while a new window's tab opens.
    private val early = TmuxEarlyOutput()

    // Counts the times the panes were forgotten, since when an older list of windows means nothing.
    private var generation = 0

    private val captures: TmuxPaneCaptures =
        TmuxPaneCaptures(
            link,
            bindingOf = { paneId -> bindings.firstOrNull { it.shows(paneId) } },
            onCurrent = { focusReports.settle(it) },
            onThread,
        )

    /** Tells the windows' programs about the focus. */
    val focusReports: TmuxFocusReports =
        TmuxFocusReports(bindings) { binding ->
            val pane = binding.activePane ?: return@TmuxFocusReports false
            attached() && pane in binding.captured && pane !in binding.paused && !captures.pending(pane)
        }

    // The view whose tab is the app's active one, if it belongs to this session.
    private var focused: TmuxPaneView? = null

    // The order the tabs were last put in.
    private var order: List<TmuxPaneView> = emptyList()

    /** Whether the session has tabs and every one of them is quiet. */
    val allQuiet: Boolean get() = bindings.isNotEmpty() && bindings.all { it.quiet }

    /**
     * Binds [view] to window [windowId], or to a window that has no tab yet when null.
     * Unless [shown], its panes wait for [show] before they are captured, paused with
     * [pauseHiddenOutput] on.
     */
    fun attach(view: TmuxPaneView, windowId: Int?, shown: Boolean, pauseHiddenOutput: Boolean) {
        val binding = TmuxWindowBinding(view, shown, pauseHiddenOutput)
        bindings += binding
        if (windowId == null) {
            if (attached()) listWindows()
            return
        }
        opening -= windowId
        bindTo(binding, windowId)
        if (!attached()) return
        // A window missing from the last list may be new; listing again closes the tab if it is gone.
        val window = windows[windowId]
        if (window == null) {
            listWindows()
        } else {
            orderTabs()
            showLayout(binding, window.layout, window.paneId, window.pids)
        }
    }

    fun detach(view: TmuxPaneView) {
        bindings.filter { it.view === view }.forEach { binding ->
            bindings -= binding
            // The window may get another tab, which must receive its output.
            resume(binding, binding.paused)
        }
        if (focused === view) focused = null
    }

    /** [view]'s tab is now the active one, or none of this session's tabs is when null. */
    fun focus(view: TmuxPaneView?) {
        focused = view
        selectFocused()
    }

    /**
     * Makes the active tab's window tmux's current one, which tmux then sizes to this client.
     * tmux keeps one current window per session, shared by every client attached to it, so
     * another client on the same session follows along, as it would after `select-window`
     * typed there.
     */
    fun selectFocused() {
        if (!attached()) return
        val windowId = bindings.firstOrNull { it.view === focused }?.windowId ?: return
        link.send(TmuxControlCommands.selectWindow(windowId), focusReports.selecting(windowId))
    }

    /** The window [view] shows, and its active pane, or null before tmux reported them. */
    fun windowOf(view: TmuxPaneView): Pair<Int, Int>? {
        val binding = bindings.firstOrNull { it.view === view } ?: return null
        return (binding.windowId ?: return null) to (binding.activePane ?: return null)
    }

    /** Whether pane [paneId] is in the window [view] shows, also while a zoomed pane covers it. */
    fun has(view: TmuxPaneView, paneId: Int): Boolean = bindings.any { it.view === view && it.has(paneId) }

    /** The user picked pane [paneId] in [view]'s window; tmux reports the change back, which then changes nothing. */
    fun selectPane(view: TmuxPaneView, paneId: Int) {
        val binding = bindings.firstOrNull { it.view === view && it.shows(paneId) } ?: return
        binding.activePane = paneId
        link.send(TmuxControlCommands.selectPane(paneId))
    }

    /**
     * Pauses the panes of [view]'s window while [quiet] with [pauseHiddenOutput] on, so
     * tmux stops sending their output, then resumes and captures them again.
     */
    fun setQuiet(view: TmuxPaneView, quiet: Boolean, pauseHiddenOutput: Boolean) {
        val binding = bindings.firstOrNull { it.view === view } ?: return
        changeHold(binding) {
            binding.quiet = quiet
            binding.pauseHiddenOutput = pauseHiddenOutput
        }
    }

    /** Something showed [view]'s tab for the first time: its panes resume and are captured. */
    fun show(view: TmuxPaneView) {
        val binding = bindings.firstOrNull { it.view === view } ?: return
        if (binding.shown) return
        changeHold(binding) { binding.shown = true }
    }

    /**
     * Runs [change], then pauses the binding's panes if it holds them now, or resumes them
     * if it let them go, and captures them if the tab has been shown.
     */
    private fun changeHold(binding: TmuxWindowBinding, change: () -> Unit) {
        val before = binding.held to binding.shown
        change()
        if (binding.held to binding.shown == before) return
        val layout = binding.layout ?: return
        val activePane = binding.activePane ?: return
        if (binding.held) {
            layout.paneIds.forEach { pause(binding, it) }
            return
        }
        if (!attached()) return
        binding.captured -= binding.paused
        resume(binding, binding.paused)
        showLayout(binding, layout, activePane)
    }

    /** This client created window [windowId]: its tab becomes the active one. */
    fun created(windowId: Int) {
        val bound = bindings.firstOrNull { it.windowId == windowId }
        if (bound != null) tabs.select(bound.view) else requested += windowId
    }

    /**
     * tmux left control mode. A tab that stays open takes whichever window is the
     * active one if it attaches again, since the window it showed may be gone by then.
     */
    fun forgetWindows() {
        forgetPanes()
        bindings.forEach {
            it.windowId = null
            it.focusHeard = null
        }
        opening.clear()
        requested.clear()
        order = emptyList()
    }

    /** Window [windowId] is now called [name]. */
    fun windowRenamed(windowId: Int, name: String) {
        val window = windows[windowId] ?: return
        windows = windows + (windowId to window.copy(name = name))
        bindings.filter { it.windowId == windowId }.forEach { it.nameAfter(windows[windowId], tabs) }
    }

    /**
     * After a reconnect, or once tmux shows another session, every pane is captured again,
     * and laid out only from a list of windows asked for from now on, which comes after tmux
     * has said which session this is.
     */
    fun forgetPanes() {
        generation++
        windows = emptyMap()
        bindings.forEach { binding ->
            binding.layout?.paneIds?.forEach(binding.view::outputSkipped)
            binding.layout = null
            binding.activePane = null
            binding.pids = emptyMap()
            binding.captured.clear()
            binding.paused.clear()
        }
        captures.clear()
        early.clear()
        focusReports.forgetCurrentWindow()
    }

    fun output(paneId: Int, data: ByteArray) {
        val binding = bindings.firstOrNull { it.has(paneId) }
        if (binding == null) {
            early.add(paneId, data)
            return
        }
        val view = binding.view
        val drawn = binding.shown && binding.shows(paneId) && !captures.pending(paneId)
        if (drawn) view.paneOutput(paneId, data) else view.scanOutput(paneId, data)
    }

    /**
     * tmux paused [paneId], dropping its output, so the pane is captured again after it
     * continues. A held tab's pane stays paused, as when this client paused it.
     */
    fun paused(paneId: Int) {
        val binding = bindings.firstOrNull { it.has(paneId) }
        if (binding?.held == true) {
            binding.paused += paneId
            return
        }
        link.send(TmuxControlCommands.continuePane(paneId))
        if (binding == null) {
            early.skip(paneId)
            return
        }
        binding.view.outputSkipped(paneId)
        if (binding.shown && binding.shows(paneId)) captures.seed(paneId)
    }

    /**
     * Window [windowId] now shows the layout [visible], and has the panes of [full], as
     * [TmuxLayout.parse] reads them. tmux may say so before which session this is, as when
     * another client resizes the window meanwhile. The list asked for after that has it too.
     */
    fun layoutChanged(windowId: Int, visible: String, full: String) {
        if (!attached()) return
        val binding = bindings.firstOrNull { it.windowId == windowId } ?: return
        val parsed = TmuxLayout.parse(visible, full)
        // Only a new list reports the process of a new pane, and which pane is active now.
        val activePane = binding.activePane?.takeIf { parsed?.pane(it) != null }
        if (parsed == null || activePane == null || !binding.pids.keys.containsAll(parsed.paneIds)) {
            listWindows()
            return
        }
        windows[windowId]?.let { windows = windows + (windowId to it.copy(layout = parsed)) }
        showLayout(binding, parsed, activePane)
    }

    fun listWindows() {
        val asked = generation
        link.send(TmuxWindow.LIST) { reply ->
            if (asked == generation && !reply.failed) applyWindows(TmuxWindow.parse(reply.lines))
        }
    }

    /**
     * Matches the tabs to the session's [list] of windows, in window order: closes,
     * binds, opens, and captures as needed, and orders the tabs as the windows are.
     */
    private fun applyWindows(list: List<TmuxWindow>) {
        windows = list.associateBy { it.id }
        early.keepOnly(list.flatMap { it.layout.paneIds }.toSet())
        list.firstOrNull { it.active }?.let { focusReports.windowChanged(it.id) }
        // A pane moved to another window must send its output there, also when its old window closed.
        bindings.forEach { resume(it, it.paused - windows[it.windowId]?.layout?.paneIds.orEmpty()) }
        bindings.filter { binding -> binding.windowId.let { it != null && it !in windows } }.forEach { binding ->
            bindings -= binding
            tabs.close(binding.view)
        }
        val free = list.filter { window -> bindings.none { it.windowId == window.id } && window.id !in opening }
            .toMutableList()
        bindings.filter { it.windowId == null }.forEach { binding ->
            // A tab without a window, as on the first attach, shows the window tmux shows.
            val window = free.firstOrNull { it.active } ?: free.firstOrNull()
            window?.let {
                free -= it
                bindTo(binding, it.id)
            }
        }
        // With every tab gone, as after switching sessions, the active window's tab takes over.
        val replacing = bindings.isEmpty()
        free.forEach { window ->
            opening += window.id
            tabs.open(window.id, select = requested.remove(window.id) || (replacing && window.active))
        }
        bindings.forEach { it.nameAfter(windows[it.windowId], tabs) }
        orderTabs()
        bindings.forEach { binding ->
            windows[binding.windowId]?.let { showLayout(binding, it.layout, it.paneId, it.pids) }
        }
    }

    private fun bindTo(binding: TmuxWindowBinding, windowId: Int) {
        binding.windowId = windowId
        binding.view.bindWindow(windowId)
        binding.nameAfter(windows[windowId], tabs)
        if (binding.view === focused) selectFocused()
    }

    /** Puts the tabs in the order of their windows' numbers, when that changed. */
    private fun orderTabs() {
        val sorted = bindings.mapNotNull { binding -> windows[binding.windowId]?.let { it.index to binding.view } }
            .sortedBy { it.first }
            .map { it.second }
        if (sorted.size < 2 || sorted == order) return
        order = sorted
        tabs.order(sorted)
    }

    /** Shows [layout] in the binding's tab, and captures each pane that is new or changed size once the tab has been shown. */
    private fun showLayout(
        binding: TmuxWindowBinding,
        layout: TmuxWindowLayout,
        activePane: Int,
        pids: Map<Int, Int> = binding.pids,
    ) {
        if (layout != binding.layout || activePane != binding.activePane || pids != binding.pids) {
            binding.layout = layout
            binding.activePane = activePane
            binding.pids = pids
            binding.view.showLayout(layout, activePane, pids)
        }
        // A covered pane is captured again once it shows.
        binding.captured.keys.retainAll(layout.panes.map { it.paneId }.toSet())
        // A pane moved to another window must send its output there.
        resume(binding, binding.paused - layout.paneIds)
        if (binding.held) layout.paneIds.forEach { pause(binding, it) }
        layout.panes.forEach { pane ->
            if (!binding.held && binding.shown && binding.captured[pane.paneId] != pane.size) {
                val old = binding.captured.put(pane.paneId, pane.size)
                // A pane whose full capture hasn't landed has no terminal to keep yet.
                val kept = old != null && old.cols == pane.size.cols && !captures.pendingFull(pane.paneId)
                if (kept) captures.resize(pane.paneId, old, pane.size) else captures.seed(pane.paneId)
            }
        }
        layout.paneIds.forEach { early.moveTo(binding.view, it) }
    }

    /** Pauses pane [paneId] of [binding]'s held tab, unless it already is. */
    private fun pause(binding: TmuxWindowBinding, paneId: Int) {
        if (!attached() || !binding.paused.add(paneId)) return
        link.send(TmuxControlCommands.pausePane(paneId))
    }

    /** Has tmux send the output of [binding]'s paused [paneIds] again. */
    private fun resume(binding: TmuxWindowBinding, paneIds: Set<Int>) {
        val resumed = paneIds.toList()
        binding.paused -= resumed
        resumed.forEach(binding.view::outputSkipped)
        if (attached()) resumed.forEach { link.send(TmuxControlCommands.continuePane(it)) }
    }
}
