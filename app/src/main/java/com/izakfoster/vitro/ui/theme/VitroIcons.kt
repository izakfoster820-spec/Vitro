package com.izakfoster.vitro.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * Consistent 24 dp stroke vector icon set (1.6 dp stroke width).
 * Avoids pulling in `material-icons-extended` or using emoji as UI icons.
 */
object VitroIcons {

    val Add: ImageVector by lazy {
        strokeIcon("Add") {
            moveTo(12f, 5f); lineTo(12f, 19f)
            moveTo(5f, 12f); lineTo(19f, 12f)
        }
    }

    val ArrowBack: ImageVector by lazy {
        strokeIcon("ArrowBack") {
            moveTo(19f, 12f); lineTo(5f, 12f)
            moveTo(11f, 6f); lineTo(5f, 12f); lineTo(11f, 18f)
        }
    }

    val Settings: ImageVector by lazy {
        strokeIcon("Settings") {
            // Sliders/tuning glyph matching Vitro's shader studio role
            moveTo(4f, 7f); lineTo(20f, 7f)
            moveTo(4f, 12f); lineTo(20f, 12f)
            moveTo(4f, 17f); lineTo(20f, 17f)
            // Control stops
            moveTo(9f, 5f); lineTo(9f, 9f)
            moveTo(15f, 10f); lineTo(15f, 14f)
            moveTo(10f, 15f); lineTo(10f, 19f)
        }
    }

    val MoreVert: ImageVector by lazy {
        fillIcon("MoreVert") {
            circlePath(12f, 6f, 1.5f)
            circlePath(12f, 12f, 1.5f)
            circlePath(12f, 18f, 1.5f)
        }
    }

    val Delete: ImageVector by lazy {
        strokeIcon("Delete") {
            moveTo(4f, 7f); lineTo(20f, 7f)
            moveTo(9f, 7f); lineTo(9f, 5f); lineTo(15f, 5f); lineTo(15f, 7f)
            moveTo(6.5f, 7f); lineTo(7.5f, 19.5f); lineTo(16.5f, 19.5f); lineTo(17.5f, 7f)
            moveTo(10f, 11f); lineTo(10f, 16f)
            moveTo(14f, 11f); lineTo(14f, 16f)
        }
    }

    val Export: ImageVector by lazy {
        strokeIcon("Export") {
            moveTo(12f, 15f); lineTo(12f, 4f)
            moveTo(7.5f, 8.5f); lineTo(12f, 4f); lineTo(16.5f, 8.5f)
            moveTo(5f, 14f); lineTo(5f, 19f); lineTo(19f, 19f); lineTo(19f, 14f)
        }
    }

    val Check: ImageVector by lazy {
        strokeIcon("Check") {
            moveTo(5f, 12.5f); lineTo(9.5f, 17f); lineTo(19f, 7.5f)
        }
    }

    val Warning: ImageVector by lazy {
        strokeIcon("Warning") {
            moveTo(12f, 4.5f); lineTo(20.5f, 19f); lineTo(3.5f, 19f); close()
            moveTo(12f, 10f); lineTo(12f, 14f)
            moveTo(12f, 16.5f); lineTo(12f, 16.8f)
        }
    }

    val Error: ImageVector by lazy {
        strokeIcon("Error") {
            circlePath(12f, 12f, 8.5f)
            moveTo(9f, 9f); lineTo(15f, 15f)
            moveTo(15f, 9f); lineTo(9f, 15f)
        }
    }

    val Copy: ImageVector by lazy {
        strokeIcon("Copy") {
            moveTo(9f, 9f); lineTo(19f, 9f); lineTo(19f, 19f); lineTo(9f, 19f); close()
            moveTo(15f, 9f); lineTo(15f, 5f); lineTo(5f, 5f); lineTo(5f, 15f); lineTo(9f, 15f)
        }
    }

    val Close: ImageVector by lazy {
        strokeIcon("Close") {
            moveTo(6f, 6f); lineTo(18f, 18f)
            moveTo(18f, 6f); lineTo(6f, 18f)
        }
    }

