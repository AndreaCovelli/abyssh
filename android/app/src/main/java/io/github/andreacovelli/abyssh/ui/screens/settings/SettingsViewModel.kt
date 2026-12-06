package io.github.andreacovelli.abyssh.ui.screens.settings

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import io.github.andreacovelli.abyssh.data.repository.SettingsRepository
import io.github.andreacovelli.abyssh.model.EchoPredictionMode
import io.github.andreacovelli.abyssh.ui.screens.terminal.TerminalTabMode
import io.github.andreacovelli.abyssh.ui.terminal.AccessoryBarPositions
import io.github.andreacovelli.abyssh.ui.terminal.DEFAULT_WORD_SEPARATORS
import io.github.andreacovelli.abyssh.ui.terminal.ShortcutMenuLayout
import io.github.andreacovelli.abyssh.ui.terminal.TerminalCustomKeyGroup
import io.github.andreacovelli.abyssh.ui.theme.ThemeMode
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

/** Appearance and security settings shown on the General tab. */
data class GeneralSettingsState(
    val darkThemeName: String = SettingsRepository.DEFAULT_THEME,
    val lightThemeName: String = SettingsRepository.DEFAULT_LIGHT_THEME,
    val themeMode: ThemeMode = SettingsRepository.DEFAULT_THEME_MODE,
    val pureBlack: Boolean = false,
    val fontName: String = SettingsRepository.DEFAULT_FONT,
    val appLockEnabled: Boolean = false,
    val requireAuthOnConnect: Boolean = false,
    val showKeyboardWithPhysicalKeyboard: Boolean = false,
)

/** Terminal behavior settings shown on the Terminal tab. */
data class TerminalSettingsState(
    val fontSize: Float = SettingsRepository.DEFAULT_TERMINAL_FONT_SIZE,
    val scrollbackMb: Int = SettingsRepository.DEFAULT_TERMINAL_SCROLLBACK_MB,
    val tabMode: TerminalTabMode = TerminalTabMode.Classic,
    val accessoryLayoutIds: List<String> = emptyList(),
    val accessoryBarSingleRow: Boolean = false,
    val accessoryBarPositions: AccessoryBarPositions = AccessoryBarPositions(),
    val customKeyGroups: List<TerminalCustomKeyGroup> = emptyList(),
    val showCustomActionsFab: Boolean = false,
    val builtinShortcuts: Map<String, String> = emptyMap(),
    val shortcutMenuLayout: ShortcutMenuLayout = ShortcutMenuLayout(),
    val localShellEnabled: Boolean = true,
    val remoteClipboardWriteEnabled: Boolean = true,
    val ctrlVPastes: Boolean = true,
    val tmuxPrefixKeys: Boolean = false,
    val volumeKeysAsArrows: Boolean = false,
    val keepScreenAwake: Boolean = false,
    val pauseHiddenOutput: Boolean = false,
    val matchDisplayRefreshRate: Boolean = false,
    val hideScreenContents: Boolean = false,
    val disableAutocorrect: Boolean = true,
    val swipeTyping: Boolean = false,
    val echoPrediction: EchoPredictionMode = EchoPredictionMode.Default,
    val text: TerminalTextState = TerminalTextState(),
)

/** How the terminal treats its text, from [io.github.andreacovelli.abyssh.data.repository.TerminalTextSettings]. */
data class TerminalTextState(
    val wordSeparators: String = DEFAULT_WORD_SEPARATORS,
    val ligatures: Boolean = false,
    val cursorBlink: Boolean = false,
)

data class SettingsUiState(
    val general: GeneralSettingsState = GeneralSettingsState(),
    val terminal: TerminalSettingsState = TerminalSettingsState(),
)

