package com.example.myapplication.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import com.example.myapplication.tracking.ThemeMode
import com.example.myapplication.ui.theme.LocalEasyReading

@Composable
internal fun PreferenceRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    accessibilityLabel: String = title,
) {
    val hasSubtitle = subtitle.isNotBlank()
    val minimumHeight =
        if (hasSubtitle) {
            if (LocalEasyReading.current) 80.dp else 72.dp
        } else {
            if (LocalEasyReading.current) 64.dp else 56.dp
        }
    Row(
        Modifier.fillMaxWidth()
            .semantics(mergeDescendants = true) { contentDescription = accessibilityLabel }
            .toggleable(value = checked, role = Role.Switch, onValueChange = onCheckedChange)
            .heightIn(min = minimumHeight)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            if (hasSubtitle)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = Muted)
        }
        Switch(
            checked = checked,
            onCheckedChange = null,
            colors =
                SwitchDefaults.colors(
                    checkedTrackColor = MaterialTheme.colorScheme.primary,
                    checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                    checkedBorderColor = MaterialTheme.colorScheme.primary,
                    uncheckedTrackColor = MaterialTheme.colorScheme.surface,
                    uncheckedThumbColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    uncheckedBorderColor = MaterialTheme.colorScheme.outline,
                ),
        )
    }
}

/** System / Light / Dark. System follows Android's dark-theme setting. */
@Composable
internal fun ThemeChoice(selected: ThemeMode, onSelect: (ThemeMode) -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Theme", style = MaterialTheme.typography.titleMedium)
            Text(
                "System follows your phone's dark mode",
                style = MaterialTheme.typography.bodySmall,
                color = Muted,
            )
        }
        val options =
            listOf(
                ThemeMode.SYSTEM to "System",
                ThemeMode.LIGHT to "Light",
                ThemeMode.DARK to "Dark",
            )
        // Separate options with a gap: no shared borders, so nothing overlaps at any text size.
        // Large text stacks the options so no label is squeezed.
        FlowRow(
            Modifier.fillMaxWidth().selectableGroup(),
            maxItemsInEachRow = if (LocalDensity.current.fontScale > 1.3f) 1 else 3,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            options.forEach { (mode, label) ->
                val active = selected == mode
                Surface(
                    selected = active,
                    onClick = { onSelect(mode) },
                    modifier =
                        Modifier.weight(1f)
                            .heightIn(min = if (LocalEasyReading.current) 56.dp else 48.dp)
                            .semantics {
                                contentDescription = "$label theme"
                                role = Role.RadioButton
                            },
                    shape = RoundedCornerShape(14.dp),
                    color =
                        if (active) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.surface,
                    contentColor =
                        if (active) MaterialTheme.colorScheme.onPrimary
                        else MaterialTheme.colorScheme.onSurface,
                    border =
                        BorderStroke(
                            1.dp,
                            if (active) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.outline,
                        ),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            label,
                            Modifier.padding(horizontal = 8.dp, vertical = 12.dp),
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}
