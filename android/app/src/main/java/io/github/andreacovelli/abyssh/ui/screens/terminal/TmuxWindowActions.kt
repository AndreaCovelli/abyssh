package io.github.andreacovelli.abyssh.ui.screens.terminal

import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import io.github.andreacovelli.abyssh.R
import io.github.andreacovelli.abyssh.service.terminal.SessionState
import io.github.andreacovelli.abyssh.service.terminal.SessionStatus
import io.github.andreacovelli.abyssh.service.terminal.TabSession
import io.github.andreacovelli.abyssh.service.terminal.TmuxWindowAction
import io.github.andreacovelli.abyssh.ui.components.AbyssDialog
import io.github.andreacovelli.abyssh.ui.components.AbyssText
import io.github.andreacovelli.abyssh.ui.components.AbyssTextField
import io.github.andreacovelli.abyssh.ui.terminal.BuiltinCommand
import io.github.andreacovelli.abyssh.ui.theme.AbyssColors
import io.github.andreacovelli.abyssh.ui.theme.AbyssTypography
import kotlinx.coroutines.flow.first

/** What a tmux window command does: an action tmux runs, or null to rename the window, which asks for a name first. */
internal val TmuxWindowCommands: List<Pair<BuiltinCommand, TmuxWindowAction?>> = listOf(
    BuiltinCommand.SplitRight to TmuxWindowAction.SplitRight,
    BuiltinCommand.SplitDown to TmuxWindowAction.SplitDown,
    BuiltinCommand.ClosePane to TmuxWindowAction.ClosePane,
    BuiltinCommand.ZoomPane to TmuxWindowAction.ZoomPane,
    BuiltinCommand.KillWindow to TmuxWindowAction.KillWindow,
    BuiltinCommand.RenameWindow to null,
    BuiltinCommand.PreviousWindow to TmuxWindowAction.PreviousWindow,
    BuiltinCommand.NextWindow to TmuxWindowAction.NextWindow,
    BuiltinCommand.Detach to TmuxWindowAction.Detach,
)

/** The shortcut handlers for the tmux window commands, for a tab that shows a tmux window. */
internal fun tmuxCommandHandlers(
    vm: TerminalViewModel,
    overlay: TerminalOverlayState,
): Map<BuiltinCommand, () -> Unit> =
    TmuxWindowCommands.associate { (command, action) -> command to { runTmuxCommand(vm, overlay, action) } }

/**
 * Runs [action] on the active tab's tmux window. Asks for a new name when [action] is
 * null, and asks first before killing the window, which ends the programs in it. Either
 * dialog stays with that window when another tab becomes the active one, and closes when
 * the tab or its connection does. While tmux reconnects, it says to wait instead.
 */
internal fun runTmuxCommand(vm: TerminalViewModel, overlay: TerminalOverlayState, action: TmuxWindowAction?) {
    val tab = vm.activeTab.value ?: return
    fun ask(show: (TmuxWindowPrompt) -> Unit) =
        tmuxWindowPrompt(tab.id, tab.sessionState.value)?.let(show) ?: vm.sayToWaitForTmux()
    when (action) {
        null -> ask { overlay.renamingWindow = it }
        TmuxWindowAction.KillWindow -> ask { overlay.killingWindow = it }
        else -> vm.runTmuxAction(tab.id, action)
    }
}

/** What a dialog about the window of tab [tabId] in [state] asks about, or null while tmux isn't connected. */
internal fun tmuxWindowPrompt(tabId: String, state: SessionState): TmuxWindowPrompt? {
    if (state.status != SessionStatus.Connected) return null
    // The tab's title is the window's `index:name`.
    return TmuxWindowPrompt(tabId, name = state.title?.substringAfter(':').orEmpty())
}

/**
 * Runs [close] when the tab whose window [prompt] is about closes, or loses its connection:
 * it may show another window once it has one again.
 */
@Composable
private fun CloseWithWindow(prompt: TmuxWindowPrompt, tabs: List<TabSession>, close: () -> Unit) {
    val tab = tabs.firstOrNull { it.id == prompt.tabId }
    LaunchedEffect(tab) {
        tab?.sessionState?.first { it.status != SessionStatus.Connected }
        close()
    }
}

/** Asks for a tmux window's new name while [TerminalOverlayState.renamingWindow] is set. */
@Composable
internal fun TmuxRenameWindowDialog(vm: TerminalViewModel, overlay: TerminalOverlayState, tabs: List<TabSession>) {
    val window = overlay.renamingWindow ?: return
    var name by remember(window) { mutableStateOf(window.name) }
    val close = { overlay.renamingWindow = null }
    CloseWithWindow(window, tabs, close)
    val confirm = {
        if (name.isNotBlank()) vm.runTmuxAction(window.tabId, TmuxWindowAction.Rename(name))
        close()
    }
    AbyssDialog(
        title = stringResource(R.string.command_rename_window),
        confirmLabel = stringResource(R.string.action_rename),
        onConfirm = confirm,
        onDismiss = close,
    ) {
        AbyssTextField(
            value = name,
            onValueChange = { name = it },
            label = stringResource(R.string.tmux_window_name),
            singleLine = true,
            keyboardActions = KeyboardActions(onDone = { confirm() }),
        )
    }
}

/** Asks before killing a tmux window while [TerminalOverlayState.killingWindow] is set. */
@Composable
internal fun TmuxKillWindowDialog(vm: TerminalViewModel, overlay: TerminalOverlayState, tabs: List<TabSession>) {
    val window = overlay.killingWindow ?: return
    val close = { overlay.killingWindow = null }
    CloseWithWindow(window, tabs, close)
    AbyssDialog(
        title = stringResource(R.string.tmux_kill_window_title, window.name),
        confirmLabel = stringResource(R.string.command_kill_window),
        onConfirm = {
            vm.runTmuxAction(window.tabId, TmuxWindowAction.KillWindow)
            close()
        },
        onDismiss = close,
    ) {
        AbyssText(
            stringResource(R.string.tmux_kill_window_body),
            style = AbyssTypography.current.body,
            color = AbyssColors.current.textSecondary,
        )
    }
}
