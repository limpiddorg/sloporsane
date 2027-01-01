package org.limpidd.sos.mobile

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

internal data class CrewmateDate(val day: String, val time: String)
internal expect fun crewmateDate(at: Long): CrewmateDate

internal fun Crewmate.filteredLogbook(source: String, context: String) = logbook.filter { event ->
    (source.isEmpty() || source == event.source) &&
        (context.isEmpty() || context == event.sessionId || context == event.diveId)
}

@Composable
internal fun CrewmateLogbook(state: MobileState, controller: MobileController, crewmate: Crewmate,
                               open: (Boolean, String) -> Unit, context: String, triggers: () -> Unit) {
    var source by rememberSaveable(crewmate.id) { mutableStateOf("") }
    var conversation by rememberSaveable(crewmate.id, context) { mutableStateOf(context) }
    var selected by remember(crewmate.id) { mutableStateOf("") }
    val links = LogbookLinks(crewmate, state.connected && !state.historyBusy, open, triggers)
    val entries = remember(crewmate.logbook, source, conversation) { crewmate.filteredLogbook(source, conversation) }
    val sources = mapOf("" to "All sources") + crewmate.logbook.associate { it.source to it.source }
    val conversations = mapOf("" to "All dives") + links.dives + links.sessions
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp)) {
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.weight(.85f)) { CrewmateSelect("Source", source, sources) { source = it } }
                Box(Modifier.weight(1.15f)) { CrewmateSelect("Dive or session", conversation, conversations) { conversation = it } }
            }
            if (entries.isEmpty()) Muted(if (crewmate.logbook.isEmpty()) "No events yet." else "No matching events.", Modifier.padding(top = 16.dp))
        }
        itemsIndexed(entries, key = { _, entry -> entry.id }) { index, event ->
            val date = remember(event.at) { crewmateDate(event.at) }
            if (index == 0 || crewmateDate(entries[index - 1].at).day != date.day) {
                Row(Modifier.fillMaxWidth().padding(vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(date.day, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    if (index == 0) Muted("Local time")
                }
                CrewmateDivider()
            }
            LogbookRow(event, date, links) { selected = event.id }
        }
        val oldest = crewmate.logbook.lastOrNull()
        if (oldest != null && crewmate.hasOlder) item {
            if (state.crewmateBusy) Progress("Loading older entries…")
            else CrewmateLink(if (state.crewmateError == null) "Older entries" else "Retry", state.connected) {
                controller.crewmateRequest("crewmate.list", "crewmateId" to crewmate.id, "before" to oldest.id)
            }
        }
    }
    crewmate.logbook.find { it.id == selected }?.let { detail ->
        key(detail.id) { DecisionDetails(crewmate, detail, links, { selected = it }, { selected = "" }) }
    }
}

private class LogbookLinks(crewmate: Crewmate, val enabled: Boolean, val open: (Boolean, String) -> Unit, val triggers: () -> Unit) {
    val sessions = crewmate.sessions.associate { it.sessionId to "Session: ${it.displayTitle}" }
    val dives = crewmate.dives.associate { it.sessionId to "Dive: ${it.displayTitle}" }

    @Composable
    fun Origin(event: CrewmateLogEntry) {
        when {
            event.triggerId.isNotBlank() -> CrewmateLink("Trigger: ${event.source}", open = triggers)
            event.routingId.isNotBlank() -> Text(event.source)
            event.sessionId.isNotBlank() -> Conversation(event.sessionId, direct = true)
            event.diveId.isNotBlank() -> Conversation(event.diveId, direct = false)
            else -> Text(event.source)
        }
    }

    @Composable
    fun Outcome(event: CrewmateLogEntry) {
        Muted(event.displayAction)
        Destination(event)
    }

    @Composable
    fun Destination(event: CrewmateLogEntry) {
        if (event.diveId.isNotBlank() && (event.sessionId.isNotBlank() || event.routingId.isNotBlank()))
            Conversation(event.diveId, direct = false)
        if (event.sessionId.isNotBlank() && event.routingId.isNotBlank()) Conversation(event.sessionId, direct = true)
    }

    @Composable
    private fun Conversation(id: String, direct: Boolean) {
        val titles = if (direct) sessions else dives
        CrewmateLink(titles[id] ?: "Unavailable · $id", enabled && id in titles) { open(direct, id) }
    }
}

@Composable
private fun LogbookRow(event: CrewmateLogEntry, date: CrewmateDate, links: LogbookLinks, details: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val icon = when {
            event.routingId.isNotBlank() -> ChatIcon.Compass
            event.sessionId.isNotBlank() -> ChatIcon.Chat
            event.diveId.isNotBlank() -> ChatIcon.Sailboat
            else -> ChatIcon.Compass
        }
        icon.Draw(SosColors.onSurfaceVariant, Modifier.padding(top = 2.dp).size(18.dp))
        Column(Modifier.weight(1f)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(event.displayAction, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Muted(date.time)
            }
            if (event.text.isNotBlank()) Text(event.text, Modifier.padding(top = 2.dp), style = MaterialTheme.typography.bodySmall,
                color = SosColors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            links.Destination(event)
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                itemVerticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.padding(end = 10.dp)) { links.Origin(event) }
                CrewmateLink(if (event.routingId.isBlank()) "Decision details" else "Routing session", open = details)
            }
        }
    }
    CrewmateDivider()
}

@Composable
private fun DecisionDetails(crewmate: Crewmate, event: CrewmateLogEntry, links: LogbookLinks,
                            parent: (String) -> Unit, close: () -> Unit) {
    // Routing IDs group public events only. They are never chat destinations.
    val routing = event.routingId.isNotBlank()
    val related = crewmate.logbook.asReversed().filter {
        if (routing) it.routingId == event.routingId else it.parentId == event.id
    }
    val origin = if (routing) related.first() else event
    val title = if (routing) "Routing session" else "Decision details"
    SettingsDialog("$title / ${crewmateDate(origin.at).time}", close, text = {
        Muted("Source")
        links.Origin(origin)
        Muted("Event")
        SelectionContainer { Text(origin.text) }
        Muted("Crewmate")
        Text(crewmate.name)
        if (!routing && event.parentId.isNotBlank()) {
            Muted("In response to")
            val cause = crewmate.logbook.find { it.id == event.parentId }
            if (cause == null) Muted("Earlier event not loaded.") else {
                val date = crewmateDate(cause.at)
                CrewmateLink("${cause.displayAction} · ${date.day} ${date.time}") { parent(cause.id) }
                Text(cause.text)
            }
        }
        val decisions = if (routing && related.size > 1) related.drop(1) else listOf(event)
        for (decision in decisions) {
            Muted("Decision")
            links.Outcome(decision)
            if (decision.id != origin.id) Text(decision.text)
        }
        if (!routing) for (effect in related) {
            Muted("Outcome")
            links.Outcome(effect)
            Text(effect.text)
        }
        Muted("Read-only")
    }, confirmButton = { SecondaryButton("Back to Logbook", true, ChatIcon.Back, close) })
}
