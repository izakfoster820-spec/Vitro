package com.izakfoster.vitro.ui.common

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.izakfoster.vitro.ui.theme.ObsidianTokens
import java.util.Locale
import kotlin.math.abs
import kotlin.math.round
import kotlin.math.roundToInt

/**
 * Custom instrument-grade monochrome slider for Studio parameters and Settings.
 *
 * Renders a 3 dp rounded track, optional default-value tick mark, and a tactile 14 dp circular
 * thumb (scaling to 16 dp while dragging) inside a full interactive touch target, while
 * exposing standard accessibility range semantics (`ProgressBarRangeInfo` + `setProgress`).
 */
@Composable
fun VitroSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    step: Float? = null,
    defaultValue: Float? = null,
    onValueChangeFinished: (() -> Unit)? = null,
    onDragStateChanged: ((Boolean) -> Unit)? = null,
    enabled: Boolean = true,
    contentDescription: String? = null,
    touchHeight: Dp = 48.dp,
    modifier: Modifier = Modifier,
) {
    val min = valueRange.start
    val max = valueRange.endInclusive
    val span = (max - min).takeIf { it > 0f && it.isFinite() } ?: 1f
    val coercedValue = value.coerceIn(min, max)
    val fraction = ((coercedValue - min) / span).coerceIn(0f, 1f)
    val discreteSteps = remember(min, max, step) { computeDiscreteSteps(min, max, step) }

    val latestOnValueChange by rememberUpdatedState(onValueChange)
    val latestOnFinished by rememberUpdatedState(onValueChangeFinished)
    val latestOnDragStateChanged by rememberUpdatedState(onDragStateChanged)
    val latestMin by rememberUpdatedState(min)
    val latestMax by rememberUpdatedState(max)
    val latestStep by rememberUpdatedState(step)

    var widthPx by remember { mutableIntStateOf(0) }
    var isDragging by remember { mutableStateOf(false) }
    var dragX by remember { mutableFloatStateOf(0f) }

    DisposableEffect(Unit) {
        onDispose {
            if (isDragging) {
                isDragging = false
                latestOnDragStateChanged?.invoke(false)
            }
        }
    }

    val density = LocalDensity.current
    val horizontalInsetPx = with(density) { 8.dp.toPx() }

    fun valueForX(xPx: Float): Float {
        val usableWidth = (widthPx - horizontalInsetPx * 2f).coerceAtLeast(1f)
        val rawFraction = ((xPx - horizontalInsetPx) / usableWidth).coerceIn(0f, 1f)
        val rawValue = latestMin + rawFraction * (latestMax - latestMin)
        return snapSliderValue(rawValue, latestMin, latestMax, latestStep)
    }

    val thumbDiameter by animateDpAsState(
        targetValue = if (isDragging) 16.dp else 14.dp,
        animationSpec = tween(durationMillis = 110),
        label = "VitroSliderThumbDiameter",
    )

    val draggableState = rememberDraggableState { delta ->
        if (!enabled) return@rememberDraggableState
        dragX += delta
        latestOnValueChange(valueForX(dragX))
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(touchHeight)
            .onSizeChanged { widthPx = it.width }
            .semantics(mergeDescendants = true) {
                if (contentDescription != null) {
                    this.contentDescription = contentDescription
                }
                progressBarRangeInfo = ProgressBarRangeInfo(
                    current = coercedValue,
                    range = valueRange,
                    steps = discreteSteps,
                )
                setProgress { target ->
                    if (!enabled) return@setProgress false
                    val snapped = snapSliderValue(target, min, max, step)
                    latestOnValueChange(snapped)
                    latestOnFinished?.invoke()
                    true
                }
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectTapGestures(
                    onTap = { offset ->
                        latestOnValueChange(valueForX(offset.x))
                        latestOnFinished?.invoke()
                    },
                )
            }
            .draggable(
                state = draggableState,
                orientation = Orientation.Horizontal,
                enabled = enabled,
                onDragStarted = { startedPosition ->
                    isDragging = true
                    latestOnDragStateChanged?.invoke(true)
                    dragX = startedPosition.x
                    latestOnValueChange(valueForX(dragX))
                },
                onDragStopped = {
                    isDragging = false
                    latestOnDragStateChanged?.invoke(false)
                    latestOnFinished?.invoke()
                },
            ),
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val inset = 8.dp.toPx()
            val trackStart = inset
            val trackEnd = (size.width - inset).coerceAtLeast(trackStart)
            val trackWidth = (trackEnd - trackStart).coerceAtLeast(1f)
            val centerY = size.height / 2f

            val trackHeight = 3.dp.toPx()
            val trackTop = centerY - trackHeight / 2f
            val trackCorner = CornerRadius(trackHeight / 2f, trackHeight / 2f)

            val alphaScale = if (enabled) 1f else 0.45f

            // Subtle dark contrast backing so track stays legible over bright live shaders when ghosted
            val haloPad = 1.dp.toPx()
            drawRoundRect(
                color = Color(0x5509090B).copy(alpha = 0.34f * alphaScale),
                topLeft = Offset(trackStart - haloPad, trackTop - haloPad),
                size = Size(trackWidth + haloPad * 2f, trackHeight + haloPad * 2f),
                cornerRadius = CornerRadius((trackHeight + haloPad * 2f) / 2f, (trackHeight + haloPad * 2f) / 2f),
            )

            // Inactive track
            drawRoundRect(
                color = ObsidianTokens.SliderTrackInactive.copy(
                    alpha = ObsidianTokens.SliderTrackInactive.alpha * alphaScale,
                ),
                topLeft = Offset(trackStart, trackTop),
                size = Size(trackWidth, trackHeight),
                cornerRadius = trackCorner,
            )

            // Active fill
            val thumbX = trackStart + fraction * trackWidth
            val activeWidth = (thumbX - trackStart).coerceAtLeast(0f)
            if (activeWidth > 0.5f) {
                drawRoundRect(
                    color = ObsidianTokens.SliderTrackActive.copy(alpha = alphaScale),
                    topLeft = Offset(trackStart, trackTop),
                    size = Size(activeWidth, trackHeight),
                    cornerRadius = trackCorner,
                )
            }

            // Subtle default-value reference tick
            if (defaultValue != null && max > min && defaultValue in valueRange) {
                val defaultFraction = ((defaultValue - min) / span).coerceIn(0f, 1f)
                val defaultX = trackStart + defaultFraction * trackWidth
                val tickWidth = 1.5.dp.toPx()
                val tickHeight = 9.dp.toPx()
                drawRoundRect(
                    color = Color(0x66FFFFFF).copy(alpha = 0.48f * alphaScale),
                    topLeft = Offset(defaultX - tickWidth / 2f, centerY - tickHeight / 2f),
                    size = Size(tickWidth, tickHeight),
                    cornerRadius = CornerRadius(tickWidth / 2f, tickWidth / 2f),
                )
            }

            // Circular thumb with outer dark contrast ring and subtle inner machined ring
            val thumbRadius = thumbDiameter.toPx() / 2f
            val thumbCenter = Offset(thumbX, centerY)
            drawCircle(
                color = ObsidianTokens.Canvas,
                radius = thumbRadius + 1.5.dp.toPx(),
                center = thumbCenter,
            )
            drawCircle(
                color = ObsidianTokens.TextPrimary.copy(alpha = alphaScale),
                radius = thumbRadius,
                center = thumbCenter,
            )
            drawCircle(
                color = Color(0x2E09090B),
                radius = (thumbRadius - 2.dp.toPx()).coerceAtLeast(1f),
                center = thumbCenter,
                style = Stroke(width = 1.dp.toPx()),
            )
        }
    }
}

