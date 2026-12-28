package io.github.andreacovelli.abyssh.service.terminal

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * What the user pays a tab that is on screen. The setters take effect in order with the
 * tab's output, on its session thread, [dispatcher], where [paidTo] must run.
 */
internal class TabAttention(private val scope: CoroutineScope, private val dispatcher: CoroutineDispatcher) {
    private var hasFocus = false
    private var isCovered = false

    fun setFocused(focused: Boolean) {
        scope.launch(dispatcher) { hasFocus = focused }
    }

    /** Something that isn't one of the tab's viewers, such as the file browser, now hides its terminal, or no longer does. */
    fun setCovered(covered: Boolean) {
        scope.launch(dispatcher) { isCovered = covered }
    }

    /** The attention one of the tab's terminals gets, which [getsKeys] when it is the active pane. */
    fun paidTo(getsKeys: Boolean): TerminalAttention = when {
        isCovered -> TerminalAttention.Hidden
        hasFocus && getsKeys -> TerminalAttention.Focused
        else -> TerminalAttention.Visible
    }
}
