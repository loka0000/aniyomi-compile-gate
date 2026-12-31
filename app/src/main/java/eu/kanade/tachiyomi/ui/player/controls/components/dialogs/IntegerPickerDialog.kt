package eu.kanade.tachiyomi.ui.player.controls.components.dialogs

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import kotlinx.collections.immutable.toImmutableList
import tachiyomi.presentation.core.components.WheelTextPicker

@Composable
fun IntegerPickerDialog(
    defaultValue: Int,
    minValue: Int,
    maxValue: Int,
    step: Int,
    nameFormat: String,
    title: String,
    onChange: (Int) -> Unit,
    onDismissRequest: () -> Unit,
) {
    // Remembered, not a plain local: a recomposition reset the wheel's choice to the default, so
    // the value he picked was not the one that got applied.
    var newValue by remember(defaultValue) { mutableStateOf(defaultValue) }
    val values = (minValue..maxValue step step).toList()
    val items = values.map { String.format(nameFormat, it) }.toImmutableList()

    PlayerDialog(
        title = title,
        modifier = Modifier.fillMaxWidth(fraction = 0.5f),
        // OK applies the value, Cancel and a tap outside do not: the value used to be written from
        // onDismissRequest, so touching outside the dialog applied whatever the wheel was on.
        onConfirmRequest = { onChange(newValue) },
        onDismissRequest = onDismissRequest,
    ) {
        Box(
            modifier = Modifier.fillMaxWidth(),
        ) {
            WheelTextPicker(
                modifier = Modifier.align(Alignment.Center),
                items = items,
                onSelectionChanged = { newValue = values[it] },
                startIndex = values.indexOfFirst { it == defaultValue }.coerceAtLeast(0),
            )
        }
    }
}
