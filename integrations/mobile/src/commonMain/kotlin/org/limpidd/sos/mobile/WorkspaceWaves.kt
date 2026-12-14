package org.limpidd.sos.mobile

import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.VertexMode
import androidx.compose.ui.graphics.Vertices
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextMeasurer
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.*
import kotlin.time.TimeSource

// Same grid, inks and wave equations as web/frontend/src/lib/workspace-sea.ts.
private const val WaveWidth = 1600
private const val FirstRow = 30
private const val WaveScale = 1.0 / 1.2
private const val CellWidth = 10
private const val CellHeight = 20 * WaveScale
private const val WaveOpacity = 0.28f
private val Night = listOf(Color(0xFF254368), Color(0xFF2E527D), Color(0xFF3A6494), Color(0xFF4C7BAC))
private const val Syntax = "{}[]()<>=+-*/\\:;.,!?&|%^_0123456789abcdefABCDEF"
private val Code = listOf(
    "constagent={ready:true,id:0x2A};", "if(input.ok){sos.pause();}else{run();}",
    "letnext=queue[i+1]??null;", "async()=>({ok:true,value:42});",
    "for(i=0;i<64;i++){tick(i);}", "try{check(a!==b&&n>=0);}catch(e){retry(e);}",
    "data=[0,1,2,4,8,16];", "path.split('/').filter(Boolean);", "flags=(a|b)^0xff;bits>>=1;",
)
internal val WaveGlyphs = (Syntax + Code.joinToString("")).toSet().toList()

internal expect val supportsWaveMesh: Boolean

internal class WaveAtlas(val image: ImageBitmap, val order: List<Int>, val density: Float) {
    val glyphSize = IntSize(image.width / WaveGlyphs.size, image.height)
}

@Composable
internal fun rememberWaveAtlas(): WaveAtlas {
    val measurer = rememberTextMeasurer(cacheSize = 0)
    val density = LocalDensity.current.density
    return remember(measurer, density) { createWaveAtlas(measurer, density) }
}

internal fun createWaveAtlas(measurer: TextMeasurer, density: Float): WaveAtlas {
    // Decorative text follows screen density, not the user's reading font scale.
    val metrics = Density(density)
    val width = (CellWidth * density).roundToInt()
    val height = (CellHeight * density).roundToInt()
    val image = ImageBitmap(WaveGlyphs.size * width, height)
    val style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 15.sp)
    CanvasDrawScope().draw(metrics, LayoutDirection.Ltr, Canvas(image), Size(image.width.toFloat(), height.toFloat())) {
        WaveGlyphs.forEachIndexed { index, glyph ->
            val layout = measurer.measure(glyph.toString(), style, density = metrics, softWrap = false, maxLines = 1)
            drawText(layout, Color.White, topLeft = Offset(index * width + (width - layout.size.width) / 2f,
                (height - layout.size.height) / 2f))
        }
    }
    val pixels = IntArray(image.width * image.height)
    image.readPixels(pixels)
    val ink = IntArray(WaveGlyphs.size)
    pixels.forEachIndexed { index, pixel -> ink[(index % image.width) / width] += pixel ushr 24 }
    image.prepareToDraw()
    return WaveAtlas(image, WaveGlyphs.indices.sortedBy { ink[it] }, density)
}

