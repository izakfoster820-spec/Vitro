package com.izakfoster.vitro.ui.studio.controls

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.izakfoster.vitro.data.UserPreset
import com.izakfoster.vitro.data.ValueResolver
import com.izakfoster.vitro.pkg.model.BuiltInPreset
import com.izakfoster.vitro.pkg.model.Manifest
import com.izakfoster.vitro.pkg.model.ParamSpec
import com.izakfoster.vitro.ui.common.VitroSlider
import com.izakfoster.vitro.ui.common.formatParamReadout
import com.izakfoster.vitro.ui.studio.StudioState
import com.izakfoster.vitro.ui.studio.StudioViewModel
import com.izakfoster.vitro.ui.theme.ObsidianMonoStyle
import com.izakfoster.vitro.ui.theme.ObsidianTokens
import com.izakfoster.vitro.ui.theme.VitroIcons
import java.util.Locale
import kotlin.math.abs

/**
 * Selectable entry in Studio's horizontal parameter wheel and contextual single-control stage.
 */
sealed interface StudioControlItem {
    val id: String
    val label: String
    val groupLabel: String?

    data object Presets : StudioControlItem {
        override val id: String = PRESETS_ID
        override val label: String = "Presets"
        override val groupLabel: String? = null
    }

    data class Param(
        val spec: ParamSpec,
        override val groupLabel: String?,
    ) : StudioControlItem {
        override val id: String = spec.id
        override val label: String = spec.label
    }

    data object EngineExposure : StudioControlItem {
        override val id: String = ENGINE_EXPOSURE_ID
        override val label: String = "Exposure"
        override val groupLabel: String = "Engine"
    }

    data object EngineBloomIntensity : StudioControlItem {
        override val id: String = ENGINE_BLOOM_INTENSITY_ID
        override val label: String = "Bloom intensity"
        override val groupLabel: String = "Engine"
    }

    data object EngineBloomThreshold : StudioControlItem {
        override val id: String = ENGINE_BLOOM_THRESHOLD_ID
        override val label: String = "Bloom threshold"
        override val groupLabel: String = "Engine"
    }

    companion object {
        const val PRESETS_ID: String = "__presets__"
        const val ENGINE_EXPOSURE_ID: String = "__engine_exposure__"
        const val ENGINE_BLOOM_INTENSITY_ID: String = "__engine_bloom_intensity__"
        const val ENGINE_BLOOM_THRESHOLD_ID: String = "__engine_bloom_threshold__"
    }
}

/**
 * Builds the ordered flat list of Studio dock items: `"Presets"` first, then manifest parameters
 * ordered by `param.group` in manifest order, followed by the automatic `Engine` post group.
 */
fun buildStudioControlItems(manifest: Manifest): List<StudioControlItem> {
    val grouped = groupParamsInManifestOrder(manifest.params)
    val hasNamedGroups = grouped.keys.any { !it.isNullOrBlank() }
    val out = ArrayList<StudioControlItem>(manifest.params.size + 4)
    out.add(StudioControlItem.Presets)
    for ((groupName, params) in grouped) {
        val groupLabel = when {
            !groupName.isNullOrBlank() -> groupName
            hasNamedGroups -> "General"
            else -> null
        }
        for (spec in params) {
            out.add(StudioControlItem.Param(spec = spec, groupLabel = groupLabel))
        }
    }
    out.add(StudioControlItem.EngineExposure)
    out.add(StudioControlItem.EngineBloomIntensity)
    out.add(StudioControlItem.EngineBloomThreshold)
    return out
}

/**
 * Default selected item when opening Studio: the first manifest parameter if present, else Exposure.
 */
fun defaultStudioControlId(manifest: Manifest): String {
    return manifest.params.firstOrNull()?.id ?: StudioControlItem.ENGINE_EXPOSURE_ID
}

/**
 * Returns true if [item] currently differs from its manifest default (or, for [StudioControlItem.Presets],
 * whether a built-in or user preset is currently selected).
 */
