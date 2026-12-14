package org.limpidd.sos.mobile

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.jetbrains.compose.resources.ExperimentalResourceApi
import org.jetbrains.compose.resources.Font
import org.limpidd.sos.mobile.resources.Res
import org.limpidd.sos.mobile.resources.dm_sans
import org.limpidd.sos.mobile.resources.dm_sans_italic

internal val LocalReducedMotion = staticCompositionLocalOf { false }
internal val SosShapes = Shapes(
    extraSmall = RoundedCornerShape(2.dp), small = CompactShape, medium = CompactShape,
    large = RoundedCornerShape(14.dp), extraLarge = RoundedCornerShape(18.dp),
)

@Composable
internal fun SosTheme(content: @Composable () -> Unit) {
    val motion = rememberCoroutineScope().coroutineContext[MotionDurationScale]
    val reduced = LocalReducedMotion.current || motion?.scaleFactor == 0f
    CompositionLocalProvider(LocalReducedMotion provides reduced) {
        MaterialTheme(colorScheme = SosColors, typography = sosTypography(), shapes = SosShapes, content = content)
    }
}

@OptIn(ExperimentalResourceApi::class)
@Composable
private fun sosTypography(): Typography {
    @Composable fun face(weight: FontWeight) = Font(Res.font.dm_sans, weight,
        variationSettings = FontVariation.Settings(FontVariation.weight(weight.weight)))
    val font = FontFamily(
        face(FontWeight.Normal), face(FontWeight.Medium), face(FontWeight.SemiBold), face(FontWeight.Bold),
        Font(Res.font.dm_sans_italic, style = FontStyle.Italic),
    )
    fun style(size: Int, line: Int, weight: FontWeight = FontWeight.Normal) =
        TextStyle(fontFamily = font, fontSize = size.sp, lineHeight = line.sp, fontWeight = weight)
    return Typography(
        headlineSmall = style(24, 32), titleLarge = style(18, 26, FontWeight.SemiBold),
        titleMedium = style(15, 22, FontWeight.SemiBold), titleSmall = style(13, 18, FontWeight.Medium),
        bodyLarge = style(14, 23), bodyMedium = style(14, 21), bodySmall = style(12, 18),
        labelLarge = style(13, 18, FontWeight.Medium), labelMedium = style(12, 18), labelSmall = style(11, 16),
    )
}

internal enum class ChatIcon(path: String) {
    Copy("M9 11Q9 9 11 9H19Q21 9 21 11V19Q21 21 19 21H11Q9 21 9 19Z M5 15Q3 15 3 13V5Q3 3 5 3H13Q15 3 15 5"),
    Check("M4 12L9 17L20 6"),
    Back("M20 12H4 M11 5L4 12L11 19"),
    Close("M6 6L18 18 M6 18L18 6"),
    Plus("M4 12H20 M12 4V20"),
    Refresh("M21 5V11H15 M3 19V13H9 M20 11A8 8 0 0 0 5 8 M4 13A8 8 0 0 0 19 16"),
    Plug("M8 3V8 M16 3V8 M4 8H20 M6 8V12A6 6 0 0 0 18 12V8 M12 18V22"),
    Shield("M12 2Q16 5 21 5V11Q21 18 12 22Q3 18 3 11V5Q8 5 12 2Z M8 12L11 15L16 9"),
    Layers("M2 7L12 2L22 7L12 12Z M2 12L12 17L22 12 M2 17L12 22L22 17"),
    Sparkles("M10 5Q10 13 2 13Q10 13 10 21Q10 13 18 13Q10 13 10 5Z M19 2V8 M16 5H22"),
    Warning("M10.3 4Q12 1 13.7 4L22 18Q23 21 20 21H4Q1 21 2 18Z M12 9V13 M12 17V17.2"),
    Settings("M10 2H14L15 5L17 6L20 5L22 9L20 11V13L22 15L20 19L17 18L15 19L14 22H10L9 19L7 18L4 19L2 15L4 13V11L2 9L4 5L7 6L9 5Z M15.5 12A3.5 3.5 0 1 1 8.5 12A3.5 3.5 0 1 1 15.5 12Z"),
    Folder("M2 7Q2 5 4 5H9L12 8H20Q22 8 22 10V18Q22 20 20 20H4Q2 20 2 18Z"),
    Undo("M9 5L4 10L9 15 M4 10H15A5 5 0 0 1 15 20H11"),
    Redo("M15 5L20 10L15 15 M20 10H9A5 5 0 0 0 9 20H13"),
    Fork("M6 4A2 2 0 1 0 6 8A2 2 0 1 0 6 4 M18 4A2 2 0 1 0 18 8A2 2 0 1 0 18 4 M12 17A2 2 0 1 0 12 21A2 2 0 1 0 12 17 M6 8V10Q6 13 12 13Q18 13 18 10V8 M12 13V17");

    private val outline = PathParser().parsePathString(path).toPath()

    @Composable
    fun Draw(color: Color, modifier: Modifier = Modifier.size(18.dp)) {
        Canvas(modifier) {
            scale(size.width / 24f, pivot = Offset.Zero) {
                drawPath(outline, color, style = Stroke(1.8f, cap = StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round))
            }
        }
    }
}

@Composable
internal fun Chevron(color: Color, rotation: Float = 0f) {
    Canvas(Modifier.size(14.dp).rotate(rotation)) {
        val middle = center + Offset(0f, 2.dp.toPx())
        val arm = 4.dp.toPx()
        val stroke = 1.5.dp.toPx()
        drawLine(color, middle - Offset(arm, arm), middle, stroke, StrokeCap.Round)
        drawLine(color, middle + Offset(arm, -arm), middle, stroke, StrokeCap.Round)
    }
}

private val SaneGlyph = PathParser().parsePathString(
    "M5.2 1.6c1.7-.6 3.3.6 4.1 1.9.8 1.2 1.6 2.4 1.1 3.9-.6 1.8-2.6 3.3-4.6 3.1-1.6-.2-2.3-1.2-3.5-1.6C1 8.5.9 6.9 1.6 5.4c.7-1.6 1.9-3.2 3.6-3.8Z",
).toPath()
private val SlopGlyph = PathParser().parsePathString("M6 1.8 10.6 10H1.4Z").toPath()

@Composable
internal fun ModeGlyph(mode: String) {
    if (mode != "sane" && mode != "slop") return
    val sane = mode == "sane"
    val color = if (sane) SaneModeColor else SlopModeColor
    val glyph = if (sane) SaneGlyph else SlopGlyph
    Canvas(Modifier.size(11.dp).semantics { contentDescription = if (sane) "Sane" else "Slop"; role = Role.Image }) {
        scale(size.width / 12f, pivot = Offset.Zero) {
            drawPath(glyph, color)
            drawPath(glyph, color, style = Stroke(1.6f, join = androidx.compose.ui.graphics.StrokeJoin.Round))
        }
    }
}
