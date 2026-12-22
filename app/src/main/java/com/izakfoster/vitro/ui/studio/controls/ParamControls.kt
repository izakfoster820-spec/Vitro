package com.izakfoster.vitro.ui.studio.controls

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.izakfoster.vitro.data.ValueResolver
import com.izakfoster.vitro.pkg.model.BuiltInPreset
import com.izakfoster.vitro.pkg.model.Manifest
import com.izakfoster.vitro.pkg.model.ParamSpec
import com.izakfoster.vitro.ui.studio.StudioState
import com.izakfoster.vitro.ui.studio.StudioViewModel
import com.izakfoster.vitro.ui.theme.ObsidianMonoStyle
import com.izakfoster.vitro.ui.theme.ObsidianTokens
import com.izakfoster.vitro.ui.theme.VitroIcons
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Dynamic manifest-driven controls grouped by `param.group` in manifest order,
 * built-in preset chips, per-control reset actions, and the automatic Engine group (§7).
 */
@Composable
fun ParamControls(
    manifest: Manifest,
    state: StudioState,
    onSelectBuiltInPreset: (String) -> Unit,
    onFloatChanged: (String, Float) -> Unit,
    onOpenColorPicker: (ParamSpec.ColorParam) -> Unit,
    onBoolChanged: (String, Boolean) -> Unit,
    onEnumChanged: (String, String) -> Unit,
    onResetParam: (String) -> Unit,
    onExposureChanged: (Float) -> Unit,
    onResetExposure: () -> Unit,
    onBloomIntensityChanged: (Float) -> Unit,
    onResetBloomIntensity: () -> Unit,
    onBloomThresholdChanged: (Float) -> Unit,
    onResetBloomThreshold: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val grouped = remember(manifest.params) { groupParamsInManifestOrder(manifest.params) }
    val hasNamedGroups = remember(grouped) { grouped.keys.any { !it.isNullOrBlank() } }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (manifest.presets.isNotEmpty()) {
            BuiltInPresetChips(
                presets = manifest.presets,
                selectedName = state.selectedBuiltInPresetName,
                onSelect = onSelectBuiltInPreset,
            )
            HorizontalDivider(thickness = 1.dp, color = ObsidianTokens.HairlineBorder)
        }

        grouped.entries.forEachIndexed { sectionIndex, (groupName, params) ->
            if (sectionIndex > 0) {
                HorizontalDivider(thickness = 1.dp, color = ObsidianTokens.HairlineBorder)
            }
            val heading = when {
                !groupName.isNullOrBlank() -> groupName
                hasNamedGroups -> "General"
                else -> null
            }
            if (heading != null) {
                Text(
                    text = heading,
                    style = MaterialTheme.typography.titleSmall,
                    color = ObsidianTokens.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            for (spec in params) {
                when (spec) {
                    is ParamSpec.FloatParam -> {
                        val value = state.floatValue(spec)
                        val defaultQuantized = StudioViewModel.quantizeFloat(
                            spec.default,
                            spec.min,
                            spec.max,
                            spec.step,
                        )
                        FloatParamRow(
                            label = spec.label,
                            value = value,
                            min = spec.min,
                            max = spec.max,
                            step = spec.step,
                            isModified = abs(value - defaultQuantized) > 1e-4f,
                            sliderTag = "param_slider_${spec.id}",
                            onValueChange = { onFloatChanged(spec.id, it) },
                            onReset = { onResetParam(spec.id) },
                        )
                    }
                    is ParamSpec.ColorParam -> {
                        val hex = state.colorHex(spec)
                        val defaultHex = spec.default.uppercase(Locale.ROOT)
                        ColorParamRow(
                            spec = spec,
                            hex = hex,
                            isModified = hex != defaultHex,
                            onOpen = { onOpenColorPicker(spec) },
                            onReset = { onResetParam(spec.id) },
                        )
                    }
                    is ParamSpec.BoolParam -> {
                        val checked = state.boolValue(spec)
                        BoolParamRow(
                            spec = spec,
                            checked = checked,
                            isModified = checked != spec.default,
                            onCheckedChange = { onBoolChanged(spec.id, it) },
                            onReset = { onResetParam(spec.id) },
                        )
                    }
                    is ParamSpec.EnumParam -> {
                        val selected = state.enumLabel(spec)
                        EnumParamRow(
                            spec = spec,
                            selected = selected,
                            isModified = selected != spec.default,
                            onSelect = { onEnumChanged(spec.id, it) },
                            onReset = { onResetParam(spec.id) },
                        )
                    }
                }
            }
        }

        if (manifest.params.isNotEmpty()) {
            HorizontalDivider(thickness = 1.dp, color = ObsidianTokens.HairlineBorder)
        }

        // Automatic Engine group (§7)
        Text(
            text = "Engine",
            style = MaterialTheme.typography.titleSmall,
            color = ObsidianTokens.TextSecondary,
            modifier = Modifier.padding(top = 4.dp),
        )
        FloatParamRow(
            label = "Exposure",
            value = state.exposure,
            min = ValueResolver.EXPOSURE_MIN,
            max = ValueResolver.EXPOSURE_MAX,
            step = StudioViewModel.ENGINE_EXPOSURE_STEP,
            isModified = abs(state.exposure - manifest.post.exposure) > 1e-4f,
            sliderTag = "engine_slider_exposure",
            onValueChange = onExposureChanged,
            onReset = onResetExposure,
        )
        FloatParamRow(
            label = "Bloom intensity",
            value = state.bloomIntensity,
            min = ValueResolver.BLOOM_INTENSITY_MIN,
            max = ValueResolver.BLOOM_INTENSITY_MAX,
            step = StudioViewModel.ENGINE_BLOOM_INTENSITY_STEP,
            isModified = abs(state.bloomIntensity - manifest.post.bloom.intensity) > 1e-4f,
            sliderTag = "engine_slider_bloom_intensity",
            onValueChange = onBloomIntensityChanged,
            onReset = onResetBloomIntensity,
        )
        FloatParamRow(
            label = "Bloom threshold",
            value = state.bloomThreshold,
            min = ValueResolver.BLOOM_THRESHOLD_MIN,
            max = ValueResolver.BLOOM_THRESHOLD_MAX,
            step = StudioViewModel.ENGINE_BLOOM_THRESHOLD_STEP,
            isModified = abs(state.bloomThreshold - manifest.post.bloom.threshold) > 1e-4f,
            sliderTag = "engine_slider_bloom_threshold",
            onValueChange = onBloomThresholdChanged,
            onReset = onResetBloomThreshold,
        )
    }
}

@Composable
private fun BuiltInPresetChips(
    presets: List<BuiltInPreset>,
    selectedName: String?,
    onSelect: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = "Built-in presets",
            style = MaterialTheme.typography.titleSmall,
            color = ObsidianTokens.TextSecondary,
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for (preset in presets) {
                val isSelected = preset.name == selectedName
                val shape = RoundedCornerShape(10.dp)
                Box(
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .clip(shape)
                        .background(
                            if (isSelected) ObsidianTokens.TextPrimary else ObsidianTokens.SurfaceElevated,
                            shape,
                        )
                        .border(
                            width = 1.dp,
                            color = if (isSelected) ObsidianTokens.TextPrimary else ObsidianTokens.HairlineBorder,
                            shape = shape,
                        )
                        .clickable(role = Role.Button) { onSelect(preset.name) }
                        .padding(horizontal = 14.dp, vertical = 10.dp)
                        .testTag("builtin_preset_${preset.name}")
                        .semantics { contentDescription = "Preset ${preset.name}" },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = preset.name,
                        style = MaterialTheme.typography.labelLarge,
                        color = if (isSelected) ObsidianTokens.Canvas else ObsidianTokens.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun FloatParamRow(
    label: String,
    value: Float,
    min: Float,
    max: Float,
    step: Float?,
    isModified: Boolean,
    sliderTag: String,
    onValueChange: (Float) -> Unit,
    onReset: () -> Unit,
) {
    val decimals = StudioViewModel.decimalPlacesForStep(step)
    val readout = String.format(Locale.US, "%.${decimals}f", value)
    val discreteSteps = remember(min, max, step) { computeDiscreteSteps(min, max, step) }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = ObsidianTokens.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = readout,
                style = ObsidianMonoStyle,
                color = ObsidianTokens.TextSecondary,
                modifier = Modifier.padding(end = 4.dp),
            )
            ResetIconButton(
                label = label,
                enabled = isModified,
                onClick = onReset,
            )
        }
        Slider(
            value = value.coerceIn(min, max),
            onValueChange = onValueChange,
            valueRange = min..max,
            steps = discreteSteps,
            colors = SliderDefaults.colors(
                thumbColor = ObsidianTokens.TextPrimary,
                activeTrackColor = ObsidianTokens.TextPrimary,
                inactiveTrackColor = ObsidianTokens.HairlineBorderStrong,
                activeTickColor = ObsidianTokens.Canvas,
                inactiveTickColor = ObsidianTokens.TextMuted,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .testTag(sliderTag)
                .semantics { contentDescription = label },
        )
    }
}

@Composable
private fun ColorParamRow(
    spec: ParamSpec.ColorParam,
    hex: String,
    isModified: Boolean,
    onOpen: () -> Unit,
    onReset: () -> Unit,
) {
    val swatchColor = remember(hex) { HsvColor.hexToComposeColor(hex) }
    val shape = RoundedCornerShape(10.dp)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = spec.label,
            style = MaterialTheme.typography.bodyMedium,
            color = ObsidianTokens.TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Row(
            modifier = Modifier
                .heightIn(min = 48.dp)
                .clip(shape)
                .background(ObsidianTokens.SurfaceElevated, shape)
                .border(1.dp, ObsidianTokens.HairlineBorder, shape)
                .clickable(role = Role.Button, onClick = onOpen)
                .padding(horizontal = 12.dp, vertical = 8.dp)
                .testTag("param_color_${spec.id}")
                .semantics { contentDescription = "${spec.label} color $hex" },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(20.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(swatchColor)
                    .border(1.dp, ObsidianTokens.HairlineBorderStrong, RoundedCornerShape(6.dp)),
            )
            Text(
                text = hex,
                style = ObsidianMonoStyle,
                color = ObsidianTokens.TextPrimary,
            )
        }
        ResetIconButton(
            label = spec.label,
            enabled = isModified,
            onClick = onReset,
        )
    }
}

@Composable
private fun BoolParamRow(
    spec: ParamSpec.BoolParam,
    checked: Boolean,
    isModified: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    onReset: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = spec.label,
            style = MaterialTheme.typography.bodyMedium,
            color = ObsidianTokens.TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = ObsidianTokens.Canvas,
                checkedTrackColor = ObsidianTokens.TextPrimary,
                checkedBorderColor = ObsidianTokens.TextPrimary,
                uncheckedThumbColor = ObsidianTokens.TextSecondary,
                uncheckedTrackColor = ObsidianTokens.SurfaceElevated,
                uncheckedBorderColor = ObsidianTokens.HairlineBorderStrong,
            ),
            modifier = Modifier
                .testTag("param_bool_${spec.id}")
                .semantics { contentDescription = spec.label },
        )
        ResetIconButton(
            label = spec.label,
            enabled = isModified,
            onClick = onReset,
        )
    }
}