class SettingsViewModel(
    private val settings: SettingsRepository,
) : ViewModel() {
    val theme = settings.theme
    val keyboard = settings.keyboard
    val text = settings.text
    val shortcutMenu = settings.shortcutMenu
    val accessoryBar = settings.accessoryBar

    val uiState: StateFlow<SettingsUiState> =
        // Every source is a StateFlow, so each emission rebuilds the state from their
        // current values rather than threading twenty typed arguments through combine.
        combine(
            listOf(
                settings.theme.darkThemeName, settings.theme.lightThemeName, settings.theme.mode, settings.theme.pureBlack,
                settings.fontName,
                settings.appLockEnabled, settings.requireAuthOnConnect, settings.terminalFontSize,
                settings.terminalScrollbackMb,
                settings.terminalTabMode, settings.accessoryLayoutIds, settings.accessoryBarSingleRow,
                settings.accessoryBar.positions,
                settings.terminalCustomKeyGroups, settings.showCustomActionsFab, settings.builtinShortcuts,
                settings.shortcutMenu.layout,
                settings.localShellEnabled, settings.remoteClipboardWriteEnabled, settings.ctrlVPastes,
                settings.tmuxPrefixKeys,
                settings.keepScreenAwake, settings.pauseHiddenOutput, settings.matchDisplayRefreshRate,
                settings.hideScreenContents,
                settings.keyboard.disableAutocorrect, settings.keyboard.swipeTyping, settings.keyboard.echoPrediction,
                settings.volumeKeysAsArrows, settings.keyboard.showWithPhysicalKeyboard,
                settings.text.wordSeparators, settings.text.ligatures, settings.text.cursorBlink,
            ),
        ) { currentState() }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), currentState())

    private fun currentState() = SettingsUiState(
        general = GeneralSettingsState(
            darkThemeName = settings.theme.darkThemeName.value,
            lightThemeName = settings.theme.lightThemeName.value,
            themeMode = settings.theme.mode.value,
            pureBlack = settings.theme.pureBlack.value,
            fontName = settings.fontName.value,
            appLockEnabled = settings.appLockEnabled.value,
            requireAuthOnConnect = settings.requireAuthOnConnect.value,
            showKeyboardWithPhysicalKeyboard = settings.keyboard.showWithPhysicalKeyboard.value,
        ),
        terminal = TerminalSettingsState(
            fontSize = settings.terminalFontSize.value,
            scrollbackMb = settings.terminalScrollbackMb.value,
            tabMode = settings.terminalTabMode.value,
            accessoryLayoutIds = settings.accessoryLayoutIds.value,
            accessoryBarSingleRow = settings.accessoryBarSingleRow.value,
            accessoryBarPositions = settings.accessoryBar.positions.value,
            customKeyGroups = settings.terminalCustomKeyGroups.value,
            showCustomActionsFab = settings.showCustomActionsFab.value,
            builtinShortcuts = settings.builtinShortcuts.value,
            shortcutMenuLayout = settings.shortcutMenu.layout.value,
            localShellEnabled = settings.localShellEnabled.value,
            remoteClipboardWriteEnabled = settings.remoteClipboardWriteEnabled.value,
            ctrlVPastes = settings.ctrlVPastes.value,
            tmuxPrefixKeys = settings.tmuxPrefixKeys.value,
            volumeKeysAsArrows = settings.volumeKeysAsArrows.value,
            keepScreenAwake = settings.keepScreenAwake.value,
            pauseHiddenOutput = settings.pauseHiddenOutput.value,
            matchDisplayRefreshRate = settings.matchDisplayRefreshRate.value,
            hideScreenContents = settings.hideScreenContents.value,
            disableAutocorrect = settings.keyboard.disableAutocorrect.value,
            swipeTyping = settings.keyboard.swipeTyping.value,
            echoPrediction = settings.keyboard.echoPrediction.value,
            text = TerminalTextState(
                wordSeparators = settings.text.wordSeparators.value,
                ligatures = settings.text.ligatures.value,
                cursorBlink = settings.text.cursorBlink.value,
            ),
        ),
    )

    fun setFont(name: String) = settings.setFont(name)
    fun setAppLockEnabled(enabled: Boolean) = settings.setAppLockEnabled(enabled)
    fun setRequireAuthOnConnect(enabled: Boolean) = settings.setRequireAuthOnConnect(enabled)

    fun setFontSize(sizeSp: Float) = settings.setTerminalFontSize(sizeSp)
    fun setScrollbackMb(megabytes: Int) = settings.setTerminalScrollbackMb(megabytes)
    fun setTabMode(mode: TerminalTabMode) = settings.setTerminalTabMode(mode)
    fun setAccessoryLayout(ids: List<String>) = settings.setAccessoryLayoutIds(ids)
    fun setAccessoryBarSingleRow(enabled: Boolean) = settings.setAccessoryBarSingleRow(enabled)
    fun setCustomKeyGroups(groups: List<TerminalCustomKeyGroup>) = settings.setTerminalCustomKeyGroups(groups)
    fun setShowCustomActionsFab(visible: Boolean) = settings.setShowCustomActionsFab(visible)
    fun setBuiltinShortcuts(shortcuts: Map<String, String>) = settings.setBuiltinShortcuts(shortcuts)
    fun setLocalShellEnabled(enabled: Boolean) = settings.setLocalShellEnabled(enabled)
    fun setRemoteClipboardWriteEnabled(enabled: Boolean) = settings.setRemoteClipboardWriteEnabled(enabled)
    fun setKeepScreenAwake(enabled: Boolean) = settings.setKeepScreenAwake(enabled)
    fun setMatchDisplayRefreshRate(enabled: Boolean) = settings.setMatchDisplayRefreshRate(enabled)
    fun setHideScreenContents(enabled: Boolean) = settings.setHideScreenContents(enabled)
    fun setCtrlVPastes(enabled: Boolean) = settings.setCtrlVPastes(enabled)
    fun setTmuxPrefixKeys(enabled: Boolean) = settings.setTmuxPrefixKeys(enabled)
    fun setVolumeKeysAsArrows(enabled: Boolean) = settings.setVolumeKeysAsArrows(enabled)
    fun setPauseHiddenOutput(enabled: Boolean) = settings.setPauseHiddenOutput(enabled)

    companion object {
        fun factory(application: Application): ViewModelProvider.Factory =
            object : ViewModelProvider.Factory {
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    if (modelClass.isAssignableFrom(SettingsViewModel::class.java)) {
                        @Suppress("UNCHECKED_CAST")
                        return SettingsViewModel(SettingsRepository.getInstance(application)) as T
                    }
                    throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
                }
            }
    }
}
