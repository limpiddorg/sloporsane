package org.limpidd.sos.mobile

import androidx.compose.animation.core.*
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
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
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
        if (active) InlineHelm(color)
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

// Match the web Helm.svelte viewBox and motion.ts. Keep the angles unwrapped for full spins.
@Composable
internal fun InlineHelm(color: Color, modifier: Modifier = Modifier.size(24.dp), spinning: Boolean = true) {
    val spoke = remember { PathParser().parsePathString(
        "M-2.8 -9 L-3.5 -31 Q-5 -32 -3 -34 C-2 -38 -5 -40 -4.5 -44 C-4 -50 4 -50 4.5 -44 C5 -40 2 -38 3 -34 Q5 -32 3.5 -31 L2.8 -9Z"
    ).toPath() }
    val angle = if (!spinning || LocalReducedMotion.current) null else {
        val motion = remember {
            val swing = CubicBezierEasing(.36f, 0f, .64f, 1f)
            val spin = CubicBezierEasing(.43f, 0f, .56f, 1f)
            infiniteRepeatable(keyframes<Float> {
                durationMillis = 4320
                -8f at 0 using swing
                16f at 460 using swing
                -28f at 1080 using spin
                368f at 2160 using swing
                344f at 2620 using swing
                388f at 3240 using spin
                -8f at 4320
            })
        }
        rememberInfiniteTransition(label = "Helm").animateFloat(-8f, -8f, motion, label = "Rotation")
    }
    Canvas(modifier.graphicsLayer { rotationZ = angle?.value ?: 0f }) {
        translate(center.x, center.y) {
            scale(size.width / 100f, pivot = Offset.Zero) {
                repeat(8) { rotate(it * 45f, pivot = Offset.Zero) { drawPath(spoke, color) } }
                drawCircle(color, 30f, Offset.Zero, style = Stroke(8f))
                drawCircle(color, 8f, Offset.Zero, style = Stroke(8f))
            }
        }
    }
}
