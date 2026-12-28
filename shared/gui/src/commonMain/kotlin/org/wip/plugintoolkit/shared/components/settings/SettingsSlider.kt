package org.wip.plugintoolkit.shared.components.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import org.wip.plugintoolkit.core.theme.ToolkitTheme

@Composable
fun SettingsSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    steps: Int = 0,
    enabled: Boolean = true
) {
    val clampedValue = value.coerceIn(valueRange.start, valueRange.endInclusive)
    val sliderState = remember(valueRange, steps) {
        SliderState(
            value = clampedValue,
            steps = steps,
            trackRange = valueRange
        )
    }
    LaunchedEffect(clampedValue) {
        if (sliderState.value != clampedValue) {
            sliderState.value = clampedValue
        }
    }

    Slider(
        state = sliderState,
        onValueChange = { next ->
            sliderState.value = next
            onValueChange(next)
        },
        enabled = enabled,
        modifier = Modifier.width(ToolkitTheme.dimensions.widthLarge)
    )
}

@Preview
@Composable
private fun SettingsSliderPreview() {
    MaterialTheme {
        Box(modifier = Modifier.padding(ToolkitTheme.spacing.medium)) {
            SettingsSlider(value = 0.5f, onValueChange = {})
        }
    }
}
