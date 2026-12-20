package io.github.andreacovelli.abyssh.ui.screens.terminal

import android.app.Activity
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.AutoClearFocusBehavior
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.andreacovelli.abyssh.data.repository.SettingsRepository
import io.github.andreacovelli.abyssh.ui.components.OnScreenKeyboardPolicy
import io.github.andreacovelli.abyssh.ui.components.findActivity
import io.github.andreacovelli.abyssh.ui.screens.files.ConnectionTab
import io.github.andreacovelli.abyssh.ui.terminal.AbysshKeyBindings
import io.github.andreacovelli.abyssh.ui.terminal.AccessoryBarPositions
import io.github.andreacovelli.abyssh.ui.terminal.BuiltinCommand
import io.github.andreacovelli.abyssh.ui.terminal.ResolvedAccessoryEntry
import io.github.andreacovelli.abyssh.ui.terminal.ShortcutMenuLayout
import io.github.andreacovelli.abyssh.ui.terminal.TerminalAccessoryLayoutStore
import io.github.andreacovelli.abyssh.ui.terminal.TerminalCustomKeyGroup
import io.github.andreacovelli.abyssh.ui.theme.GhosttyTheme
import io.github.andreacovelli.abyssh.ui.theme.GhosttyThemeRegistry
import io.github.andreacovelli.abyssh.ui.theme.resolveActiveThemeName
import io.github.andreacovelli.abyssh.ui.theme.withPureBlack

/** The settings the terminal screen reads, collected in one place. */
@Immutable
internal data class TerminalUiSettings(
    val ghosttyTheme: GhosttyTheme?,
    val tabMode: TerminalTabMode,
    val accessoryLayout: List<ResolvedAccessoryEntry>,
    val singleRowAccessoryBar: Boolean,
    val accessoryBarPositions: AccessoryBarPositions,
    val customKeyGroups: List<TerminalCustomKeyGroup>,
    val builtinShortcuts: Map<String, String>,
    val shortcutMenuLayout: ShortcutMenuLayout,
    val keepScreenAwake: Boolean,
    val disableAutocorrect: Boolean,
    val swipeTyping: Boolean,
    val volumeKeysAsArrows: Boolean,
    val usesOnScreenKeyboard: Boolean,
    /** Whether a physical keyboard keeps the on-screen one away unless asked for. */
    val keyboardKeptAway: Boolean,
    /** Whether the user asked for the on-screen keyboard beside a physical one. */
    val keyboardOnDemand: Boolean,
    val ctrlVPastes: Boolean,
    val tmuxPrefixKeys: Boolean,
    val showCustomActionsFab: Boolean,
    val wordSeparators: String,
    val ligatures: Boolean,
    val cursorBlink: Boolean,
)