@Composable
internal fun WorkspaceWaves(modifier: Modifier, animate: Boolean, atlas: WaveAtlas) {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val running = animate && lifecycle.isAtLeast(Lifecycle.State.RESUMED) && !LocalReducedMotion.current
    var extent by remember { mutableStateOf(IntSize.Zero) }
    val frame = remember(atlas) { mutableStateOf<WaveRenderer?>(null) }
    val elapsed = remember { mutableDoubleStateOf(8.0) }
    LaunchedEffect(extent, running, atlas) {
        val size = extent
        if (size.width == 0 || size.height == 0) return@LaunchedEffect
        val previous = frame.value
        if (previous != null) {
            if (!running && previous.extent == size) return@LaunchedEffect
            // Scale the last frame during keyboard and composer size animations instead of rebuilding every layout.
            delay(84)
        }
        var back: WaveRenderer? = null
        var last = TimeSource.Monotonic.markNow()
        while (true) {
            val time = elapsed.doubleValue
            // Only reuse a buffer once the UI has stopped recording from it. Canvas
            // copies the vertex data during recording; the shared atlas never changes.
            val next = withContext(Dispatchers.Default) {
                (back ?: WaveRenderer(size, atlas)).apply { update(time) }
            }
            back = frame.value?.takeIf { it.extent == size }
            frame.value = next
            if (!running) break
            delay(84)
            elapsed.doubleValue += min(.25, last.elapsedNow().inWholeNanoseconds / 1e9)
            last = TimeSource.Monotonic.markNow()
        }
    }
    Spacer(modifier.layout { measurable, constraints ->
        val inset = 58.dp.roundToPx()
        val waves = measurable.measure(constraints.offset(vertical = inset))
        layout(constraints.maxWidth, constraints.maxHeight) { waves.place(0, -inset) }
    }.onSizeChanged { extent = it }.graphicsLayer(clip = true).drawBehind {
        frame.value?.let { renderer ->
            scale(size.width / renderer.extent.width, size.height / renderer.extent.height, pivot = Offset.Zero) {
                renderer.draw(drawContext.canvas)
            }
        }
    })
}

internal class WaveRenderer(val extent: IntSize, private val atlas: WaveAtlas, useMesh: Boolean = supportsWaveMesh) {
    private val width = (extent.width / atlas.density).roundToInt().coerceIn(1, WaveWidth)
    private val height = (extent.height / atlas.density).roundToInt().coerceAtLeast(1)
    private val grid = WaveGrid(width.toFloat(), height.toFloat(), atlas.order)
    // Snap each edge independently so rounding never accumulates across the grid.
    private val x = IntArray(grid.columns + 1) { (it * CellWidth * extent.width.toFloat() / width).roundToInt() }
    private val y = IntArray(grid.rows + 1) { (it * CellHeight * extent.height / height).roundToInt() }
    private val mesh = if (useMesh && grid.columns * grid.rows * 4 <= UShort.MAX_VALUE.toInt()) WaveMesh(x, y, atlas) else null
    private val stamps = if (mesh != null) emptyList() else Night.map { tone ->
        Paint().apply { color = tone } to Paint().apply {
            colorFilter = ColorFilter.tint(tone)
            filterQuality = FilterQuality.None
        }
    }

    fun update(time: Double) {
        grid.render(time, changesOnly = true) { column, row, glyph, tone, fill, fade ->
            mesh?.update(row * grid.columns + column, glyph, Night[tone], fill, fade)
        }
    }

    fun draw(canvas: Canvas) {
        if (mesh != null) return mesh.draw(canvas)
        grid.forEachVisible { column, row, glyph, tone, fill, fade ->
            val left = x[column]
            val top = y[row]
            val (water, ink) = stamps[tone]
            if (fill > 0f) {
                water.alpha = fill * WaveOpacity
                canvas.drawRect(left.toFloat(), top.toFloat(), x[column + 1].toFloat(), y[row + 1].toFloat(), water)
            }
            ink.alpha = fade * WaveOpacity
            canvas.drawImageRect(atlas.image, IntOffset(glyph * atlas.glyphSize.width, 0), atlas.glyphSize,
                IntOffset(left, top), atlas.glyphSize, ink)
        }
    }
}

// Two draws for the entire sea: contiguous water cells, then unscaled glyphs.
private class WaveMesh(x: IntArray, y: IntArray, atlas: WaveAtlas) {
    private val glyphSize = atlas.glyphSize
    private val water: Vertices
    private val text: Vertices
    private val white = Paint().apply { color = Color.White }
    private val ink = Paint().apply {
        shader = ImageShader(atlas.image)
        filterQuality = FilterQuality.None
    }

    init {
        val count = x.lastIndex * y.lastIndex
        val corners = List(count * 4) { Offset.Zero }
        val colors = List(count * 4) { Color.Transparent }
        val triangles = intArrayOf(0, 1, 2, 0, 2, 3)
        val indices = List(count * 6) { it / 6 * 4 + triangles[it % 6] }
        water = Vertices(VertexMode.Triangles, corners, corners, colors, indices)
        text = Vertices(VertexMode.Triangles, corners, corners, colors, indices)
        for (row in 0 until y.lastIndex) for (column in 0 until x.lastIndex) {
            val index = row * x.lastIndex + column
            val left = x[column]
            val top = y[row]
            water.positions.quad(index, left, top, x[column + 1], y[row + 1])
            text.positions.quad(index, left, top, left + glyphSize.width, top + glyphSize.height)
        }
    }