/**
 * Formats float slider readouts cleanly based on [step] and range, avoiding noisy 4-decimal
 * trailing zeros (e.g. `1.0000` -> `1.00`, `16.0000` -> `16` or `16.0`).
 */
fun formatParamReadout(
    value: Float,
    min: Float,
    max: Float,
    step: Float?,
): String {
    val clean = if (abs(value) < 1e-6f) 0f else value
    if (step != null && step.isFinite() && step > 0f) {
        return when {
            step >= 1f && abs(step - step.roundToInt()) < 1e-4f -> {
                String.format(Locale.US, "%.0f", clean)
            }
            step >= 0.1f && abs(step * 10f - (step * 10f).roundToInt()) < 1e-3f -> {
                String.format(Locale.US, "%.1f", clean)
            }
            step >= 0.01f -> {
                String.format(Locale.US, "%.2f", clean)
            }
            else -> {
                val formatted = String.format(Locale.US, "%.3f", clean)
                if (formatted.endsWith("0")) formatted.dropLast(1) else formatted
            }
        }
    }

    val span = (max - min).takeIf { it.isFinite() && it > 0f } ?: abs(clean)
    val decimals = when {
        span >= 100f -> 0
        span >= 10f -> 1
        else -> 2
    }
    return String.format(Locale.US, "%.${decimals}f", clean)
}

private fun snapSliderValue(raw: Float, min: Float, max: Float, step: Float?): Float {
    val clamped = raw.coerceIn(min, max)
    if (step == null || !step.isFinite() || step <= 0f) return clamped
    val snapped = min + round((clamped - min) / step) * step
    return snapped.coerceIn(min, max)
}

private fun computeDiscreteSteps(min: Float, max: Float, step: Float?): Int {
    if (step == null || !step.isFinite() || step <= 0f || max <= min) return 0
    val intervals = ((max - min) / step).roundToInt()
    val reconstructed = min + intervals * step
    if (abs(reconstructed - max) > step * 0.05f) return 0
    return if (intervals in 2..20) intervals - 1 else 0
}
