package io.github.andreacovelli.abyssh.service.terminal

import io.github.andreacovelli.abyssh.R
import io.github.andreacovelli.abyssh.model.UiText
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/** Messages for the user about tabs, each shown once as a toast. */
class TerminalNotices {
    private val pending = MutableSharedFlow<UiText>(extraBufferCapacity = 4)
    val messages: SharedFlow<UiText> = pending.asSharedFlow()

    fun notify(notice: UiText) {
        pending.tryEmit(notice)
    }

    /** Says that what the user asked of a tmux window has to wait until tmux reconnects. */
    fun waitForTmux() = notify(UiText.Resource(R.string.tmux_action_needs_connection))
}
