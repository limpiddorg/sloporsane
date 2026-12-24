package org.limpidd.sos.mobile

import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

private const val HighlightMillis = 4500L

// The attach header precedes the daemon's acknowledgement. Only a complete attach can arm the effect.
internal fun HistoryPage.unseenReply(): UnseenReply? {
    if (!session.flag("unseenCompletion") || page.flag("hasNewer") || terminal.obj("live").flag("executing") ||
        terminal.obj("info").flag("implementation_view") || session.str("discussion_id").isNotEmpty()) return null
    for (reply in messages.asReversed()) {
        if (reply.str("role") == "user") break
        if (reply.str("role") == "assistant" && !reply.flag("recap") && "compaction" !in reply &&
            "objective_plan" !in reply && "implementation_plan" !in reply && reply.hasVisibleText() && reply.str("id").isNotBlank()) {
            return UnseenReply(session.str("id"), reply.str("id"))
        }
    }
    return null
}

// A lazy row can leave composition and return. The one-shot belongs to its attachment, not the row.
internal class UnseenReply(private val session: String, private val message: String) {
    private var started = false
    fun matches(sessionId: String, row: MessageRow) = sessionId == session && row.lastPart && row.record.str("id") == message
    fun start(): Boolean {
        if (started) return false
        started = true
        return true
    }
}

internal fun replyLight(elapsed: Long, reduced: Boolean = false): Float {
    if (reduced) return if (elapsed < HighlightMillis) .13f else 0f
    val remaining = ((HighlightMillis - elapsed) / 1100f).coerceIn(0f, 1f)
    return remaining * remaining * (3 - 2 * remaining)
}

private fun fourth(x: Float) = x * x * x * x

@Composable
internal fun Modifier.replyHighlight(reply: UnseenReply?): Modifier {
    if (reply == null) return this
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    if (!lifecycle.isAtLeast(Lifecycle.State.RESUMED)) return this
    val reduced = LocalReducedMotion.current
    var displayed by remember(reply) { mutableStateOf(false) }
    val elapsed = remember(reply) { mutableLongStateOf(HighlightMillis) }
    LaunchedEffect(reply, displayed) {
        if (!displayed || !reply.start()) return@LaunchedEffect
        elapsed.longValue = 0
        if (reduced) {
            delay(HighlightMillis)
            elapsed.longValue = HighlightMillis
        } else {
            val start = withFrameMillis { it }
            while (elapsed.longValue < HighlightMillis) withFrameMillis { elapsed.longValue = it - start }
        }
    }
    return onGloballyPositioned { if (!it.boundsInWindow().isEmpty) displayed = true }.drawWithCache {
        // Paint into the existing gutters, without padding or clipping the selectable Markdown.
        val x = 8.dp.toPx()
        val y = 4.dp.toPx()
        val extent = Size(size.width + 2 * x, size.height + 2 * y)
        val outline = Path().apply { addRoundRect(RoundRect(-x, -y, size.width + x, size.height + y, CornerRadius(10.dp.toPx()))) }
        val wave = Path()
        val glint = Path()
        val reflection = FloatArray(81)
        onDrawBehind {
            val light = replyLight(elapsed.longValue, reduced)
            if (light == 0f) return@onDrawBehind
            clipPath(outline) {
                if (reduced) {
                    drawRect(Sand, Offset(-x, -y), extent, alpha = light)
                    return@clipPath
                }
                val time = elapsed.longValue / 1000f
                val sunlight = Brush.horizontalGradient(List(17) { i ->
                    Sand.copy(alpha = .056f + .048f * fourth(cos(PI.toFloat() * (i / 16f - .36f * time))))
                })
                drawRect(sunlight, Offset(-x, -y), extent, alpha = light)
                // Opposing currents, with a thin strip of reflected light tapering away from each crest.
                val tau = (2 * PI).toFloat()
                repeat(2) { k ->
                    val phase = if (k == 0) .40f * time else .33f - .54f * time
                    val level = .56f + .19f * k + .05f * cos(tau * (.43f * time + .4f * k))
                    val amplitude = minOf(extent.height * .15f, 34.dp.toPx()) * (1 - .18f * k)
                    wave.reset()
                    for (i in reflection.indices) {
                        val u = i / 80f
                        val theta = tau * (u * 1.24f * (1 + .29f * k) - phase)
                        val crest = cos(theta) + .19f * sin(2 * theta + .87f * time)
                        val h = extent.height * level - y - amplitude * crest
                        if (i == 0) wave.moveTo(-x, h) else wave.lineTo(u * extent.width - x, h)
                        reflection[i] = h - fourth(.5f + .5f * cos(theta - .25f)) * (2.5f + .8f * sin(theta + 3 * time)) * density
                    }
                    glint.reset()
                    glint.addPath(wave)
                    for (i in reflection.indices.reversed()) glint.lineTo(i / 80f * extent.width - x, reflection[i])
                    wave.lineTo(size.width + x, size.height + y)
                    wave.lineTo(-x, size.height + y)
                    drawPath(wave, Sand, alpha = light * if (k == 0) .056f else .065f)
                    drawPath(glint, Sand, alpha = light * .078f)
                }
            }
        }
    }
}