    private fun FloatArray.quad(index: Int, left: Int, top: Int, right: Int, bottom: Int) {
        val start = index * 8
        this[start] = left.toFloat(); this[start + 1] = top.toFloat()
        this[start + 2] = right.toFloat(); this[start + 3] = top.toFloat()
        this[start + 4] = right.toFloat(); this[start + 5] = bottom.toFloat()
        this[start + 6] = left.toFloat(); this[start + 7] = bottom.toFloat()
    }

    fun update(index: Int, glyph: Int, color: Color, fill: Float, fade: Float) {
        val first = index * 4
        water.colors.fill(color.copy(alpha = fill * WaveOpacity).toArgb(), first, first + 4)
        text.colors.fill(color.copy(alpha = fade * WaveOpacity).toArgb(), first, first + 4)
        val left = glyph * glyphSize.width
        text.textureCoordinates.quad(index, left, 0, left + glyphSize.width, glyphSize.height)
    }

    fun draw(canvas: Canvas) {
        canvas.drawVertices(water, BlendMode.Modulate, white)
        canvas.drawVertices(text, BlendMode.Modulate, ink)
    }
}

internal class WaveGrid(width: Float, height: Float, private val order: List<Int>) {
    val columns = ceil(width / CellWidth).toInt()
    val rows = ceil(height / CellHeight).toInt()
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
    private val ink = IntArray(rows * columns) { -1 }
    private val fills = FloatArray(rows * columns)
    private val fades = FloatArray(rows) { (((it + .5) * CellHeight) / min(120f, height / 2)).coerceAtMost(1.0).toFloat() }

    // Canvases without mesh support stamp the same cached cells individually.
    inline fun forEachVisible(cell: (column: Int, row: Int, glyph: Int, tone: Int, fill: Float, fade: Float) -> Unit) {
        for (index in ink.indices) {
            val key = ink[index]
            if (key == -1) continue
            val row = index / columns
            cell(index % columns, row, key / Night.size, key % Night.size, fills[index], fades[row])
        }
    }

    inline fun render(time: Double, changesOnly: Boolean = false, cell: (column: Int, row: Int, glyph: Int, tone: Int, fill: Float, fade: Float) -> Unit) {
        for (c in 0 until columns) {
            val x = (((c + offset + .5) * CellWidth) / WaveWidth - .5) * 18
            crests[c] = 32 + (sin(x * .78 + time * .48) * 1.1 + sin(x * .31 - time * .33) * .58).roundToInt()
        }
        for (row in 0 until rows) {
            val r = row + FirstRow
            val a = -r * WaveScale * .52 + time * .70
            val b = r * WaveScale * .76 - time * .42
            val fade = fades[row]
            for (column in 0 until columns) {
                val surface = crests[column]
                val index = row * columns + column
                if (r < surface) {
                    if (changesOnly && ink[index] != -1) {
                        ink[index] = -1
                        cell(column, row, 0, 0, 0f, 0f)
                    }
                    continue
                }
                val c = (column + offset) * WaveScale
                val swell = sin(c * .10 + a) + sin(c * .045 + b) * .5
                val ramp = if (r == surface) surfaceOrder else order
                val glyph = ramp[((density[row][column] + swell * .075).coerceIn(0.0, 1.0) * ramp.lastIndex).roundToInt()]
                val tone = (((swell + 1.5) / 3).coerceIn(0.0, 1.0) * 3.95).toInt()
                val fill = fade * .5f * (r - surface) / max(1, FirstRow + rows - 1 - surface)
                if (changesOnly) {
                    val next = glyph * Night.size + tone
                    if (ink[index] == next && fills[index] == fill) continue
                    ink[index] = next
                    fills[index] = fill
                }
                cell(column, row, glyph, tone, fill, fade)
            }
        }
    }

    private fun hash(x: Int, y: Int): Double {
        val n = sin(x * 127.1 + y * 311.7) * 43758.5453
        return n - floor(n)
    }
}
