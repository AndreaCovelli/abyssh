package io.github.andreacovelli.abyssh.ui.components

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import io.github.andreacovelli.abyssh.R
import io.github.andreacovelli.abyssh.ui.theme.AbyssColors
import io.github.andreacovelli.abyssh.ui.theme.AbyssTypography

/**
 * Outlined Material 3 text field. A [secret] field hides its text behind dots, with an
 * eye button that shows it, and asks the keyboard not to suggest or learn what is typed;
 * it is always single-line.
 * [onSubmit] runs on the keyboard's Done action or a hardware Enter in a single-line field.
 */
@Composable
fun AbyssTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    singleLine: Boolean = false,
    maxLines: Int = Int.MAX_VALUE,
    showLabel: Boolean = true,
    keyboardOptions: KeyboardOptions = KeyboardOptions(
        capitalization = KeyboardCapitalization.None,
        autoCorrectEnabled = false,
    ),
    autoFocus: Boolean = true,
    textAlign: TextAlign = TextAlign.Start,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    monospace: Boolean = false,
    secret: Boolean = false,
    onSubmit: (() -> Unit)? = null,
) {
    val colors = AbyssColors.current
    val typography = AbyssTypography.current
    val focusRequester = remember { FocusRequester() }

    if (autoFocus) {
        LaunchedEffect(Unit) {
            focusRequester.requestFocus()
        }
    }

    val fieldModifier = modifier
        .fillMaxWidth()
        .focusRequester(focusRequester)
        // A hidden label still names the field for screen readers.
        .then(
            if (!showLabel &&
                label.isNotEmpty()
            ) {
                Modifier.semantics { contentDescription = label }
            } else {
                Modifier
            },
        )
    val textStyle = (if (monospace) typography.code else typography.body).copy(textAlign = textAlign)
    val visibleLabel = label.takeIf { showLabel && it.isNotEmpty() }
    val placeholderContent: (@Composable () -> Unit)? = if (placeholder.isNotBlank()) {
        { Text(placeholder, style = typography.body, color = colors.textMuted) }
    } else {
        null
    }
    val submitOptions = keyboardOptions.let { if (onSubmit != null) it.copy(imeAction = ImeAction.Done) else it }

    if (secret) {
        SecretTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = fieldModifier,
            textStyle = textStyle,
            label = visibleLabel,
            placeholder = placeholderContent,
            keyboardOptions = submitOptions.copy(keyboardType = KeyboardType.Password),
            onSubmit = onSubmit,
        )
        return
    }

    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = fieldModifier,
        textStyle = textStyle,
        label = if (visibleLabel != null) {
            { Text(visibleLabel) }
        } else {
            null
        },
        placeholder = placeholderContent,
        keyboardOptions = submitOptions,
        keyboardActions = if (onSubmit != null) KeyboardActions(onDone = { onSubmit() }) else keyboardActions,
        singleLine = singleLine,
        maxLines = if (singleLine) 1 else maxLines,
        colors = abyssTextFieldColors(),
    )
}

@Composable
private fun SecretTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier,
    textStyle: TextStyle,
    label: String?,
    placeholder: (@Composable () -> Unit)?,
    keyboardOptions: KeyboardOptions,
    onSubmit: (() -> Unit)?,
) {
    var revealed by rememberSaveable { mutableStateOf(false) }
    // Not rememberTextFieldState: it saves the text, and a secret stays out of saved state.
    val state = remember { TextFieldState(value) }
    val currentValue by rememberUpdatedState(value)
    val currentOnValueChange by rememberUpdatedState(onValueChange)

    // The caller owns the value: take its changes, such as a cleared field, and report typing.
    LaunchedEffect(value) {
        if (state.text.toString() != value) state.setTextAndPlaceCursorAtEnd(value)
    }
    LaunchedEffect(state) {
        snapshotFlow { state.text.toString() }.collect { if (it != currentValue) currentOnValueChange(it) }
    }

    OutlinedSecureTextField(
        state = state,
        modifier = modifier,
        textStyle = textStyle,
        label = if (label != null) {
            { Text(label) }
        } else {
            null
        },
        placeholder = placeholder,
        trailingIcon = {
            AbyssIconButton(
                icon = if (revealed) R.drawable.ic_visibility_off else R.drawable.ic_visibility,
                contentDescription = stringResource(
                    if (revealed) R.string.action_hide_secret else R.string.action_show_secret,
                ),
                onClick = { revealed = !revealed },
            )
        },
        textObfuscationMode = if (revealed) TextObfuscationMode.Visible else TextObfuscationMode.Hidden,
        keyboardOptions = keyboardOptions,
        onKeyboardAction = onSubmit?.let { submit -> KeyboardActionHandler { submit() } },
        colors = abyssTextFieldColors(),
    )
}

@Composable
private fun abyssTextFieldColors(): TextFieldColors {
    val colors = AbyssColors.current
    return OutlinedTextFieldDefaults.colors(
        focusedTextColor = colors.textPrimary,
        unfocusedTextColor = colors.textPrimary,
        focusedBorderColor = colors.accent,
        unfocusedBorderColor = colors.border,
        focusedLabelColor = colors.accent,
        unfocusedLabelColor = colors.textSecondary,
        cursorColor = colors.accent,
    )
}
