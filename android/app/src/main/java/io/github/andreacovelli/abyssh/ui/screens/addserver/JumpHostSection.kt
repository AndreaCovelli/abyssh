package io.github.andreacovelli.abyssh.ui.screens.addserver

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import io.github.andreacovelli.abyssh.R
import io.github.andreacovelli.abyssh.ui.components.AbyssButton
import io.github.andreacovelli.abyssh.ui.components.AbyssButtonVariant
import io.github.andreacovelli.abyssh.ui.components.AbyssSectionHeader
import io.github.andreacovelli.abyssh.ui.components.AbyssText
import io.github.andreacovelli.abyssh.ui.theme.AbyssColors
import io.github.andreacovelli.abyssh.ui.theme.AbyssTypography

/** Chooses the host to connect through, or a direct connection. */
@Composable
internal fun JumpHostSection(choice: JumpHostChoice, onSelect: (Long?) -> Unit) {
    if (choice == JumpHostChoice.None) return
    val colors = AbyssColors.current
    val typography = AbyssTypography.current
    AbyssSectionHeader(stringResource(R.string.server_section_jump_host))
    if (choice !is JumpHostChoice.Pick) {
        AbyssText(
            stringResource(R.string.server_jump_host_in_use),
            style = typography.bodySmall,
            color = colors.textMuted,
        )
        return
    }
    var expanded by rememberSaveable { mutableStateOf(false) }
    AbyssText(choice.selected?.name ?: stringResource(R.string.server_jump_host_none), style = typography.body)
    AbyssText(stringResource(R.string.server_jump_host_hint), style = typography.bodySmall, color = colors.textMuted)
    AbyssButton(
        onClick = { expanded = !expanded },
        variant = AbyssButtonVariant.Ghost,
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
    ) {
        AbyssText(
            stringResource(R.string.server_jump_host_change),
            style = typography.labelSmall,
            color = colors.accent,
        )
    }
    if (!expanded) return
    val select = { id: Long? ->
        onSelect(id)
        expanded = false
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        PickerRow(
            name = stringResource(R.string.server_jump_host_none),
            isSelected = choice.selected == null,
            onClick = { select(null) },
        )
        choice.candidates.forEach { host ->
            PickerRow(
                name = host.name,
                isSelected = host == choice.selected,
                onClick = { select(host.id) },
                detail = "${host.username}@${host.host}",
                detailStyle = typography.codeSmall,
            )
        }
    }
}

/** One entry of an expanded picker, with a check mark when it is the current one. */
@Composable
internal fun PickerRow(
    name: String,
    isSelected: Boolean,
    onClick: () -> Unit,
    detail: String = "",
    detailStyle: TextStyle = AbyssTypography.current.bodySmall,
) {
    val colors = AbyssColors.current
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(modifier = Modifier.size(18.dp)) {
                if (isSelected) {
                    Icon(painterResource(R.drawable.ic_check), contentDescription = null, tint = colors.accent)
                }
            }
            AbyssText(
                text = name,
                style = AbyssTypography.current.body,
                color = if (isSelected) colors.accent else colors.textPrimary,
            )
        }
        AbyssText(detail, style = detailStyle, color = colors.textMuted)
    }
}
