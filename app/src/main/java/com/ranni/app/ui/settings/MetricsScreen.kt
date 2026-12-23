package com.ranni.app.ui.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

private val timelineOptions = listOf(3, 6, 12)

// Rolling metric window options (months); limited to values present in MONTHS_TO_DAYS map.
private val monthsOptions = listOf(1, 2, 3)

@Composable
fun MetricsScreen(viewModel: MetricsViewModel) {
    val config by viewModel.config.collectAsState()

    var topKText by remember(config) { mutableStateOf(config.topK.toString()) }

    // Validate topK: must be an integer in 10..20
    val topKValue = topKText.toIntOrNull()
    val topKError = topKValue != null && topKValue !in 10..20

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp)
    ) {
        Text(
            "These values control the progress graph on the History tab.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        // Rolling metric window selector — determines how far back the top-K score is computed.
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Months (n)", style = MaterialTheme.typography.bodyLarge)
            Text(
                "Rolling window size in months",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                monthsOptions.forEachIndexed { index, months ->
                    SegmentedButton(
                        selected = config.months == months,
                        onClick = { viewModel.updateMonths(months) },
                        shape = SegmentedButtonDefaults.itemShape(index, monthsOptions.size)
                    ) {
                        Text("${months}m")
                    }
                }
            }
        }

        OutlinedTextField(
            value = topKText,
            onValueChange = { value ->
                topKText = value
                val k = value.toIntOrNull()
                // Only save if within valid range
                if (k != null && k in 10..20) viewModel.updateTopK(k)
            },
            label = { Text("Top climbs (k)") },
            supportingText = {
                if (topKError) {
                    Text("Must be between 10 and 20", color = MaterialTheme.colorScheme.error)
                } else {
                    Text("Number of top scoring climbs to sum")
                }
            },
            isError = topKError,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        // Toggle to show/hide REPEAT climbs from dots and stats; detail/list views still show them.
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Show repeat climbs", style = MaterialTheme.typography.bodyMedium)
            Switch(
                checked = !config.filterRepeats,
                onCheckedChange = { viewModel.updateFilterRepeats(!it) }
            )
        }

        // Toggle to show +/- deltas vs the prior period of equal length in the Stats tab.
        // Only appears when sufficient data exists (2× the selected period); Lifetime hides it.
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Show comparison to period prior", style = MaterialTheme.typography.bodyMedium)
            Switch(
                checked = config.showPeriodComparison,
                onCheckedChange = { viewModel.updateShowPeriodComparison(it) }
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("History timeline", style = MaterialTheme.typography.bodyLarge)
            Text(
                "How much time the progress graph shows at once. Drag the dates on the graph to look further back.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                timelineOptions.forEachIndexed { index, months ->
                    SegmentedButton(
                        selected = config.timelineMonths == months,
                        onClick = { viewModel.updateTimeline(months) },
                        shape = SegmentedButtonDefaults.itemShape(index, timelineOptions.size)
                    ) {
                        Text("${months}m")
                    }
                }
            }
            // Warning when activity dots are hidden on longer timelines
            if (config.timelineMonths > 6) {
                Text(
                    "Activity dots are hidden on the 12m timeline",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }

        HorizontalDivider()

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Visualisations", style = MaterialTheme.typography.bodyLarge)
            Text(
                "Default visibility of activity dots on the progress graph",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Show climb dots", style = MaterialTheme.typography.bodyMedium)
                Switch(
                    checked = config.showClimbDots,
                    onCheckedChange = { viewModel.updateShowClimbDots(it) }
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Show exercise dots", style = MaterialTheme.typography.bodyMedium)
                Switch(
                    checked = config.showExerciseDots,
                    onCheckedChange = { viewModel.updateShowExerciseDots(it) }
                )
            }

            // When on, only climbs above the timeline-window median score are shown as dots.
            // A count of below-median climbs (or a star when all made the cut) appears beneath each stack.
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                    Text("Show only above-median climbs", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "Dots show climbs above the window median. A count below each stack shows how many were filtered.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = config.showAboveMedianOnly,
                    onCheckedChange = { viewModel.updateShowAboveMedianOnly(it) }
                )
            }

        }
    }
}
