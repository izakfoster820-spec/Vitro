package com.izakfoster.vitro.ui.studio.controls

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import com.izakfoster.vitro.ui.theme.ObsidianMonoStyle
import com.izakfoster.vitro.ui.theme.ObsidianTokens
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure JVM HSV/RGB/Hex conversion utilities shared by [ColorPickerSheet] and unit tests.
 */
object HsvColor {
    private val HEX_REGEX = Regex("^#[0-9A-Fa-f]{6}$")

    data class Hsv(
        val hue: Float,
        val saturation: Float,
        val value: Float,
    )

    fun isValidHex(raw: String): Boolean = HEX_REGEX.matches(raw.trim())

    fun normalizeHex(raw: String): String? {
        val trimmed = raw.trim()
        return if (HEX_REGEX.matches(trimmed)) trimmed.uppercase(Locale.ROOT) else null
    }

    fun hexToHsv(hex: String): Hsv {
        val normalized = normalizeHex(hex) ?: return Hsv(0f, 0f, 1f)
        val rgb = normalized.substring(1).toInt(16)
        val r = ((rgb ushr 16) and 0xFF) / 255f
        val g = ((rgb ushr 8) and 0xFF) / 255f
        val b = (rgb and 0xFF) / 255f

        val max = maxOf(r, g, b)
        val min = minOf(r, g, b)
        val delta = max - min

        val hue = when {
            delta <= 1e-6f -> 0f
            max == r -> 60f * (((g - b) / delta) % 6f)
            max == g -> 60f * (((b - r) / delta) + 2f)
            else -> 60f * (((r - g) / delta) + 4f)
        }.let { if (it < 0f) it + 360f else it }

        val saturation = if (max <= 1e-6f) 0f else (delta / max).coerceIn(0f, 1f)
        val value = max.coerceIn(0f, 1f)
        return Hsv(hue = hue, saturation = saturation, value = value)
    }

    fun hsvToRgbBytes(hue: Float, saturation: Float, value: Float): Triple<Int, Int, Int> {
        val h = ((hue % 360f) + 360f) % 360f
        val s = saturation.coerceIn(0f, 1f)
        val v = value.coerceIn(0f, 1f)

        val c = v * s
        val x = c * (1f - abs(((h / 60f) % 2f) - 1f))
        val m = v - c

        val (rp, gp, bp) = when {
            h < 60f -> Triple(c, x, 0f)
            h < 120f -> Triple(x, c, 0f)
            h < 180f -> Triple(0f, c, x)
            h < 240f -> Triple(0f, x, c)
            h < 300f -> Triple(x, 0f, c)
            else -> Triple(c, 0f, x)
        }
        val r = ((rp + m) * 255f).roundToInt().coerceIn(0, 255)
        val g = ((gp + m) * 255f).roundToInt().coerceIn(0, 255)
        val b = ((bp + m) * 255f).roundToInt().coerceIn(0, 255)
        return Triple(r, g, b)
    }

    fun hsvToHex(hue: Float, saturation: Float, value: Float): String {
        val (r, g, b) = hsvToRgbBytes(hue, saturation, value)
        return String.format(Locale.ROOT, "#%02X%02X%02X", r, g, b)
    }

    fun hsvToComposeColor(hue: Float, saturation: Float, value: Float): Color {
        val (r, g, b) = hsvToRgbBytes(hue, saturation, value)
        return Color(red = r / 255f, green = g / 255f, blue = b / 255f)
    }

    fun hexToComposeColor(hex: String, fallback: Color = Color.White): Color {
        val normalized = normalizeHex(hex) ?: return fallback
        val rgb = normalized.substring(1).toInt(16)
        return Color(
            red = ((rgb ushr 16) and 0xFF) / 255f,
            green = ((rgb ushr 8) and 0xFF) / 255f,
            blue = (rgb and 0xFF) / 255f,
        )
    }