fun isStudioControlModified(
    item: StudioControlItem,
    manifest: Manifest,
    state: StudioState,
): Boolean = when (item) {
    StudioControlItem.Presets -> {
        state.selectedBuiltInPresetName != null || state.selectedUserPresetId != null
    }
    is StudioControlItem.Param -> when (val spec = item.spec) {
        is ParamSpec.FloatParam -> {
            val defaultQuantized = StudioViewModel.quantizeFloat(spec.default, spec.min, spec.max, spec.step)
            abs(state.floatValue(spec) - defaultQuantized) > 1e-4f
        }
        is ParamSpec.ColorParam -> {
            state.colorHex(spec) != spec.default.uppercase(Locale.ROOT)
        }
        is ParamSpec.BoolParam -> {
            state.boolValue(spec) != spec.default
        }
        is ParamSpec.EnumParam -> {
            state.enumLabel(spec) != spec.default
        }
    }
    StudioControlItem.EngineExposure -> abs(state.exposure - manifest.post.exposure) > 1e-4f
    StudioControlItem.EngineBloomIntensity -> abs(state.bloomIntensity - manifest.post.bloom.intensity) > 1e-4f
    StudioControlItem.EngineBloomThreshold -> abs(state.bloomThreshold - manifest.post.bloom.threshold) > 1e-4f
}

/**
 * Row 1 of Studio's floating glass bottom dock: renders ONLY the currently selected parameter's
 * control (or the horizontal Presets strip when `"Presets"` is active).
 *
 * When a float slider is actively dragged, [chromeAlpha] fades non-essential labels/reset buttons
 * while keeping the active parameter label, numeric readout, and slider thumb/track at full 1.0f
 * opacity over the live wallpaper.
 */
@Composable
fun ActiveControlStage(
    selectedItem: StudioControlItem,
    manifest: Manifest,
    state: StudioState,
    chromeAlpha: () -> Float,
    onSliderDragStateChanged: (Boolean) -> Unit,
    onSelectBuiltInPreset: (String) -> Unit,
    onSelectUserPreset: (String) -> Unit,
    onResetAll: () -> Unit,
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
    Box(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 68.dp)
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        when (selectedItem) {
            StudioControlItem.Presets -> {
                PresetsStage(
                    builtInPresets = manifest.presets,
                    userPresets = state.userPresets,
                    selectedBuiltInName = state.selectedBuiltInPresetName,
                    selectedUserPresetId = state.selectedUserPresetId,
                    onSelectBuiltIn = onSelectBuiltInPreset,
                    onSelectUser = onSelectUserPreset,
                    onResetAll = onResetAll,
                )
            }
            is StudioControlItem.Param -> {
                when (val spec = selectedItem.spec) {
                    is ParamSpec.FloatParam -> {
                        val value = state.floatValue(spec)
                        val defaultQuantized = StudioViewModel.quantizeFloat(
                            spec.default,
                            spec.min,
                            spec.max,
                            spec.step,
                        )
                        FloatControlStage(
                            label = spec.label,
                            groupLabel = selectedItem.groupLabel,
                            value = value,
                            defaultValue = defaultQuantized,
                            min = spec.min,
                            max = spec.max,
                            step = spec.step,
                            isModified = abs(value - defaultQuantized) > 1e-4f,
                            sliderTag = "param_slider_${spec.id}",
                            chromeAlpha = chromeAlpha,
                            onValueChange = { onFloatChanged(spec.id, it) },
                            onDragStateChanged = onSliderDragStateChanged,
                            onReset = { onResetParam(spec.id) },
                        )
                    }
                    is ParamSpec.ColorParam -> {
                        val hex = state.colorHex(spec)
                        val defaultHex = spec.default.uppercase(Locale.ROOT)
                        ColorControlStage(
                            spec = spec,
                            groupLabel = selectedItem.groupLabel,
                            hex = hex,
                            isModified = hex != defaultHex,
                            onOpen = { onOpenColorPicker(spec) },
                            onReset = { onResetParam(spec.id) },
                        )
                    }
                    is ParamSpec.BoolParam -> {
                        val checked = state.boolValue(spec)
                        BoolControlStage(
                            spec = spec,
                            groupLabel = selectedItem.groupLabel,
                            checked = checked,
                            isModified = checked != spec.default,
                            onCheckedChange = { onBoolChanged(spec.id, it) },
                            onReset = { onResetParam(spec.id) },
                        )
                    }
                    is ParamSpec.EnumParam -> {
                        val selected = state.enumLabel(spec)
                        EnumControlStage(
                            spec = spec,
                            groupLabel = selectedItem.groupLabel,
                            selected = selected,
                            isModified = selected != spec.default,
                            onSelect = { onEnumChanged(spec.id, it) },
                            onReset = { onResetParam(spec.id) },
                        )
                    }
                }
            }
            StudioControlItem.EngineExposure -> {
                FloatControlStage(
                    label = "Exposure",
                    groupLabel = "Engine",
                    value = state.exposure,
                    defaultValue = manifest.post.exposure,
                    min = ValueResolver.EXPOSURE_MIN,
                    max = ValueResolver.EXPOSURE_MAX,
                    step = StudioViewModel.ENGINE_EXPOSURE_STEP,
                    isModified = abs(state.exposure - manifest.post.exposure) > 1e-4f,
                    sliderTag = "engine_slider_exposure",
                    chromeAlpha = chromeAlpha,
                    onValueChange = onExposureChanged,
                    onDragStateChanged = onSliderDragStateChanged,
                    onReset = onResetExposure,
                )
            }
            StudioControlItem.EngineBloomIntensity -> {
                FloatControlStage(
                    label = "Bloom intensity",
                    groupLabel = "Engine",
                    value = state.bloomIntensity,
                    defaultValue = manifest.post.bloom.intensity,
                    min = ValueResolver.BLOOM_INTENSITY_MIN,
                    max = ValueResolver.BLOOM_INTENSITY_MAX,
                    step = StudioViewModel.ENGINE_BLOOM_INTENSITY_STEP,
                    isModified = abs(state.bloomIntensity - manifest.post.bloom.intensity) > 1e-4f,
                    sliderTag = "engine_slider_bloom_intensity",
                    chromeAlpha = chromeAlpha,
                    onValueChange = onBloomIntensityChanged,
                    onDragStateChanged = onSliderDragStateChanged,
                    onReset = onResetBloomIntensity,
                )
            }
            StudioControlItem.EngineBloomThreshold -> {
                FloatControlStage(
                    label = "Bloom threshold",
                    groupLabel = "Engine",
                    value = state.bloomThreshold,
                    defaultValue = manifest.post.bloom.threshold,
                    min = ValueResolver.BLOOM_THRESHOLD_MIN,
                    max = ValueResolver.BLOOM_THRESHOLD_MAX,
                    step = StudioViewModel.ENGINE_BLOOM_THRESHOLD_STEP,
                    isModified = abs(state.bloomThreshold - manifest.post.bloom.threshold) > 1e-4f,
                    sliderTag = "engine_slider_bloom_threshold",
                    chromeAlpha = chromeAlpha,
                    onValueChange = onBloomThresholdChanged,
                    onDragStateChanged = onSliderDragStateChanged,
                    onReset = onResetBloomThreshold,
                )
            }
        }
    }
}

