package io.github.andreacovelli.abyssh.service.terminal

import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxControlEvent

/**
 * Tells the programs in the session's windows that their tab gained or lost the focus.
 * With its `focus-events` option on, tmux itself tells the programs when the session's
 * current window changes, so this keeps track of what each window heard and passes on
 * only what is news to it. A report waits until the window's active pane [isCurrent],
 * since only then does its terminal know whether the program wants focus events. Runs on
 * the control session's thread.
 */
internal class TmuxFocusReports(
    private val bindings: List<TmuxWindowBinding>,
    private val isCurrent: (TmuxWindowBinding) -> Boolean,
) {
    /** Whether tmux's `focus-events` option is on. */
    var fromTmux = false

    // The session's current window, or null while tmux hasn't said.
    private var currentWindow: Int? = null

    // The last select-window this client sent, until tmux answers it. What tmux says about
    // the current window before then is older than the select.
    private var unanswered: Any? = null

    // The tabs whose windows tmux tells about the focus only if an unanswered select succeeds.
    private val assumed = mutableSetOf<TmuxWindowBinding>()

    /** [view]'s tab gained or lost the app's focus. */
    fun report(view: TmuxPaneView, focused: Boolean) {
        val binding = bindings.firstOrNull { it.view === view } ?: return
        binding.focusReport = focused
        settle(binding)
    }

    /** Passes on [binding]'s waiting report, if its active pane is current by now. */
    fun settle(binding: TmuxWindowBinding) {
        val focused = binding.focusReport ?: return
        if (!isCurrent(binding)) return
        // The report waits on while tmux may yet refuse the select it counts on.
        if (binding.focusHeard == focused && binding in assumed) return
        binding.focusReport = null
        if (binding.focusHeard == focused) return
        binding.focusHeard = focused
        binding.view.sendFocus(focused)
    }

    /** This client is about to select window [windowId]. Returns what to do with tmux's reply. */
    fun selecting(windowId: Int): (TmuxControlEvent.Reply) -> Unit {
        assumed += moveTo(windowId)
        val select = Any()
        unanswered = select
        return { reply ->
            if (unanswered === select) {
                val told = bindings.filter { it in assumed }
                if (reply.failed) {
                    forgetCurrentWindow()
                } else {
                    unanswered = null
                    assumed.clear()
                }
                told.forEach(::settle)
            }
        }
    }

    /** tmux says that [windowId] is the session's current window. */
    fun windowChanged(windowId: Int) {
        if (unanswered == null) moveTo(windowId)
    }

    /** The current window is unknown, as after attaching anew, perhaps to another session, or a failed select. */
    fun forgetCurrentWindow() {
        currentWindow = null
        unanswered = null
        assumed.forEach { it.focusHeard = null }
        assumed.clear()
    }

    /** Makes [windowId] the current window, and returns the tabs whose windows tmux tells about it. */
    private fun moveTo(windowId: Int): List<TmuxWindowBinding> {
        val previous = currentWindow
        currentWindow = windowId
        if (!fromTmux || previous == null || previous == windowId) return emptyList()
        val told = bindings.filter { it.windowId == previous || it.windowId == windowId }
        told.forEach { it.focusHeard = it.windowId == windowId }
        return told
    }
}