    /**
     * Synchronizes local HSV state with an external `#RRGGBB` value only when the RGB output
     * actually differs. Preserves [current.hue] for achromatic targets (`S == 0` or `V == 0`)
     * so pure black/white never snap the hue slider back to 0 degrees.
     */
    fun syncExternalHex(current: Hsv, externalHex: String): Hsv {
        val normalized = normalizeHex(externalHex) ?: return current
        val currentHex = hsvToHex(current.hue, current.saturation, current.value)
        if (normalized == currentHex) return current
        val parsed = hexToHsv(normalized)
        return if (parsed.saturation <= 1e-6f || parsed.value <= 1e-6f) {
            parsed.copy(hue = current.hue.coerceIn(0f, 360f))
        } else {
            parsed
        }
    }
}

/**
 * Hand-written Compose HSV color picker sheet with saturation/value canvas, hue bar,
 * current-vs-default swatch comparison, and validated `#RRGGBB` hex input (zero external
 * color-picker libraries, §7).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ColorPickerSheet(
    label: String,
    initialHex: String,
    defaultHex: String = initialHex,
    onColorChanged: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val normalizedInitial = HsvColor.normalizeHex(initialHex) ?: "#FFFFFF"
    val normalizedDefault = remember(defaultHex) { HsvColor.normalizeHex(defaultHex) ?: "#FFFFFF" }
    val defaultColor = remember(normalizedDefault) { HsvColor.hexToComposeColor(normalizedDefault) }

    // Keep local HSV state as the single source of truth while the sheet is open so:
    // 1. pointerInput gesture lambdas never read stale/recreated state instances, and
    // 2. dragging to pure black (V = 0) or white (S = 0) preserves the user's hue.
    val initialHsv = remember { HsvColor.hexToHsv(normalizedInitial) }
    val hueState = remember { mutableFloatStateOf(initialHsv.hue) }
    val saturationState = remember { mutableFloatStateOf(initialHsv.saturation) }
    val valueState = remember { mutableFloatStateOf(initialHsv.value) }
    var hexInput by remember { mutableStateOf(normalizedInitial) }
    var hexError by remember { mutableStateOf<String?>(null) }
    val focusManager = LocalFocusManager.current
    val currentOnColorChanged by rememberUpdatedState(onColorChanged)

    LaunchedEffect(normalizedInitial) {
        val current = HsvColor.Hsv(
            hue = hueState.floatValue,
            saturation = saturationState.floatValue,
            value = valueState.floatValue,
        )
        val localHex = HsvColor.hsvToHex(current.hue, current.saturation, current.value)
        if (normalizedInitial != localHex) {
            val synced = HsvColor.syncExternalHex(current, normalizedInitial)
            hueState.floatValue = synced.hue
            saturationState.floatValue = synced.saturation
            valueState.floatValue = synced.value
            hexInput = normalizedInitial
            hexError = null
        }
    }

    val applyHsv: (Float, Float, Float) -> Unit = { newH, newS, newV ->
        val clampedH = newH.coerceIn(0f, 360f)
        val clampedS = newS.coerceIn(0f, 1f)
        val clampedV = newV.coerceIn(0f, 1f)
        hueState.floatValue = clampedH
        saturationState.floatValue = clampedS
        valueState.floatValue = clampedV
        val hex = HsvColor.hsvToHex(clampedH, clampedS, clampedV)
        hexInput = hex
        hexError = null
        currentOnColorChanged(hex)
    }
    val currentApplyHsv by rememberUpdatedState(applyHsv)

    val hue = hueState.floatValue
    val saturation = saturationState.floatValue
    val value = valueState.floatValue
    val previewColor = HsvColor.hsvToComposeColor(hue, saturation, value)
    val currentNormalized = HsvColor.hsvToHex(hue, saturation, value)
    val isModified = currentNormalized != normalizedDefault

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = ObsidianTokens.Surface,
        contentColor = ObsidianTokens.TextPrimary,
        scrimColor = ObsidianTokens.GlassScrim,
        shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
        dragHandle = {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp, bottom = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .width(36.dp)
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(ObsidianTokens.HairlineControl),
                )
            }
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // Paired Default vs Current comparison swatch; tap left half to restore default.
                val swatchShape = RoundedCornerShape(8.dp)
                Row(
                    modifier = Modifier
                        .width(56.dp)
                        .height(30.dp)
                        .clip(swatchShape)
                        .border(1.dp, ObsidianTokens.HairlineControl, swatchShape),
                ) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .background(defaultColor)
                            .then(
                                if (isModified) {
                                    Modifier
                                        .clickable(role = Role.Button) {
                                            val synced = HsvColor.syncExternalHex(
                                                current = HsvColor.Hsv(
                                                    hue = hueState.floatValue,
                                                    saturation = saturationState.floatValue,
                                                    value = valueState.floatValue,
                                                ),
                                                externalHex = normalizedDefault,
                                            )
                                            currentApplyHsv(synced.hue, synced.saturation, synced.value)
                                        }
                                        .semantics {
                                            contentDescription = "Reset $label to default $normalizedDefault"
                                        }
                                } else {
                                    Modifier
                                },
                            ),
                    )
                    Box(
                        modifier = Modifier
                            .width(1.dp)
                            .fillMaxHeight()
                            .background(ObsidianTokens.HairlineControl),
                    )
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .background(previewColor),
                    )
                }

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.titleMedium,
                        color = ObsidianTokens.TextPrimary,
                    )
                    Text(
                        text = if (isModified) "Default $normalizedDefault" else "Default",
                        style = ObsidianMonoStyle,
                        color = ObsidianTokens.TextSecondary,
                    )
                }

                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(
                        text = "Done",
                        style = MaterialTheme.typography.labelLarge,
                        color = ObsidianTokens.TextPrimary,
                    )
                }
            }

            // Functional HSV Saturation / Value canvas (sole color field alongside the preview swatch).
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(192.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .testTag("color_picker_sv_canvas")
                    .semantics { contentDescription = "$label saturation and brightness picker" }
                    .pointerInput(Unit) {
                        detectTapGestures { offset ->
                            val s = (offset.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                            val v = 1f - (offset.y / size.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                            currentApplyHsv(hueState.floatValue, s, v)
                        }
                    }
                    .pointerInput(Unit) {
                        detectDragGestures { change, _ ->
                            change.consume()
                            val s = (change.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                            val v = 1f - (change.position.y / size.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                            currentApplyHsv(hueState.floatValue, s, v)
                        }
                    },
            ) {
                val pureHue = HsvColor.hsvToComposeColor(hue, 1f, 1f)
                drawRect(color = pureHue)
                drawRect(
                    brush = Brush.horizontalGradient(
                        colors = listOf(Color.White, Color.Transparent),
                    ),
                )
                drawRect(
                    brush = Brush.verticalGradient(
                        colors = listOf(Color.Transparent, Color.Black),
                    ),
                )
                val borderStroke = 1.dp.toPx()
                val corner = CornerRadius(12.dp.toPx(), 12.dp.toPx())
                drawRoundRect(
                    color = ObsidianTokens.HairlineControl,
                    topLeft = Offset(borderStroke / 2f, borderStroke / 2f),
                    size = Size(size.width - borderStroke, size.height - borderStroke),
                    cornerRadius = corner,
                    style = Stroke(width = borderStroke),
                )
                val cx = saturation * size.width
                val cy = (1f - value) * size.height
                drawCircle(
                    color = ObsidianTokens.Canvas,
                    radius = 9.dp.toPx(),
                    center = Offset(cx, cy),
                    style = Stroke(width = 2.dp.toPx()),
                )
                drawCircle(
                    color = ObsidianTokens.TextPrimary,
                    radius = 7.5.dp.toPx(),
                    center = Offset(cx, cy),
                    style = Stroke(width = 1.5.dp.toPx()),
                )
            }

            // Hue slider bar with full 48 dp touch height.
            val hueStops = remember {
                listOf(
                    Color(0xFFFF0000),
                    Color(0xFFFFFF00),
                    Color(0xFF00FF00),
                    Color(0xFF00FFFF),
                    Color(0xFF0000FF),
                    Color(0xFFFF00FF),
                    Color(0xFFFF0000),
                )
            }
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("color_picker_hue_bar")
                    .semantics { contentDescription = "$label hue slider" }
                    .pointerInput(Unit) {
                        detectTapGestures { offset ->
                            val newHue = (offset.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f) * 360f
                            currentApplyHsv(newHue, saturationState.floatValue, valueState.floatValue)
                        }
                    }
                    .pointerInput(Unit) {
                        detectDragGestures { change, _ ->
                            change.consume()
                            val newHue = (change.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f) * 360f
                            currentApplyHsv(newHue, saturationState.floatValue, valueState.floatValue)
                        }
                    },
            ) {
                val barHeight = 18.dp.toPx()
                val top = (size.height - barHeight) / 2f
                val corner = CornerRadius(9.dp.toPx(), 9.dp.toPx())
                drawRoundRect(
                    brush = Brush.horizontalGradient(colors = hueStops),
                    topLeft = Offset(0f, top),
                    size = Size(size.width, barHeight),
                    cornerRadius = corner,
                )
                drawRoundRect(
                    color = ObsidianTokens.HairlineControl,
                    topLeft = Offset(0f, top),
                    size = Size(size.width, barHeight),
                    cornerRadius = corner,
                    style = Stroke(width = 1.dp.toPx()),
                )
                val thumbRadius = 9.dp.toPx()
                val thumbX = ((hue / 360f).coerceIn(0f, 1f) * size.width)
                    .coerceIn(thumbRadius, (size.width - thumbRadius).coerceAtLeast(thumbRadius))
                val thumbCenter = Offset(thumbX, size.height / 2f)
                drawCircle(
                    color = ObsidianTokens.Canvas,
                    radius = thumbRadius + 1.5.dp.toPx(),
                    center = thumbCenter,
                )
                drawCircle(
                    color = ObsidianTokens.TextPrimary,
                    radius = thumbRadius,
                    center = thumbCenter,
                )
                drawCircle(
                    color = HsvColor.hsvToComposeColor(hue, 1f, 1f),
                    radius = thumbRadius - 2.5.dp.toPx(),
                    center = thumbCenter,
                )
            }

            OutlinedTextField(
                value = hexInput,
                onValueChange = { raw ->
                    hexInput = raw
                    val normalized = HsvColor.normalizeHex(raw)
                    if (normalized != null) {
                        val synced = HsvColor.syncExternalHex(
                            current = HsvColor.Hsv(
                                hue = hueState.floatValue,
                                saturation = saturationState.floatValue,
                                value = valueState.floatValue,
                            ),
                            externalHex = normalized,
                        )
                        hueState.floatValue = synced.hue
                        saturationState.floatValue = synced.saturation
                        valueState.floatValue = synced.value
                        hexError = null
                        currentOnColorChanged(normalized)
                    } else {
                        hexError = "Enter a 6-digit hex color (e.g. #FFB060)."
                    }
                },
                label = { Text("Hex color") },
                textStyle = ObsidianMonoStyle.copy(color = ObsidianTokens.TextPrimary),
                singleLine = true,
                isError = hexError != null,
                supportingText = hexError?.let { msg ->
                    {
                        Text(
                            text = msg,
                            color = ObsidianTokens.ErrorText,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                },
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.Characters,
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(
                    onDone = { focusManager.clearFocus() },
                ),
                shape = RoundedCornerShape(10.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = ObsidianTokens.ControlTrack,
                    unfocusedContainerColor = ObsidianTokens.ControlTrack,
                    focusedBorderColor = ObsidianTokens.HairlineBorderStrong,
                    unfocusedBorderColor = ObsidianTokens.HairlineControl,
                    errorBorderColor = ObsidianTokens.Error,
                    focusedTextColor = ObsidianTokens.TextPrimary,
                    unfocusedTextColor = ObsidianTokens.TextPrimary,
                    focusedLabelColor = ObsidianTokens.TextSecondary,
                    unfocusedLabelColor = ObsidianTokens.TextSecondary,
                    cursorColor = ObsidianTokens.TextPrimary,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("color_picker_hex_input"),
            )
        }
    }
}