/**
 * Row 2 of Studio's floating glass bottom dock: snappy horizontal `LazyRow` starting with
 * `"Presets"` followed by all package parameters ordered by group (with subtle inline group
 * dividers/badges) and the automatic `Engine` post controls.
 */
@Composable
fun ParameterWheelStrip(
    items: List<StudioControlItem>,
    selectedId: String,
    manifest: Manifest,
    state: StudioState,
    onSelect: (StudioControlItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val entries = remember(items) { buildStripEntries(items) }
    val listState = rememberLazyListState()

    val selectedEntryIndex = remember(entries, selectedId) {
        entries.indexOfFirst { it is StripEntry.Chip && it.item.id == selectedId }
    }
    LaunchedEffect(selectedEntryIndex) {
        if (selectedEntryIndex >= 0) {
            val visible = listState.layoutInfo.visibleItemsInfo
            val isFullyVisible = visible.any { info ->
                info.index == selectedEntryIndex &&
                    info.offset >= 0 &&
                    info.offset + info.size <= listState.layoutInfo.viewportEndOffset
            }
            if (!isFullyVisible) {
                listState.animateScrollToItem(index = (selectedEntryIndex - 1).coerceAtLeast(0))
            }
        }
    }

    LazyRow(
        state = listState,
        modifier = modifier
            .fillMaxWidth()
            .testTag("studio_param_strip"),
        contentPadding = PaddingValues(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items(
            items = entries,
            key = { entry ->
                when (entry) {
                    is StripEntry.GroupDivider -> "grp_${entry.key}"
                    is StripEntry.Chip -> "chip_${entry.item.id}"
                }
            },
        ) { entry ->
            when (entry) {
                is StripEntry.GroupDivider -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.padding(horizontal = 2.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .width(1.dp)
                                .height(16.dp)
                                .background(Color.White.copy(alpha = 0.16f)),
                        )
                        if (!entry.label.isNullOrBlank()) {
                            Text(
                                text = entry.label,
                                style = MaterialTheme.typography.labelMedium.copy(fontSize = 11.sp),
                                color = ObsidianTokens.TextSecondary.copy(alpha = 0.78f),
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                }
                is StripEntry.Chip -> {
                    val item = entry.item
                    val isSelected = item.id == selectedId
                    val isModified = isStudioControlModified(item, manifest, state)
                    val swatchColor = if (item is StudioControlItem.Param && item.spec is ParamSpec.ColorParam) {
                        val hex = state.colorHex(item.spec)
                        remember(hex) { HsvColor.hexToComposeColor(hex) }
                    } else {
                        null
                    }
                    val chipTag = if (item is StudioControlItem.Presets) {
                        "studio_tab_presets"
                    } else {
                        "studio_param_chip_${item.id}"
                    }

                    ParameterWheelChip(
                        label = item.label,
                        selected = isSelected,
                        modified = isModified,
                        swatchColor = swatchColor,
                        onClick = { onSelect(item) },
                        modifier = Modifier.testTag(chipTag),
                    )
                }
            }
        }
    }
}

private sealed interface StripEntry {
    data class GroupDivider(val key: String, val label: String?) : StripEntry
    data class Chip(val item: StudioControlItem) : StripEntry
}

private fun buildStripEntries(items: List<StudioControlItem>): List<StripEntry> {
    val out = ArrayList<StripEntry>(items.size + 6)
    var lastGroup: String? = null
    var seenNonPreset = false
    items.forEachIndexed { index, item ->
        if (item !is StudioControlItem.Presets) {
            val group = item.groupLabel
            if (!seenNonPreset || group != lastGroup) {
                out.add(StripEntry.GroupDivider(key = "${index}_${group.orEmpty()}", label = group))
                seenNonPreset = true
                lastGroup = group
            }
        }
        out.add(StripEntry.Chip(item))
    }
    return out
}

@Composable
private fun ParameterWheelChip(
    label: String,
    selected: Boolean,
    modified: Boolean,
    swatchColor: Color?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(12.dp)
    val bgColor = if (selected) ChipSelectedBg else ChipRestingBg
    val borderColor = if (selected) ChipSelectedBorder else ChipRestingBorder
    val textColor = if (selected) ObsidianTokens.TextPrimary else ChipRestingText

    Row(
        modifier = modifier
            .height(34.dp)
            .clip(shape)
            .background(bgColor, shape)
            .border(1.dp, borderColor, shape)
            .clickable(role = Role.Tab, onClick = onClick)
            .padding(horizontal = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (swatchColor != null) {
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(swatchColor)
                    .border(1.dp, Color.White.copy(alpha = 0.45f), CircleShape),
            )
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = textColor,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
        if (modified) {
            Box(
                modifier = Modifier
                    .size(5.dp)
                    .clip(CircleShape)
                    .background(if (selected) ObsidianTokens.PrimaryCta else ObsidianTokens.TextPrimary.copy(alpha = 0.75f)),
            )
        }
    }
}

@Composable
private fun PresetsStage(
    builtInPresets: List<BuiltInPreset>,
    userPresets: List<UserPreset>,
    selectedBuiltInName: String?,
    selectedUserPresetId: String?,
    onSelectBuiltIn: (String) -> Unit,
    onSelectUser: (String) -> Unit,
    onResetAll: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(26.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Presets",
                style = MaterialTheme.typography.titleSmall,
                color = ObsidianTokens.TextPrimary,
                maxLines = 1,
                modifier = Modifier.weight(1f),
            )
            val resetShape = RoundedCornerShape(8.dp)
            Row(
                modifier = Modifier
                    .clip(resetShape)
                    .background(Color(0x551A1E29), resetShape)
                    .border(1.dp, Color.White.copy(alpha = 0.14f), resetShape)
                    .clickable(role = Role.Button, onClick = onResetAll)
                    .padding(horizontal = 9.dp, vertical = 4.dp)
                    .testTag("studio_presets_reset_all"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    imageVector = VitroIcons.Reset,
                    contentDescription = null,
                    tint = ObsidianTokens.TextSecondary,
                    modifier = Modifier.size(13.dp),
                )
                Text(
                    text = "Reset all",
                    style = MaterialTheme.typography.labelMedium,
                    color = ObsidianTokens.TextPrimary,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }

        if (builtInPresets.isEmpty() && userPresets.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(36.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(
                    text = "No presets yet. Tap Save preset below to store this look.",
                    style = MaterialTheme.typography.bodySmall,
                    color = ObsidianTokens.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else {
            LazyRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                items(builtInPresets, key = { "builtin_${it.name}" }) { preset ->
                    val isSelected = preset.name == selectedBuiltInName
                    ChoicePill(
                        label = preset.name,
                        selected = isSelected,
                        onClick = { onSelectBuiltIn(preset.name) },
                        modifier = Modifier
                            .testTag("builtin_preset_${preset.name}")
                            .semantics { contentDescription = "Preset ${preset.name}" },
                    )
                }
                if (builtInPresets.isNotEmpty() && userPresets.isNotEmpty()) {
                    item(key = "presets_divider") {
                        Box(
                            modifier = Modifier
                                .padding(horizontal = 2.dp)
                                .width(1.dp)
                                .height(18.dp)
                                .background(Color.White.copy(alpha = 0.16f)),
                        )
                    }
                }
                items(userPresets, key = { "user_${it.id}" }) { preset ->
                    val isSelected = preset.id == selectedUserPresetId
                    ChoicePill(
                        label = preset.name,
                        selected = isSelected,
                        onClick = { onSelectUser(preset.id) },
                        modifier = Modifier
                            .testTag("user_preset_${preset.id}")
                            .semantics { contentDescription = "Saved preset ${preset.name}" },
                    )
                }
            }
        }
    }
}

@Composable
private fun FloatControlStage(
    label: String,
    groupLabel: String?,
    value: Float,
    defaultValue: Float,
    min: Float,
    max: Float,
    step: Float?,
    isModified: Boolean,
    sliderTag: String,
    chromeAlpha: () -> Float,
    onValueChange: (Float) -> Unit,
    onDragStateChanged: (Boolean) -> Unit,
    onReset: () -> Unit,
) {
    val readout = formatParamReadout(value = value, min = min, max = max, step = step)
    val readoutShadow = remember {
        Shadow(
            color = Color(0xAA000000),
            offset = Offset(0f, 1f),
            blurRadius = 6f,
        )
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(28.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.titleSmall.copy(shadow = readoutShadow),
                    color = ObsidianTokens.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!groupLabel.isNullOrBlank()) {
                    Text(
                        text = groupLabel,
                        style = MaterialTheme.typography.labelMedium.copy(fontSize = 11.sp),
                        color = ObsidianTokens.TextSecondary.copy(alpha = 0.75f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.graphicsLayer { alpha = chromeAlpha() },
                    )
                }
            }
            Text(
                text = readout,
                style = ObsidianMonoStyle.copy(
                    fontSize = 13.sp,
                    shadow = readoutShadow,
                ),
                color = ObsidianTokens.TextPrimary,
            )
            CompactResetButton(
                label = label,
                enabled = isModified,
                onClick = onReset,
                modifier = Modifier.graphicsLayer { alpha = chromeAlpha() },
            )
        }
        VitroSlider(
            value = value.coerceIn(min, max),
            onValueChange = onValueChange,
            onValueChangeFinished = { onDragStateChanged(false) },
            onDragStateChanged = onDragStateChanged,
            valueRange = min..max,
            step = step,
            defaultValue = defaultValue,
            contentDescription = label,
            touchHeight = 40.dp,
            modifier = Modifier
                .fillMaxWidth()
                .testTag(sliderTag),
        )
    }
}

@Composable
private fun ColorControlStage(
    spec: ParamSpec.ColorParam,
    groupLabel: String?,
    hex: String,
    isModified: Boolean,
    onOpen: () -> Unit,
    onReset: () -> Unit,
) {
    val swatchColor = remember(hex) { HsvColor.hexToComposeColor(hex) }
    val shape = RoundedCornerShape(12.dp)

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = spec.label,
                style = MaterialTheme.typography.titleSmall,
                color = ObsidianTokens.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!groupLabel.isNullOrBlank()) {
                Text(
                    text = groupLabel,
                    style = MaterialTheme.typography.labelMedium.copy(fontSize = 11.sp),
                    color = ObsidianTokens.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Row(
            modifier = Modifier
                .heightIn(min = 42.dp)
                .clip(shape)
                .background(ChipSelectedBg, shape)
                .border(1.dp, Color.White.copy(alpha = 0.22f), shape)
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
                    .border(1.dp, Color.White.copy(alpha = 0.40f), RoundedCornerShape(6.dp)),
            )
            Text(
                text = hex,
                style = ObsidianMonoStyle,
                color = ObsidianTokens.TextPrimary,
            )
        }
        CompactResetButton(
            label = spec.label,
            enabled = isModified,
            onClick = onReset,
        )
    }
}

@Composable
private fun BoolControlStage(
    spec: ParamSpec.BoolParam,
    groupLabel: String?,
    checked: Boolean,
    isModified: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    onReset: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = spec.label,
                style = MaterialTheme.typography.titleSmall,
                color = ObsidianTokens.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = if (!groupLabel.isNullOrBlank()) {
                    "$groupLabel  ${if (checked) "On" else "Off"}"
                } else {
                    if (checked) "On" else "Off"
                },
                style = MaterialTheme.typography.labelMedium.copy(fontSize = 11.sp),
                color = ObsidianTokens.TextSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = ObsidianTokens.TextPrimary,
                checkedTrackColor = ObsidianTokens.SurfaceSelected,
                checkedBorderColor = ObsidianTokens.HairlineBorderStrong,
                uncheckedThumbColor = ObsidianTokens.TextMuted,
                uncheckedTrackColor = ObsidianTokens.ControlTrack,
                uncheckedBorderColor = ObsidianTokens.HairlineControl,
            ),
            modifier = Modifier
                .testTag("param_bool_${spec.id}")
                .semantics { contentDescription = spec.label },
        )
        CompactResetButton(
            label = spec.label,
            enabled = isModified,
            onClick = onReset,
        )
    }
}

@Composable
private fun EnumControlStage(
    spec: ParamSpec.EnumParam,
    groupLabel: String?,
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
            modifier = Modifier
                .fillMaxWidth()
                .height(26.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = spec.label,
                style = MaterialTheme.typography.titleSmall,
                color = ObsidianTokens.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!groupLabel.isNullOrBlank()) {
                Text(
                    text = groupLabel,
                    style = MaterialTheme.typography.labelMedium.copy(fontSize = 11.sp),
                    color = ObsidianTokens.TextSecondary.copy(alpha = 0.75f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(modifier = Modifier.weight(1f))
            CompactResetButton(
                label = spec.label,
                enabled = isModified,
                onClick = onReset,
            )
        }

        LazyRow(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("param_enum_${spec.id}")
                .selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            items(spec.options, key = { it }) { option ->
                val isSelected = option == selected
                ChoicePill(
                    label = option,
                    selected = isSelected,
                    onClick = { onSelect(option) },
                    role = Role.RadioButton,
                    modifier = Modifier
                        .testTag("param_enum_option_${spec.id}_$option")
                        .semantics { contentDescription = "${spec.label}: $option" },
                )
            }
        }
    }
}

@Composable
private fun ChoicePill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    role: Role = Role.Button,
) {
    val shape = RoundedCornerShape(10.dp)
    val bgColor = if (selected) ChipSelectedBg else ChipRestingBg
    val borderColor = if (selected) ChipSelectedBorder else ChipRestingBorder
    val textColor = if (selected) ObsidianTokens.TextPrimary else ChipRestingText

    val clickModifier = if (role == Role.RadioButton) {
        Modifier.selectable(
            selected = selected,
            role = Role.RadioButton,
            onClick = onClick,
        )
    } else {
        Modifier.clickable(role = role, onClick = onClick)
    }

    Box(
        modifier = modifier
            .height(34.dp)
            .clip(shape)
            .background(bgColor, shape)
            .border(1.dp, borderColor, shape)
            .then(clickModifier)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = textColor,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun CompactResetButton(
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier
            .size(34.dp)
            .testTag("reset_$label"),
    ) {
        Icon(
            imageVector = VitroIcons.Reset,
            contentDescription = "Reset $label",
            tint = if (enabled) ObsidianTokens.TextPrimary else ObsidianTokens.TextMuted.copy(alpha = 0.34f),
            modifier = Modifier.size(16.dp),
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

private val ChipSelectedBg = Color(0xD9272B37)
private val ChipSelectedBorder = Color(0x5CFFFFFF)
private val ChipRestingBg = Color(0x66131620)
private val ChipRestingBorder = Color(0x1CFFFFFF)
private val ChipRestingText = Color(0xFFC4C7D0)