    val Info: ImageVector by lazy {
        strokeIcon("Info") {
            circlePath(12f, 12f, 8.5f)
            moveTo(12f, 11f); lineTo(12f, 16f)
            moveTo(12f, 8f); lineTo(12f, 8.2f)
        }
    }

    val ShaderMark: ImageVector by lazy {
        strokeIcon("ShaderMark") {
            moveTo(12f, 3.5f); lineTo(20f, 12f); lineTo(12f, 20.5f); lineTo(4f, 12f); close()
            moveTo(12f, 7.5f); lineTo(16f, 12f); lineTo(12f, 16.5f); lineTo(8f, 12f); close()
        }
    }

    val Reset: ImageVector by lazy {
        strokeIcon("Reset") {
            moveTo(5f, 12f)
            arcToRelative(7f, 7f, 0f, isMoreThanHalf = true, isPositiveArc = true, 2.05f, 4.95f)
            moveTo(5f, 6.5f); lineTo(5f, 12f); lineTo(10.5f, 12f)
        }
    }

    val Unlock: ImageVector by lazy {
        strokeIcon("Unlock") {
            moveTo(6f, 11f); lineTo(18f, 11f); lineTo(18f, 20f); lineTo(6f, 20f); close()
            moveTo(8.5f, 11f); lineTo(8.5f, 7.5f)
            arcToRelative(3.5f, 3.5f, 0f, isMoreThanHalf = false, isPositiveArc = true, 6.7f, -1.4f)
            moveTo(12f, 14.5f); lineTo(12f, 16.5f)
        }
    }

    val Wake: ImageVector by lazy {
        strokeIcon("Wake") {
            circlePath(12f, 12f, 4f)
            moveTo(12f, 3f); lineTo(12f, 5.5f)
            moveTo(12f, 18.5f); lineTo(12f, 21f)
            moveTo(3f, 12f); lineTo(5.5f, 12f)
            moveTo(18.5f, 12f); lineTo(21f, 12f)
            moveTo(5.64f, 5.64f); lineTo(7.4f, 7.4f)
            moveTo(16.6f, 16.6f); lineTo(18.36f, 18.36f)
            moveTo(18.36f, 5.64f); lineTo(16.6f, 7.4f)
            moveTo(7.4f, 16.6f); lineTo(5.64f, 18.36f)
        }
    }

    val ChevronDown: ImageVector by lazy {
        strokeIcon("ChevronDown") {
            moveTo(6f, 9f); lineTo(12f, 15f); lineTo(18f, 9f)
        }
    }

    val ChevronUp: ImageVector by lazy {
        strokeIcon("ChevronUp") {
            moveTo(6f, 15f); lineTo(12f, 9f); lineTo(18f, 15f)
        }
    }

    private fun strokeIcon(
        name: String,
        strokeWidth: Float = 1.6f,
        block: androidx.compose.ui.graphics.vector.PathBuilder.() -> Unit,
    ): ImageVector = ImageVector.Builder(
        name = name,
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).path(
        fill = null,
        stroke = SolidColor(Color.White),
        strokeLineWidth = strokeWidth,
        strokeLineCap = StrokeCap.Round,
        strokeLineJoin = StrokeJoin.Round,
        pathBuilder = block,
    ).build()

    private fun fillIcon(
        name: String,
        block: androidx.compose.ui.graphics.vector.PathBuilder.() -> Unit,
    ): ImageVector = ImageVector.Builder(
        name = name,
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).path(
        fill = SolidColor(Color.White),
        pathBuilder = block,
    ).build()

    private fun androidx.compose.ui.graphics.vector.PathBuilder.circlePath(
        cx: Float,
        cy: Float,
        r: Float,
    ) {
        moveTo(cx + r, cy)
        arcToRelative(r, r, 0f, isMoreThanHalf = true, isPositiveArc = false, -2f * r, 0f)
        arcToRelative(r, r, 0f, isMoreThanHalf = true, isPositiveArc = false, 2f * r, 0f)
        close()
    }
}
