package org.limpidd.sos.mobile

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.imageResource
import org.limpidd.sos.mobile.resources.Res
import org.limpidd.sos.mobile.resources.d8
import kotlin.time.TimeMark

internal fun Record.isSkillActivity(tool: String = str("toolName")) =
    tool == "skill" || str("user_skill").isNotEmpty() || str("skill_script").isNotEmpty()

internal fun activityKinds(group: Record, items: List<Record>) = buildSet {
    addAll(group.words("kinds"))
    for (item in items) {
        add(when {
            item.str("kind") == "reasoning" -> "reasoning"
            item.str("toolName") == "read" -> "read"
            item.isSkillActivity() -> "skill"
            else -> "tools"
        })
        val metadata = item.obj("result").obj("metadata")
        if (metadata.str("refused_message_id").isNotEmpty() || metadata.items("permissions").ifEmpty { item.items("permissions") }
                .any { it.str("decision") == "ai_refused" }) add("refused")
    }
}

internal val ActivityEntryHeight = 24.dp

internal fun timelineIndent(mode: String) = if (mode == "slop" || mode == "sane") 15.dp else 0.dp

internal fun Modifier.activityBody() = padding(start = 12.dp).drawBehind {
    drawLine(SosColors.onSurface.copy(alpha = 0.1f), Offset.Zero, Offset(0f, size.height), 1.dp.toPx())
}.padding(start = 16.dp, top = 2.dp, bottom = 2.dp)

@Composable
internal fun TimelineHeader(mode: String, active: Boolean, expanded: Boolean, color: Color, toggle: () -> Unit,
                            content: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 32.dp).clickable(role = Role.Button, onClick = toggle)
        .padding(start = timelineIndent(mode))
        .semantics { stateDescription = listOfNotNull(if (active) "Working" else null, if (expanded) "Expanded" else "Collapsed").joinToString(", ") },
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Chevron(color, if (expanded) 0f else -90f)
        content()
    }
}

@Composable
internal fun ActivityHeader(active: Boolean, expanded: Boolean, count: Int, kinds: Set<String>, group: Record,
                            turnStart: TimeMark?, mode: String, toggle: () -> Unit) {
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    TimelineHeader(mode, active, expanded, color, toggle) {
        Muted("Activity")
        if (active) LoadingBuoy(color)
        fun markerColor(kind: String) = when (kind) {
            "reasoning" -> Lagoon
            "read" -> Sand
            "skill" -> Mint
            "refused" -> SlopModeColor
            else -> Coral
        }
        for (kind in listOf("tools", "reasoning", "read", "skill", "refused")) {
            if (kind in kinds) Box(Modifier.size(6.dp).background(markerColor(kind), RoundedCornerShape(2.dp)))
        }
        ActivityMetrics(count, group, if (active) turnStart else null, color)
    }
}

// Only this label needs to recompose each second, not every expanded tool in the group.
@Composable
private fun ActivityMetrics(count: Int, group: Record, turnStart: TimeMark?, color: Color) {
    val elapsed = if (turnStart != null) {
        val clock by produceState(turnStart.elapsedNow().inWholeMilliseconds, turnStart) {
            while (true) {
                value = turnStart.elapsedNow().inWholeMilliseconds
                delay(1000 - value % 1000)
            }
        }
        clock
    } else group.long("duration_ms") ?: group.obj("metadata").long("duration_ms")
    val rate = remember(group) { throughput(group.obj("model_call")) }
    val metrics = listOf(duration(elapsed), rate).filter(String::isNotBlank).joinToString(" · ")
    val steps = if (count == 1) "1 step" else "$count steps"
    Text("· $steps" + if (metrics.isBlank()) "" else " • $metrics", color = color, style = MaterialTheme.typography.bodySmall)
}

internal fun buoyFrame(elapsedNanos: Long): Int =
    ((elapsedNanos % 2_500_000_000L) * 200 / 2_500_000_000L).toInt()

@Composable
internal fun LoadingBuoy(color: Color, modifier: Modifier = Modifier.size(32.dp, 24.dp), active: Boolean = true) =
    AnimatedSignal(Res.drawable.d8, color, modifier, active)

@Composable
internal fun AnimatedSignal(resource: DrawableResource, color: Color, modifier: Modifier, active: Boolean) {
    // The lowest density qualifier prevents Compose from downsampling the cached atlas.
    val sheet = imageResource(resource)
    val cell = IntSize(sheet.width / 10, sheet.height / 20)
    val tint = remember(color) { ColorFilter.tint(color) }
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    var visible by remember { mutableStateOf(false) }
    val running = active && visible && lifecycle.isAtLeast(Lifecycle.State.RESUMED) && !LocalReducedMotion.current
    val frame = remember(running) { mutableIntStateOf(0) }
    if (running) LaunchedEffect(Unit) {
        val start = withFrameNanos { it }
        while (true) withFrameNanos { frame.intValue = buoyFrame(it - start) }
    }
    Canvas(modifier.onGloballyPositioned { visible = !it.boundsInWindow().isEmpty }.graphicsLayer()) {
        val i = frame.intValue
        val source = IntOffset(i % 10 * cell.width, i / 10 * cell.height)
        val fit = minOf(size.width / cell.width, size.height / cell.height)
        translate(center.x - cell.width * fit / 2, center.y - cell.height * fit / 2) {
            scale(fit, pivot = Offset.Zero) {
                drawImage(sheet, srcOffset = source, srcSize = cell, dstSize = cell, colorFilter = tint)
            }
        }
    }
}
