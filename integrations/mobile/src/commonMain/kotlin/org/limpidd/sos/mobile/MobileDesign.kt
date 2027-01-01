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

internal enum class ChatIcon(path: String, private val strokeWidth: Float = 1.8f) {
    Flows("M2 6Q7 2 12 6T22 6 M2 12Q7 8 12 12T22 12 M2 18Q7 14 12 18T22 18", strokeWidth = 1.5f),
    Compass("M22 12A10 10 0 1 1 2 12A10 10 0 1 1 22 12 M16 7L13.5 13.5L8 17L10.5 10.5Z", 1.5f),
    Sailboat("M11 3V12H3Z M15 6V12H20Z M2 15H22L18 20H6Z", 1.5f),
    Chat("M3 16L2 22L8 21A10 10 0 1 0 3 16Z", 1.5f),
    RotateLayout(
        "M3.75 12.75H12.75a1.5 1.5 0 0 1 1.5 1.5v4.5a1.5 1.5 0 0 1 -1.5 1.5h-9a1.5 1.5 0 0 1 -1.5 -1.5v-4.5a1.5 1.5 0 0 1 1.5 -1.5Z " +
            "M3 7.5C4.8 5 7.1 3.75 10.5 3.75C15.47 3.75 19.5 7.78 19.5 12.75 M16 9.25L19.5 12.75L22.75 9.25",
    ),
    Triggers(
        "M5 3H9A2 2 0 0 1 11 5V9A2 2 0 0 1 9 11H5A2 2 0 0 1 3 9V5A2 2 0 0 1 5 3Z " +
            "M7 11V15A2 2 0 0 0 9 17H13 " +
            "M15 13H19A2 2 0 0 1 21 15V19A2 2 0 0 1 19 21H15A2 2 0 0 1 13 19V15A2 2 0 0 1 15 13Z",
        strokeWidth = 1.5f,
    ),
    Steps("M3 4H21V20H3ZM9 4V20"),
    Review("M4 4H20Q22 4 22 6V16Q22 18 20 18H9L3 22V18Q2 18 2 16V6Q2 4 4 4ZM7 9H17M7 13H13"),
    Checks("M9 3H15M10 3V10L4 19Q3 21 6 21H18Q21 21 20 19L14 10V3M7 15H17"),
    Code("M7 7L2 12L7 17M17 7L22 12L17 17M14 4L10 20"),
    Flag("M5 21V4Q9 1 13 4T20 4V14Q17 17 13 14T5 14"),
    Info("M21 12A9 9 0 1 1 3 12A9 9 0 1 1 21 12M12 11V16M12 7V7.5"),
    Stop("M6 6H18V18H6Z"),
    PauseCircle("M22 12A10 10 0 1 1 2 12A10 10 0 1 1 22 12 M9 8V16 M15 8V16"),
    CheckCircle("M22 12A10 10 0 1 1 2 12A10 10 0 1 1 22 12 M7 12L10 15L17 8"),
    CloseCircle("M22 12A10 10 0 1 1 2 12A10 10 0 1 1 22 12 M8 8L16 16 M8 16L16 8"),
    Inbox("M2 12L6 4H18L22 12V20H2Z M2 12H8L10 15H14L16 12H22"),
    Branch("M6 3V15M9 18A3 3 0 1 1 3 18A3 3 0 1 1 9 18M21 6A3 3 0 1 1 15 6A3 3 0 1 1 21 6M18 9Q18 17 9 18"),
    Lock("M5 11H19V21H5ZM8 11V7A4 4 0 0 1 16 7V11M12 15V17"),
    Up("M12 20V4M5 11L12 4L19 11"),
    Right("M9 6L15 12L9 18"),
    Last("M6 6L12 12L6 18 M18 6V18"),
    File("M5 3H14L19 8V21H5ZM14 3V8H19"),
    Copy("M9 11Q9 9 11 9H19Q21 9 21 11V19Q21 21 19 21H11Q9 21 9 19Z M5 15Q3 15 3 13V5Q3 3 5 3H13Q15 3 15 5"),
    Check("M4 12L9 17L20 6"),
    Back("M20 12H4 M11 5L4 12L11 19"),
    Close("M6 6L18 18 M6 18L18 6"),
    Search("M17 10A7 7 0 1 1 3 10A7 7 0 1 1 17 10M15 15L21 21"),
    FullScreen("M3 9V3H9 M15 3H21V9 M21 15V21H15 M9 21H3V15"),
    Download("M12 3V15 M7 10L12 15L17 10 M3 15V19Q3 21 5 21H19Q21 21 21 19V15"),
    Pencil("M4 15L16 3Q17.5 1.5 19 3L21 5Q22.5 6.5 21 8L9 20L2 22Z M14 5L19 10 M4 15L9 20"),
    Book("M2 5Q7 3 12 6Q17 3 22 5V18Q17 16 12 19Q7 16 2 18Z M12 6V19", 1.5f),
    BookOff("M2 2L22 22 M2 6V18Q7 16 12 19L14 18 M8 4.5L12 6Q17 3 22 5V17 M12 6V8 M12 16V19", 1.5f),
    BookRead("M22 10V5Q17 3 12 6Q7 3 2 5V18Q6 16.5 9 18 M12 6V13 " +
        "M11 17Q17 8 23 17Q17 26 11 17Z M18 17A1 1 0 1 1 16 17A1 1 0 1 1 18 17", 1.5f),
    BookWrite("M22 9V5Q17 3 12 6Q7 3 2 5V18Q7 16 12 19V6 M14.5 19L21 12.5L23 14.5L16.5 21L14 21.5Z M19 14.5L21 16.5", 1.5f),
    Plus("M4 12H20 M12 4V20"),
    Clock("M12 2A10 10 0 1 1 12 22A10 10 0 1 1 12 2 M12 6V12L17 15"),
    TemporaryChat("M3 16L2 22L8 21 M2 12Q2 10 2.8 8 M5 5Q6 4 8 2.8 M10.5 2.1Q12 1.8 14 2.2 " +
        "M17 3.3Q19 4.5 20 6 M21.5 9Q22 10 22 12 M21.5 15Q21 17 19.5 18.5 M17 20.7Q15 22 12 22"),
    Tag("M3 3H12L22 13L13 22L3 12Z M7 7A1 1 0 1 0 9 7A1 1 0 1 0 7 7"),
    Select("M3 5Q3 3 5 3H19Q21 3 21 5V19Q21 21 19 21H5Q3 21 3 19Z M7 12L10 15L17 8"),
    Refresh("M21 5V11H15 M3 19V13H9 M20 11A8 8 0 0 0 5 8 M4 13A8 8 0 0 0 19 16"),
    Mic("M9 5A3 3 0 0 1 15 5V11A3 3 0 0 1 9 11Z M5 11A7 7 0 0 0 19 11 M12 18V22"),
    Settings("M10 2H14L15 5L17 6L20 5L22 9L20 11V13L22 15L20 19L17 18L15 19L14 22H10L9 19L7 18L4 19L2 15L4 13V11L2 9L4 5L7 6L9 5Z M15.5 12A3.5 3.5 0 1 1 8.5 12A3.5 3.5 0 1 1 15.5 12Z"),
    Folder("M2 7Q2 5 4 5H9L12 8H20Q22 8 22 10V18Q22 20 20 20H4Q2 20 2 18Z"),
    Terminal("M4 5L10 11L4 17 M12 19H20"),
    Undo("M9 5L4 10L9 15 M4 10H15A5 5 0 0 1 15 20H11"),
    Redo("M15 5L20 10L15 15 M20 10H9A5 5 0 0 0 9 20H13"),
    Fork("M6 4A2 2 0 1 0 6 8A2 2 0 1 0 6 4 M18 4A2 2 0 1 0 18 8A2 2 0 1 0 18 4 M12 17A2 2 0 1 0 12 21A2 2 0 1 0 12 17 M6 8V10Q6 13 12 13Q18 13 18 10V8 M12 13V17");

    private val outline = PathParser().parsePathString(path).toPath()

    @Composable
    fun Draw(color: Color, modifier: Modifier = Modifier.size(18.dp)) {
        Canvas(modifier) {
            scale(size.width / 24f, pivot = Offset.Zero) {
                drawPath(outline, color, style = Stroke(strokeWidth, cap = StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round))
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
