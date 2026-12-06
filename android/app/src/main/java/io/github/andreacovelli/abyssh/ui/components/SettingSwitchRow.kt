package io.github.andreacovelli.abyssh.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import io.github.andreacovelli.abyssh.ui.theme.AbyssColors
import io.github.andreacovelli.abyssh.ui.theme.AbyssTypography

/** A setting title and hint beside an [AbyssSwitch]. */
@Composable
fun SettingSwitchRow(
    title: String,
    hint: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    hintColor: Color = AbyssColors.current.textMuted,
    hintStyle: TextStyle = AbyssTypography.current.bodySmall,
    switchContentDescription: String? = null,
) {
    val typography = AbyssTypography.current
    Row(
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            AbyssText(title, style = typography.label)
            AbyssText(hint, style = hintStyle, color = hintColor)
        }
        AbyssSwitch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = if (switchContentDescription != null) {
                Modifier.semantics { contentDescription = switchContentDescription }
            } else {
                Modifier
            },
        )
    }
}
