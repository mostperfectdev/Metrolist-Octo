/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.ui.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.octo_radio_discovery
import com.metrolist.shared.generated.resources.octo_radio_discovery_library
import com.metrolist.shared.generated.resources.octo_radio_discovery_new
import com.metrolist.shared.generated.resources.octo_radio_discovery_value
import com.metrolist.shared.generated.resources.percent_symbol
import com.metrolist.shared.model.RadioQueueChip
import com.metrolist.shared.octo.OCTO_DISCOVERY_CHIP_PREFIX
import com.metrolist.shared.settings.Settings
import org.jetbrains.compose.resources.stringResource
import kotlin.math.abs
import kotlin.math.roundToInt

/** Whether a radio's chips are the steps of Octo's discovery slider rather than a row of choices. */
fun List<RadioQueueChip>.isOctoDiscovery(): Boolean = isNotEmpty() && all { it.id.startsWith(OCTO_DISCOVERY_CHIP_PREFIX) }

private fun RadioQueueChip.discoveryLevel(): Int? = id.removePrefix(OCTO_DISCOVERY_CHIP_PREFIX).toIntOrNull()

/**
 * Octo's radio discovery as a slider over the radio's chips: letting go on another step saves it as the level new
 * radios start at and selects that step's chip, which refills Up next.
 */
@Composable
internal fun OctoRadioDiscoverySlider(
    chips: List<RadioQueueChip>,
    onSelectChip: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val levels = chips.mapNotNull { chip -> chip.discoveryLevel()?.let { it to chip } }.sortedBy { it.first }
    if (levels.size < 2) return
    val selected = chips.firstOrNull(RadioQueueChip::isSelected)?.discoveryLevel() ?: Settings.shared.octoRadioDiscovery
    var dragged by remember(selected) { mutableFloatStateOf(selected.toFloat()) }
    val min = levels.first().first
    val max = levels.last().first

    fun nearest(value: Float) = levels.minBy { abs(it.first - value) }

    Column(modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(stringResource(Res.string.octo_radio_discovery), style = MaterialTheme.typography.titleSmall)
            Text(
                stringResource(Res.string.octo_radio_discovery_value, dragged.roundToInt(), stringResource(Res.string.percent_symbol)),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Slider(
            value = dragged,
            onValueChange = { dragged = nearest(it).first.toFloat() },
            onValueChangeFinished = {
                val (level, chip) = nearest(dragged)
                if (level != selected) {
                    Settings.shared.octoRadioDiscovery = level
                    onSelectChip(chip.id)
                }
            },
            valueRange = min.toFloat()..max.toFloat(),
            steps = levels.size - 2,
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(
                stringResource(Res.string.octo_radio_discovery_library),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                stringResource(Res.string.octo_radio_discovery_new),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
