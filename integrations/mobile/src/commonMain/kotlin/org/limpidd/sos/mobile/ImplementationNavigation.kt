package org.limpidd.sos.mobile

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

internal enum class ImplementPage { Step, Diff, Human, Plan, Conclusion }
internal val ImplementationLine = Color(0xFF31373E)
internal val ImplementationSide = Color(0xFF1D2126)
internal val ImplementationGutter = Color(0xFF3A4655)

internal fun Modifier.leadingRule(color: Color) = drawBehind {
    drawLine(color, Offset.Zero, Offset(0f, size.height), 6.dp.toPx())
}

@Composable
internal fun ImplementIcon(icon: ChatIcon, label: String, enabled: Boolean = true, rotation: Float = 0f,
                            color: Color = SosColors.onSurface, click: () -> Unit) {
    IconButton(onClick = click, enabled = enabled, modifier = Modifier.size(40.dp).semantics { contentDescription = label }) {
        icon.Draw(if (enabled) color else color.copy(alpha = .38f), Modifier.size(19.dp).rotate(rotation))
    }
}

@Composable
internal fun ImplementAction(label: String, enabled: Boolean = true, modifier: Modifier = Modifier.fillMaxWidth(),
                             icon: ChatIcon? = null, approval: Boolean? = null, neutral: Boolean = false, click: () -> Unit) {
    val background = when {
        approval == true -> Color(0xFF113A30)
        approval == false -> SlopModeColor.copy(alpha = .1f)
        neutral -> ButtonSurface
        else -> Color(0xFF193E65)
    }
    val foreground = when {
        approval == false -> Color(0xFFFFABBF)
        neutral || approval == true -> SosColors.onSurface
        else -> Color(0xFFC5E1FF)
    }
    val stroke = when {
        !enabled || neutral -> null
        approval != null -> BorderStroke(1.dp, decisionColor(approval))
        else -> BorderStroke(1.dp, Depth.copy(alpha = .4f))
    }
    Button(onClick = click, enabled = enabled, modifier = modifier.heightIn(min = 44.dp), shape = CompactShape,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 7.dp), border = stroke,
        colors = ButtonDefaults.buttonColors(containerColor = background, contentColor = foreground)) {
        if (icon != null) { icon.Draw(LocalContentColor.current); Spacer(Modifier.width(7.dp)) }
        Text(label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
internal fun ImplementationHeader(title: String, version: Int, busy: Boolean, sessions: () -> Unit, discussion: () -> Unit,
                                  menu: () -> Unit, reviewing: Boolean, proposal: Boolean, review: (() -> Unit)?) {
    Row(Modifier.fillMaxWidth().height(54.dp).padding(end = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        ConversationMenu(sessions)
        Spacer(Modifier.weight(1f))
        TextButton(onClick = discussion, enabled = !busy) { Text("Discussion", color = SosColors.onSurfaceVariant) }
        Box(Modifier.fillMaxHeight().drawBehind {
            drawLine(SaneModeColor, Offset(0f, size.height), Offset(size.width, size.height), 6.dp.toPx())
        }.padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
            Text("Implement", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
        }
        Spacer(Modifier.weight(1f))
        ChatIcon.Flows.Draw(SaneModeColor, Modifier.size(16.dp))
        Text(" Sane", color = SaneModeColor, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
    }
    HorizontalDivider(color = ImplementationLine)
    Row(Modifier.fillMaxWidth().background(ImplementationSide).height(48.dp).padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.fillMaxHeight().clickable(role = Role.Button, onClick = menu).padding(horizontal = 7.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ChatIcon.Steps.Draw(SosColors.onSurfaceVariant)
            Text("Steps", style = MaterialTheme.typography.labelMedium, color = SosColors.onSurfaceVariant)
        }
        Text(title, Modifier.weight(1f).padding(horizontal = 4.dp), maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.titleSmall, color = SosColors.onSurfaceVariant, textAlign = TextAlign.Center)
        Row(Modifier.fillMaxHeight().clickable(role = Role.Button, onClick = menu).padding(horizontal = 7.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Text("Version $version", style = MaterialTheme.typography.labelMedium, color = Lagoon)
            Chevron(Lagoon)
        }
        if (review != null) Box(Modifier.background(if (reviewing) Control else Color.Transparent, CompactShape)) {
            ImplementIcon(ChatIcon.Review, if (reviewing) "Hide review" else "Open review", color = if (proposal) Sand else Lagoon, click = review)
        }
    }
    HorizontalDivider(color = ImplementationLine)
}

private fun performance(item: Record) = listOf(duration(item.long("duration_ms")), throughput(item.obj("model_statistics")))
    .filter(String::isNotBlank).joinToString("   |   ")

@Composable
private fun MenuItem(label: String, selected: Boolean, enabled: Boolean, color: Color = SosColors.onSurface,
                     caption: String = "", active: Boolean = false, skipped: Boolean = false,
                     leading: (@Composable () -> Unit)? = null, click: () -> Unit) {
    val selection = if (selected) Modifier.background(Color(0xFF1D3B59)).leadingRule(Sky) else Modifier
    Row(Modifier.fillMaxWidth().clip(CompactShape).then(selection).clickable(enabled, role = Role.Button, onClick = click)
        .heightIn(min = 44.dp).padding(vertical = 5.dp, horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        leading?.invoke()
        Column(Modifier.weight(1f).padding(horizontal = 5.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(label, color = color, style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (leading != null) FontWeight.SemiBold else FontWeight.Medium,
                textDecoration = if (skipped) TextDecoration.LineThrough else null)
            if (caption.isNotBlank()) Row(verticalAlignment = Alignment.CenterVertically) {
                Text(caption, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodySmall,
                    color = when { active -> Lagoon; selected -> Color(0xFFB1CCDF); else -> SosColors.onSurfaceVariant })
                if (active) LoadingBuoy(Lagoon)
            }
        }
    }
}

@Composable
internal fun ImplementationDrawer(state: MobileState, shown: Record, version: Int, total: Int, archived: Boolean,
                                  page: ImplementPage, step: Int, item: Int, eligible: Int?, conclusion: Boolean,
                                  enabled: Boolean, close: () -> Unit, changeVersion: (Int) -> Unit,
                                  select: (ImplementPage, Int, Int) -> Unit, changes: @Composable () -> Unit) {
    val steps = shown.items("steps")
    val definitions = shown.obj("plan").items("steps")
    val expanded = remember(version, step) { mutableStateMapOf<Int, Boolean>() }
    val inspecting = page != ImplementPage.Plan && page != ImplementPage.Conclusion
    val muted = SosColors.onSurfaceVariant
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val changesHeight = maxHeight * .35f
        Column(Modifier.fillMaxSize()) {
            Column(Modifier.weight(1f).fillMaxWidth().verticalScrollCompat().padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Steps & changes", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    ImplementIcon(ChatIcon.Close, "Close menu", click = close)
                }
                Row(Modifier.fillMaxWidth().background(ButtonSurface, CompactShape), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween) {
                    Box(Modifier.background(ImplementationGutter, CompactShape)) {
                        ImplementIcon(ChatIcon.Right, "Previous version", enabled && version > 1, 180f) { changeVersion(version - 1) }
                    }
                    Text("Version $version", color = Lagoon, style = MaterialTheme.typography.titleMedium)
                    Box(Modifier.background(ImplementationGutter, CompactShape)) {
                        ImplementIcon(ChatIcon.Right, "Next version", enabled && version < total) { changeVersion(version + 1) }
                    }
                }
                Spacer(Modifier.height(8.dp))
                MenuItem("Implementation plan", page == ImplementPage.Plan, enabled, leading = { ChatIcon.File.Draw(muted, Modifier.padding(7.dp).size(18.dp)) }) {
                    select(ImplementPage.Plan, step, -1)
                }
                HorizontalDivider(Modifier.padding(8.dp), color = ImplementationLine)
                for ((index, plan) in definitions.withIndex()) {
                    val built = steps.getOrNull(index) ?: continue
                    val whole = built.obj("whole")
                    val complete = whole.flag("complete")
                    val selected = inspecting && step == index
                    val active = !archived && shown.int("work_step") == index && shown.str("status") == "running"
                    val open = complete && (expanded[index] ?: selected)
                    val color = when { whole.flag("reviewed") -> SaneModeColor; active -> Lagoon; complete -> SosColors.onSurface; else -> muted }
                    val caption = if (active) {
                        val parts = plan.items("substeps")
                        val title = when {
                            shown.flag("preparing_workspace") -> "Preparing workspace"
                            built.flag("preparing") -> "Preparing implementation"
                            else -> parts.getOrNull(shown.int("work_substep") ?: 0)?.str("title") ?: "Validating step"
                        }
                        "[${built.finalizedParts()}/${parts.size}] ${title.split(' ').take(2).joinToString(" ")}…"
                    } else performance(whole)
                    MenuItem("${index + 1}. ${plan.str("title")}", selected && page == ImplementPage.Step, enabled, color, caption, active,
                        leading = {
                            if (complete) ImplementIcon(ChatIcon.Right, if (open) "Collapse step ${index + 1}" else "Expand step ${index + 1}",
                                enabled, if (open) 90f else 0f, color) { expanded[index] = !open }
                            else Spacer(Modifier.width(40.dp))
                        }) { expanded[index] = true; select(ImplementPage.Step, index, -1) }
                    if (open) Column(Modifier.padding(start = 23.dp).leadingRule(ImplementationLine).padding(start = 8.dp)) {
                        val parts = built.items("substeps")
                        for ((sub, def) in plan.items("substeps").withIndex()) {
                            val part = parts.getOrNull(sub) ?: continue
                            if (part.skipped() && !part.flag("unnecessary")) continue
                            MenuItem(def.str("title"), selected && page == ImplementPage.Diff && item == sub,
                                enabled && part.flag("complete") && !part.skipped(),
                                when { part.skipped() -> muted; part.flag("reviewed") -> SaneModeColor; else -> SosColors.onSurface },
                                performance(part), skipped = part.skipped()) { select(ImplementPage.Diff, index, sub) }
                        }
                        if (eligible == index) MenuItem("Human validation", selected && page == ImplementPage.Human, enabled, Lagoon) {
                            select(ImplementPage.Human, index, -1)
                        }
                    }
                }
                HorizontalDivider(Modifier.padding(8.dp), color = ImplementationLine)
                MenuItem("Conclusion", page == ImplementPage.Conclusion, enabled && conclusion, if (conclusion) SosColors.onSurface else muted,
                    leading = { ChatIcon.Flag.Draw(muted, Modifier.padding(7.dp).size(18.dp)) }) { select(ImplementPage.Conclusion, step, -1) }
                if (!archived) Box(Modifier.padding(12.dp)) { AgentContext(state.info) }
            }
            if (inspecting) Column(Modifier.fillMaxWidth().heightIn(max = changesHeight).verticalScrollCompat()) {
                HorizontalDivider(color = ImplementationLine)
                changes()
            }
        }
    }
}