@Composable
private fun EnumParamRow(
    spec: ParamSpec.EnumParam,
    selected: String,
    isModified: Boolean,
    onSelect: (String) -> Unit,
    onReset: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = spec.label,
                style = MaterialTheme.typography.bodyMedium,
                color = ObsidianTokens.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            ResetIconButton(
                label = spec.label,
                enabled = isModified,
                onClick = onReset,
            )
        }

        if (spec.options.size <= 4) {
            val trackShape = RoundedCornerShape(10.dp)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(trackShape)
                    .background(ObsidianTokens.SurfaceElevated, trackShape)
                    .border(1.dp, ObsidianTokens.HairlineBorder, trackShape)
                    .padding(3.dp)
                    .testTag("param_enum_segmented_${spec.id}")
                    .selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                for (option in spec.options) {
                    val isSelected = option == selected
                    val segShape = RoundedCornerShape(8.dp)
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .clip(segShape)
                            .background(
                                if (isSelected) ObsidianTokens.TextPrimary else ObsidianTokens.SurfaceElevated,
                                segShape,
                            )
                            .selectable(
                                selected = isSelected,
                                role = Role.RadioButton,
                                onClick = { onSelect(option) },
                            )
                            .padding(horizontal = 6.dp)
                            .semantics { contentDescription = "${spec.label}: $option" },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = option,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (isSelected) ObsidianTokens.Canvas else ObsidianTokens.TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        } else {
            var expanded by remember(spec.id) { mutableStateOf(false) }
            val shape = RoundedCornerShape(10.dp)
            Box(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(shape)
                        .background(ObsidianTokens.SurfaceElevated, shape)
                        .border(1.dp, ObsidianTokens.HairlineBorder, shape)
                        .clickable(role = Role.DropdownList) { expanded = true }
                        .padding(horizontal = 14.dp, vertical = 10.dp)
                        .testTag("param_enum_menu_${spec.id}")
                        .semantics { contentDescription = "${spec.label}: $selected" },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = selected,
                        style = MaterialTheme.typography.bodyMedium,
                        color = ObsidianTokens.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Icon(
                        imageVector = if (expanded) VitroIcons.ChevronUp else VitroIcons.ChevronDown,
                        contentDescription = null,
                        tint = ObsidianTokens.TextSecondary,
                        modifier = Modifier.size(20.dp),
                    )
                }

                DropdownMenu(
                    expanded = expanded,
                    onDismissRequest = { expanded = false },
                    modifier = Modifier
                        .background(ObsidianTokens.Surface)
                        .border(1.dp, ObsidianTokens.HairlineBorder, RoundedCornerShape(10.dp)),
                ) {
                    for (option in spec.options) {
                        val isSelected = option == selected
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = option,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = ObsidianTokens.TextPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            trailingIcon = if (isSelected) {
                                {
                                    Icon(
                                        imageVector = VitroIcons.Check,
                                        contentDescription = "Selected",
                                        tint = ObsidianTokens.TextPrimary,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            } else {
                                null
                            },
                            onClick = {
                                expanded = false
                                onSelect(option)
                            },
                            modifier = Modifier.heightIn(min = 48.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ResetIconButton(
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier
            .size(48.dp)
            .testTag("reset_$label"),
    ) {
        Icon(
            imageVector = VitroIcons.Reset,
            contentDescription = "Reset $label",
            tint = if (enabled) ObsidianTokens.TextSecondary else ObsidianTokens.TextMuted,
            modifier = Modifier.size(18.dp),
        )
    }
}

private fun groupParamsInManifestOrder(params: List<ParamSpec>): Map<String?, List<ParamSpec>> {
    val map = LinkedHashMap<String?, MutableList<ParamSpec>>()
    for (param in params) {
        val key = param.group?.takeIf { it.isNotBlank() }
        map.getOrPut(key) { ArrayList() }.add(param)
    }
    return map
}

private fun computeDiscreteSteps(min: Float, max: Float, step: Float?): Int {
    if (step == null || !step.isFinite() || step <= 0f || max <= min) return 0
    val intervals = ((max - min) / step).roundToInt()
    val reconstructed = min + intervals * step
    if (abs(reconstructed - max) > step * 0.05f) return 0
    return if (intervals in 2..20) intervals - 1 else 0
}
