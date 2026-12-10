package org.limpidd.sos.mobile

import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay
import kotlin.math.*

// Same grid, inks and wave equations as web/frontend/src/lib/workspace-sea.ts.
private const val WaveWidth = 1600
private const val WaveHeight = 400
private const val FirstRow = 30
private const val WaveScale = 1.0 / 1.2
private const val CellWidth = 10
private const val CellHeight = 20 * WaveScale
private const val WaveOpacity = 0.28f
private val Night = listOf(Color(0xFF254368), Color(0xFF2E527D), Color(0xFF3A6494), Color(0xFF4C7BAC))
private val NightTint = Night.map { ColorFilter.tint(it) }
private const val Syntax = "{}[]()<>=+-*/\\:;.,!?&|%^_0123456789abcdefABCDEF"
private val Code = listOf(
    "constagent={ready:true,id:0x2A};", "if(input.ok){sos.pause();}else{run();}",
    "letnext=queue[i+1]??null;", "async()=>({ok:true,value:42});",
    "for(i=0;i<64;i++){tick(i);}", "try{check(a!==b&&n>=0);}catch(e){retry(e);}",
    "data=[0,1,2,4,8,16];", "path.split('/').filter(Boolean);", "flags=(a|b)^0xff;bits>>=1;",
)
internal val WaveGlyphs = (Syntax + Code.joinToString("")).toSet().toList()
private const val GlyphWidth = 12
private const val GlyphHeight = 20
private val GlyphSize = IntSize(GlyphWidth, GlyphHeight)

@Composable
internal fun WorkspaceWaves(modifier: Modifier, animate: Boolean) {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    var elapsed by remember { mutableDoubleStateOf(8.0) }
    val running = animate && lifecycle.isAtLeast(Lifecycle.State.RESUMED) && !LocalReducedMotion.current
    LaunchedEffect(running) {
        if (!running) return@LaunchedEffect
        var last = withFrameNanos { it }
        while (true) {
            delay(84) // Cap at 12 FPS without waking at display refresh rate.
            val now = withFrameNanos { it }
            elapsed += min(.25, (now - last) / 1e9)
            last = now
        }
    }
    val measurer = rememberTextMeasurer(cacheSize = 0)
    val (atlas, order) = remember(measurer) {
        val image = ImageBitmap(WaveGlyphs.size * GlyphWidth, GlyphHeight)
        val style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 18.sp)
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(image), Size(image.width.toFloat(), GlyphHeight.toFloat())) {
            WaveGlyphs.forEachIndexed { index, glyph ->
                val layout = measurer.measure(glyph.toString(), style, density = Density(1f), softWrap = false, maxLines = 1)
                drawText(layout, Color.White, topLeft = Offset(index * GlyphWidth + (GlyphWidth - layout.size.width) / 2f,
                    (GlyphHeight - layout.size.height) / 2f))
            }
        }
        val pixels = IntArray(image.width * image.height)
        image.readPixels(pixels)
        val ink = IntArray(WaveGlyphs.size)
        pixels.forEachIndexed { index, pixel -> ink[(index % image.width) / GlyphWidth] += pixel ushr 24 }
        image to WaveGlyphs.indices.sortedBy { ink[it] }
    }
    Spacer(modifier.layout { measurable, constraints ->
        val inset = 42.dp.roundToPx()
        val waves = measurable.measure(constraints.offset(vertical = inset))
        layout(constraints.maxWidth, constraints.maxHeight) { waves.place(0, -inset) }
    }.drawWithCache {
        val width = (size.width / density).coerceIn(1f, WaveWidth.toFloat())
        val height = (size.height / density).coerceIn(1f, WaveHeight.toFloat())
        val grid = WaveGrid(width, height, order)
        onDrawBehind {
            clipRect {
                scale(size.width / width, density, pivot = Offset.Zero) {
                    grid.render(elapsed) { column, row, glyph, tone, fill, fade ->
                        val x = column * CellWidth
                        val y = (row * CellHeight).roundToInt()
                        val cellHeight = ((row + 1) * CellHeight).roundToInt() - y
                        val destination = IntSize(CellWidth, cellHeight)
                        if (fill > 0) drawRect(Night[tone], Offset(x.toFloat(), y.toFloat()),
                            Size(CellWidth.toFloat(), cellHeight.toFloat()), alpha = fill * WaveOpacity)
                        drawImage(atlas, srcOffset = IntOffset(glyph * GlyphWidth, 0), srcSize = GlyphSize,
                            dstOffset = IntOffset(x, y), dstSize = destination, alpha = fade * WaveOpacity, colorFilter = NightTint[tone])
                    }
                }
            }
        }
    })
}

internal class WaveGrid(width: Float, private val height: Float, private val order: List<Int>) {
    private val columns = ceil(width / CellWidth).toInt()
    private val rows = ceil(height / CellHeight).toInt()
    private val offset = floor((WaveWidth - width) / CellWidth / 2).toInt()
    private val surfaceOrder = order.filter { WaveGlyphs[it] !in "=_-" }
    private val ranks = DoubleArray(order.size).also { ranks -> order.forEachIndexed { rank, glyph -> ranks[glyph] = rank.toDouble() / (order.size - 1) } }
    private val density = Array(rows) { row ->
        val r = row + FirstRow
        val code = Code[r % Code.size]
        val start = (hash(0, r) * code.length).toInt()
        DoubleArray(columns) { column ->
            val c = column + offset
            val glyph = if (hash(c, r) < .25) Syntax[(hash(c + 67, r + 19) * Syntax.length).toInt()]
                else code[(c + start) % code.length]
            ranks[WaveGlyphs.indexOf(glyph)]
        }
    }
    private val crests = IntArray(columns)

    fun render(time: Double, cell: (column: Int, row: Int, glyph: Int, tone: Int, fill: Float, fade: Float) -> Unit) {
        for (c in 0 until columns) {
            val x = (((c + offset + .5) * CellWidth) / WaveWidth - .5) * 18
            crests[c] = 32 + (sin(x * .78 + time * .48) * .72 + sin(x * .31 - time * .33) * .42).roundToInt()
        }
        for (row in 0 until rows) {
            val r = row + FirstRow
            val a = -r * WaveScale * .52 + time * .70
            val b = r * WaveScale * .76 - time * .42
            val fade = (((row + .5) * CellHeight) / min(120f, height / 2)).coerceAtMost(1.0).toFloat()
            for (column in 0 until columns) {
                val surface = crests[column]
                if (r < surface) continue
                val c = (column + offset) * WaveScale
                val swell = sin(c * .10 + a) + sin(c * .045 + b) * .5
                val ramp = if (r == surface) surfaceOrder else order
                val glyph = ramp[((density[row][column] + swell * .075).coerceIn(0.0, 1.0) * ramp.lastIndex).roundToInt()]
                val tone = (((swell + 1.5) / 3).coerceIn(0.0, 1.0) * 3.95).toInt()
                val fill = fade * .5f * (r - surface) / max(1, FirstRow + rows - 1 - surface)
                cell(column, row, glyph, tone, fill, fade)
            }
        }
    }

    private fun hash(x: Int, y: Int): Double {
        val n = sin(x * 127.1 + y * 311.7) * 43758.5453
        return n - floor(n)
    }
}
