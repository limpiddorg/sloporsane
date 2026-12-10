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
