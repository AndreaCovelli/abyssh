package io.github.andreacovelli.abyssh.ui.screens.terminal

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import io.github.andreacovelli.abyssh.R
import io.github.andreacovelli.abyssh.ui.components.AbyssCloseButton
import io.github.andreacovelli.abyssh.ui.components.AbyssIconButton
import io.github.andreacovelli.abyssh.ui.components.AbyssText
import io.github.andreacovelli.abyssh.ui.components.AbyssTextField
import io.github.andreacovelli.abyssh.ui.terminal.TerminalSearchState
import io.github.andreacovelli.abyssh.ui.theme.AbyssColors
import io.github.andreacovelli.abyssh.ui.theme.AbyssTypography

/**
 * Search bar shown above the terminal. Enter or ↑ goes to the next match up (older
 * output), Shift+Enter or ↓ goes down, Esc or Ctrl+Shift+F closes. The field takes focus
 * when the bar appears and again whenever [focusRequests] changes. It reports its focus
 * through [onFocusChanged], and shows the on-screen keyboard when [showKeyboard] turns
 * true while it has focus.
 */
@Composable
fun TerminalSearchBar(
    state: TerminalSearchState,
    onQueryChange: (String) -> Unit,
    onOlder: () -> Unit,
    onNewer: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    focusRequests: Int = 0,
    onFocusChanged: (Boolean) -> Unit = {},
    showKeyboard: Boolean = false,
) {
    val colors = AbyssColors.current
    val typography = AbyssTypography.current
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(focusRequests) { focusRequester.requestFocus() }
    var focused by remember { mutableStateOf(false) }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(showKeyboard) { if (showKeyboard && focused) keyboard?.show() }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(colors.surface)
            .padding(horizontal = 8.dp, vertical = 6.dp)
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (event.key) {
                    Key.Enter, Key.NumPadEnter -> {
                        if (event.isShiftPressed) onNewer() else onOlder()
                        true
                    }

                    Key.DirectionUp -> {
                        onOlder()
                        true
                    }

                    Key.DirectionDown -> {
                        onNewer()
                        true
                    }

                    Key.Escape -> {
                        onClose()
                        true
                    }

                    Key.F -> {
                        val searchShortcut = event.isCtrlPressed && event.isShiftPressed &&
                            !event.isAltPressed && !event.isMetaPressed
                        if (searchShortcut) onClose()
                        searchShortcut
                    }

                    else -> false
                }
            },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        AbyssTextField(
            value = state.query,
            onValueChange = onQueryChange,
            label = stringResource(R.string.palette_search),
            monospace = true,
            placeholder = stringResource(R.string.search_placeholder),
            singleLine = true,
            showLabel = false,
            autoFocus = false,
            modifier = Modifier
                .weight(1f)
                .focusRequester(focusRequester)
                .onFocusChanged {
                    focused = it.hasFocus
                    onFocusChanged(it.hasFocus)
                }
                .testTag("terminal_search_field"),
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false,
                imeAction = ImeAction.Search,
            ),
            keyboardActions = KeyboardActions(onSearch = { onOlder() }),
        )
        AbyssText(
            text = when {
                state.query.isEmpty() -> ""
                state.matches.isEmpty() -> stringResource(R.string.search_no_matches)
                state.capped -> stringResource(R.string.search_counter_capped, state.matchNumber, state.matches.size)
                else -> stringResource(R.string.search_counter, state.matchNumber, state.matches.size)
            },
            style = typography.labelSmall,
            color = if (state.query.isNotEmpty() && state.matches.isEmpty()) colors.error else colors.textMuted,
            modifier = Modifier.testTag("terminal_search_counter"),
        )
        AbyssIconButton(
            icon = R.drawable.ic_arrow_upward,
            contentDescription = stringResource(R.string.search_previous),
            onClick = onOlder,
        )
        AbyssIconButton(
            icon = R.drawable.ic_arrow_downward,
            contentDescription = stringResource(R.string.search_next),
            onClick = onNewer,
        )
        AbyssCloseButton(onClick = onClose, contentDescription = stringResource(R.string.search_close))
    }
}
