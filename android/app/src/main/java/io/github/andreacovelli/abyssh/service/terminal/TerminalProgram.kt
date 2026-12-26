package io.github.andreacovelli.abyssh.service.terminal

/**
 * What posted a notification, which reports about it go back to: whatever runs in a tab's
 * only terminal, or in tmux pane [pane], under the [TabConnection.runId] [runId].
 */
internal data class TerminalProgram(val runId: String, val pane: TmuxPaneProcess? = null)

/**
 * The process [pid] that tmux started in pane [paneId], or null when tmux didn't say.
 * Respawning the pane starts another.
 */
internal data class TmuxPaneProcess(val paneId: Int, val pid: Int?)
