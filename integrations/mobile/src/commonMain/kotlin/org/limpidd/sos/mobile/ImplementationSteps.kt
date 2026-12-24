package org.limpidd.sos.mobile

import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal fun Record.skipped() = flag("unnecessary") || (flag("complete") && items("diffs").isEmpty())

internal fun Record.finalizedParts(): Int {
    val parts = items("substeps")
    if (obj("validation").flag("started")) return parts.size
    return parts.count { it.flag("finalized") || it.flag("complete") || it.flag("unnecessary") }
}

@Composable
internal fun ImplementationHeading(label: String, status: String, title: String, working: Boolean = false,
                                   shimmer: Modifier = Modifier) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        Text(label.uppercase(), color = Lagoon, style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold, letterSpacing = 1.5.sp)
        Text("·", color = SosColors.onSurfaceVariant)
        if (working) LoadingBuoy(Lagoon)
        Text(status, shimmer, color = SosColors.onSurfaceVariant, style = MaterialTheme.typography.titleSmall)
    }
    Text(title, Modifier.padding(top = 9.dp, bottom = 10.dp), style = MaterialTheme.typography.headlineSmall,
        fontWeight = FontWeight.SemiBold, color = Sand)
}

@Composable
internal fun ActionDivider() = HorizontalDivider(Modifier.padding(top = 22.dp, bottom = 16.dp), color = ImplementationLine)

@Composable
internal fun ActionHint(text: String) = Text(text, Modifier.padding(bottom = 10.dp), color = SosColors.onSurfaceVariant,
    style = MaterialTheme.typography.titleSmall)

@Composable
private fun validationShimmer(validating: Boolean): Modifier {
    if (!validating || LocalReducedMotion.current) return Modifier
    val phase = rememberInfiniteTransition(label = "Technical checks").animateFloat(0f, 1f,
        infiniteRepeatable(tween(1000, easing = LinearEasing), RepeatMode.Reverse), label = "Validating")
    return Modifier.graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
        drawContent()
        val center = phase.value * size.width
        val radius = size.width * .28f
        if (radius > 0) drawRect(Brush.horizontalGradient(listOf(Color.Transparent, Color.White.copy(alpha = .8f), Color.Transparent),
            center - radius, center + radius), blendMode = BlendMode.SrcAtop)
    }
}

@Composable
internal fun StepContent(label: String, plan: Record, built: Record, active: Boolean, paused: Boolean, correcting: Boolean,
                         archived: Boolean, state: MobileState, controller: MobileController) {
    val whole = built.obj("whole")
    val validation = built.obj("validation")
    val parts = built.items("substeps")
    val definitions = plan.items("substeps")
    val preparing = correcting || built.flag("preparing")
    val working = active && !preparing
    val validating = working && validation.flag("started")
    val shimmer = validationShimmer(validating)
    val status = when {
        archived -> "Read-only"
        preparing -> "Preparing"
        validating -> "Validating"
        working -> "Building"
        paused -> "Interrupted"
        whole.flag("reviewed") -> "Validated"
        whole.flag("complete") -> "Ready for review"
        else -> "Planned"
    }
    ImplementationHeading(label, status, plan.str("title"), active || correcting, shimmer)
    val intro = if (correcting) state.implementation.str("proposed_rework") else built.str("correction_request")
    CompositionLocalProvider(LocalContentColor provides Lagoon) {
        Markdown(intro.ifBlank { whole.str("explanation").ifBlank { plan.str("objective") } })
    }
    if (preparing && !archived && state.retry.isEmpty()) Text(if (state.implementation.flag("preparing_workspace"))
        "Preparing workspace…" else "Preparing implementation…", Modifier.padding(top = 12.dp), color = Lagoon)
    val done = if (correcting) 0 else built.finalizedParts()
    val total = definitions.size
    if (total > 0) Row(Modifier.fillMaxWidth().padding(vertical = 24.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Text("$done / $total", color = Lagoon, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
        val fraction = (done.toFloat() / total).coerceIn(0f, 1f)
        Box(Modifier.weight(1f).height(7.dp).background(ImplementationLine, CircleShape)
            .semantics { progressBarRangeInfo = ProgressBarRangeInfo(fraction, 0f..1f) }) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(fraction).then(shimmer).background(Lagoon, CircleShape))
        }
    }
    val checks = !correcting && validation.flag("started")
    for ((index, definition) in definitions.withIndex()) {
        val part = parts.getOrNull(index) ?: emptyRecord
        val current = working && !validating && state.implementation.int("work_substep") == index
        val skipped = !correcting && part.flag("unnecessary")
        Stage(index + 1, definition.str("title"), current, skipped, index == definitions.lastIndex && !checks) {
            if (!correcting) {
                EvidenceActivity(part, current, state, controller)
                when {
                    skipped -> Muted("Previous changes make this substep unnecessary.")
                    part.str("explanation").isNotBlank() -> Markdown(part.str("explanation"))
                    part.flag("started") -> Markdown(definition.str("intention"))
                }
            }
        }
    }
    if (checks) Stage(null, "Validating the step", validating, skipped = false, last = true) {
        EvidenceActivity(validation, validating, state, controller)
    }
}