@Composable
internal fun rememberTerminalUiSettings(repo: SettingsRepository): TerminalUiSettings {
    val context = LocalContext.current
    val darkThemeName by repo.theme.darkThemeName.collectAsStateWithLifecycle()
    val themeMode by repo.theme.mode.collectAsStateWithLifecycle()
    val lightThemeName by repo.theme.lightThemeName.collectAsStateWithLifecycle()
    val themeName = resolveActiveThemeName(themeMode, darkThemeName, lightThemeName)
    val pureBlack by repo.theme.pureBlack.collectAsStateWithLifecycle()
    val ghosttyTheme = remember(context, themeName, pureBlack) {
        GhosttyThemeRegistry.getTheme(context, themeName)?.let { if (pureBlack) it.withPureBlack() else it }
    }
    val tabMode by repo.terminalTabMode.collectAsStateWithLifecycle()
    val layoutIds by repo.accessoryLayoutIds.collectAsStateWithLifecycle()
    val accessoryLayout = remember(layoutIds) { TerminalAccessoryLayoutStore.resolveSelectedLayout(layoutIds) }
    val singleRow by repo.accessoryBarSingleRow.collectAsStateWithLifecycle()
    val barPositions by repo.accessoryBar.positions.collectAsStateWithLifecycle()
    val customKeyGroups by repo.terminalCustomKeyGroups.collectAsStateWithLifecycle()
    val builtinShortcuts by repo.builtinShortcuts.collectAsStateWithLifecycle()
    val shortcutMenuLayout by repo.shortcutMenu.layout.collectAsStateWithLifecycle()
    val keepScreenAwake by repo.keepScreenAwake.collectAsStateWithLifecycle()
    val disableAutocorrect by repo.keyboard.disableAutocorrect.collectAsStateWithLifecycle()
    val swipeTyping by repo.keyboard.swipeTyping.collectAsStateWithLifecycle()
    val volumeKeysAsArrows by repo.volumeKeysAsArrows.collectAsStateWithLifecycle()
    val keyboardPolicy = remember(context) { OnScreenKeyboardPolicy.getInstance(context) }
    val keyboardSuppressed by keyboardPolicy.suppressed.collectAsStateWithLifecycle()
    val keyboardKeptAway by keyboardPolicy.keepsKeyboardAway.collectAsStateWithLifecycle()
    val keyboardOnDemand by keyboardPolicy.onDemandActive.collectAsStateWithLifecycle()
    val ctrlVPastes by repo.ctrlVPastes.collectAsStateWithLifecycle()
    val tmuxPrefixKeys by repo.tmuxPrefixKeys.collectAsStateWithLifecycle()
    val showCustomActionsFab by repo.showCustomActionsFab.collectAsStateWithLifecycle()
    val wordSeparators by repo.text.wordSeparators.collectAsStateWithLifecycle()
    val ligatures by repo.text.ligatures.collectAsStateWithLifecycle()
    val cursorBlink by repo.text.cursorBlink.collectAsStateWithLifecycle()
    return TerminalUiSettings(
        ghosttyTheme = ghosttyTheme,
        tabMode = tabMode,
        accessoryLayout = accessoryLayout,
        singleRowAccessoryBar = singleRow,
        accessoryBarPositions = barPositions,
        customKeyGroups = customKeyGroups,
        builtinShortcuts = builtinShortcuts,
        shortcutMenuLayout = shortcutMenuLayout,
        keepScreenAwake = keepScreenAwake,
        disableAutocorrect = disableAutocorrect,
        swipeTyping = swipeTyping,
        volumeKeysAsArrows = volumeKeysAsArrows,
        usesOnScreenKeyboard = !keyboardSuppressed,
        keyboardKeptAway = keyboardKeptAway,
        keyboardOnDemand = keyboardOnDemand,
        ctrlVPastes = ctrlVPastes,
        tmuxPrefixKeys = tmuxPrefixKeys,
        showCustomActionsFab = showCustomActionsFab,
        wordSeparators = wordSeparators,
        ligatures = ligatures,
        cursorBlink = cursorBlink,
    )
}