@Composable
private fun Stage(number: Int?, title: String, active: Boolean, skipped: Boolean, last: Boolean,
                  content: @Composable ColumnScope.() -> Unit) {
    val rule = if (last) Modifier else Modifier.drawBehind {
        val x = 14.dp.toPx()
        drawLine(ImplementationGutter, Offset(x, 30.dp.toPx()), Offset(x, size.height - 2.dp.toPx()), 1.dp.toPx())
    }
    Row(rule.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(11.dp)) {
        if (number == null) ChatIcon.Checks.Draw(Lagoon, Modifier.padding(5.dp).size(18.dp))
        else Box(Modifier.size(28.dp).border(1.dp, if (active) Lagoon else ImplementationGutter, CircleShape),
            contentAlignment = Alignment.Center) {
            Text(number.toString(), color = if (active) Lagoon else SosColors.onSurface, style = MaterialTheme.typography.titleSmall)
        }
        Column(Modifier.weight(1f).padding(bottom = if (last) 0.dp else 30.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, color = if (number == null) Lagoon else Sand, style = MaterialTheme.typography.titleLarge,
                textDecoration = if (skipped) TextDecoration.LineThrough else null)
            content()
        }
    }
}

@Composable
internal fun HumanValidation(label: String, plan: Record, parts: List<Record>, enabled: Boolean, applying: Boolean,
                             inspect: (Int, String) -> Unit, validate: () -> Unit) {
    ImplementationHeading(label, "Human validation", plan.str("title"))
    for ((index, definition) in plan.items("substeps").withIndex()) {
        val part = parts.getOrNull(index) ?: continue
        ActionDivider()
        Text("${index + 1}.  ${definition.str("title")}", Modifier.padding(bottom = 9.dp), color = Coral,
            style = MaterialTheme.typography.titleLarge, textDecoration = if (part.flag("unnecessary")) TextDecoration.LineThrough else null)
        CompositionLocalProvider(LocalContentColor provides if (part.flag("reviewed")) SaneModeColor else SosColors.onSurface) {
            Markdown(when {
                part.flag("unnecessary") -> "Previous changes make this substep unnecessary."
                else -> part.str("explanation").ifBlank { if (part.skipped()) "No remaining change to validate." else definition.str("intention") }
            })
        }
        if (!part.skipped()) for (file in part.items("diffs")) {
            val path = file.str("path")
            TextButton(onClick = { inspect(index, path) }, contentPadding = PaddingValues(vertical = 5.dp)) {
                ChatIcon.Code.Draw(SosColors.onSurfaceVariant)
                Text(path, Modifier.weight(1f, fill = false).padding(horizontal = 8.dp), color = SosColors.onSurfaceVariant)
                ChatIcon.Right.Draw(SosColors.onSurfaceVariant)
            }
        }
    }
    ActionDivider()
    ActionHint("Imports this step into your workspace.")
    ImplementAction(if (applying) "Applying changes…" else "Validate step", enabled, approval = true, click = validate)
}