@Composable
internal fun KeepScreenOnEffect(enabled: Boolean) {
    val view = LocalView.current
    DisposableEffect(enabled, view) {
        val window = view.context.findActivity<Activity>()?.window
        if (enabled) window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
}

/**
 * Keeps a mouse press on the terminal from clearing focus. Compose clears focus when a
 * mouse press lands outside the focused node, which here is the 1 dp input view, so every
 * click told the remote app the terminal lost focus until the button came up. Apps such as
 * Claude Code then dropped the drag selection made in between.
 */
@Composable
internal fun KeepFocusOnMouseClickEffect() {
    val view = LocalView.current
    DisposableEffect(view) {
        val host = view.parent as? ComposeView
        val previous = host?.autoClearFocusBehavior
        host?.autoClearFocusBehavior = AutoClearFocusBehavior.None
        onDispose { if (host != null && previous != null) host.autoClearFocusBehavior = previous }
    }
}

/**
 * The shortcut prefix bindings: builtin commands and custom actions, in the menu's order.
 * [showsTerminal] says whether a session's terminal is on screen to type into.
 */
@Composable
internal fun rememberAbysshKeys(
    vm: TerminalViewModel,
    repo: SettingsRepository,
    settings: TerminalUiSettings,
    overlay: TerminalOverlayState,
    endSession: TerminalEndSession,
    showsTerminal: Boolean,
    onOpenSettings: () -> Unit,
): AbysshKeyBindings {
    val openSettings by rememberUpdatedState(onOpenSettings)
    val context = LocalContext.current
    val activeTab by vm.activeTab.collectAsStateWithLifecycle()
    // The tmux window commands are in the menu only while the active tab shows a tmux window.
    val showsTmuxWindow = activeTab?.spec?.usesTmuxControlMode == true
    return remember(
        vm,
        endSession,
        settings.tabMode,
        settings.customKeyGroups,
        settings.builtinShortcuts,
        settings.shortcutMenuLayout,
        settings.showCustomActionsFab,
        settings.keyboardKeptAway,
        showsTerminal,
        showsTmuxWindow,
    ) {
        val keyboardPolicy = OnScreenKeyboardPolicy.getInstance(context)
        val handlers = mapOf<BuiltinCommand, () -> Unit>(
            BuiltinCommand.Tabs to { overlay.openSwitcher(settings.tabMode) },
            BuiltinCommand.NewTab to {
                vm.duplicateTab()
                vm.files.selectPane(ConnectionTab.Terminal)
            },
            // Closes the tab as the tab strip does; a tmux window's tab detaches its session.
            BuiltinCommand.Close to { vm.activeTabId.value?.let(endSession::requestClose) },
            BuiltinCommand.Actions to { repo.setShowCustomActionsFab(!settings.showCustomActionsFab) },
            BuiltinCommand.Settings to { openSettings() },
            BuiltinCommand.Search to {
                vm.files.selectPane(ConnectionTab.Terminal)
                vm.search.open()
            },
            BuiltinCommand.Zoom to {
                vm.files.selectPane(ConnectionTab.Terminal)
                overlay.zoom.toggle()
            },
            BuiltinCommand.PreviousPrompt to { vm.input.scrollToPrompt(-1) },
            BuiltinCommand.NextPrompt to { vm.input.scrollToPrompt(1) },
        ) +
            (if (showsTmuxWindow) tmuxCommandHandlers(vm, overlay) else emptyMap()) +
            // Without a physical keyboard, tapping the terminal brings the on-screen one.
            // Without a terminal, as when the session is closed, nothing would take the
            // keyboard, and the override would stay on.
            if (settings.keyboardKeptAway && showsTerminal) {
                mapOf(
                    BuiltinCommand.Keyboard to {
                        vm.files.selectPane(ConnectionTab.Terminal)
                        keyboardPolicy.toggleOnDemand()
                    },
                )
            } else {
                emptyMap()
            }
        AbysshKeyBindings.build(
            builtinShortcuts = settings.builtinShortcuts,
            builtinCommandHandlers = handlers.mapValues { (command, run) -> closingSwitcher(overlay, command, run) },
            customGroups = settings.customKeyGroups,
            onDispatchAction = { action ->
                overlay.closeSwitcher()
                vm.input.sendCustomAction(action)
            },
            onSelectAmongActions = { actions ->
                overlay.closeSwitcher()
                overlay.fabFilteredActions = actions
            },
            menuLayout = settings.shortcutMenuLayout,
        )
    }
}

/**
 * Closes an open tab switcher before [run], so the command's result shows in the
 * terminal. Tabs only closes it, and the commands that close a tab leave it open to
 * manage the rest.
 */
internal fun closingSwitcher(overlay: TerminalOverlayState, command: BuiltinCommand, run: () -> Unit): () -> Unit =
    when (command) {
        BuiltinCommand.Close, BuiltinCommand.KillWindow -> run

        BuiltinCommand.Tabs -> {
            { if (overlay.isSwitcherOpen) overlay.closeSwitcher() else run() }
        }

        else -> {
            {
                overlay.closeSwitcher()
                run()
            }
        }
    }
