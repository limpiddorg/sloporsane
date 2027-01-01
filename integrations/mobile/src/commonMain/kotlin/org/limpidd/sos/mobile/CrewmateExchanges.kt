package org.limpidd.sos.mobile

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

private data class ExchangeKey(val diveId: String, val peerId: String, val peerDiveId: String)
private data class ShareTarget(val diveId: String, val peerId: String)

@Composable
internal fun CrewmateExchanges(state: MobileState, controller: MobileController, crewmate: Crewmate,
                                dive: CrewmateConversation?, close: () -> Unit = {}, open: (String, String) -> Unit) {
    val owners = state.crewmateCatalog.crewmates.associateBy { it.id }
    val peers = owners.filterKeys { it in crewmate.cocrewmateIds && it != crewmate.id }
    val dives = if (dive == null) crewmate.dives else listOf(dive)
    val exchanges = buildMap {
        for (source in dives) for (exchange in source.exchanges) {
            put(ExchangeKey(source.sessionId, exchange.crewmateId, exchange.sessionId), source to exchange)
        }
    }
    var selected by remember(crewmate.id, dive?.sessionId) { mutableStateOf<ExchangeKey?>(null) }
    var sharing by remember(crewmate.id, dive?.sessionId) { mutableStateOf<ShareTarget?>(null) }
    var managing by remember { mutableStateOf(false) }
    val enabled = state.connected && !state.crewmateBusy
    val single = dive != null && exchanges.size == 1
    val detail = if (single) exchanges.values.single() else selected?.let { exchanges[it] }
    PlatformBack(selected != null && !single) { selected = null }
    ScreenColumn {
        if (detail == null) {
            if (dive == null) {
                CoCrewmateLinks(state, controller, crewmate, close)
                Text("Shared sessions", Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleMedium)
            }
            if (exchanges.isEmpty()) Muted("Share a message from a dive to start an exchange.")
            for ((key, pair) in exchanges) {
                val (source, exchange) = pair
                val peer = owners[exchange.crewmateId]
                val title = peer?.dives?.find { it.sessionId == exchange.sessionId }?.displayTitle
                Participant(exchange.displayName(peer), listOfNotNull(source.displayTitle, title).joinToString(" · "), true) { selected = key }
            }
        } else {
            if (!single) CrewmateLink("Back to Co-Crewmates") { selected = null }
            val (source, exchange) = detail
            ExchangeView(crewmate, source, exchange, owners[exchange.crewmateId], state.connected && !state.historyBusy, open)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            ChatIcon.Lock.Draw(SosColors.onSurfaceVariant)
            Muted("Only shared messages are visible. Each Crewmate keeps its own memory.")
        }
        val peerId = detail?.second?.crewmateId.orEmpty()
        if (dives.isNotEmpty() && peers.isNotEmpty() && (detail == null || peerId in peers)) {
            Button({ sharing = ShareTarget(detail?.first?.sessionId ?: dive?.sessionId.orEmpty(), peerId.takeIf { it in peers }.orEmpty()) },
                enabled = enabled, shape = CompactShape, modifier = Modifier.heightIn(min = 48.dp)) { Text("Share message") }
        }
        if (dive != null) CrewmateLink("Manage Co-Crewmates", enabled) { managing = true }
    }
    if (managing) CrewmatePanel(crewmate.name, "Co-Crewmates", state, controller, { managing = false }) {
        ScreenColumn { CoCrewmateLinks(state, controller, crewmate) { managing = false } }
    }
    sharing?.let { target ->
        fun dismiss() { controller.clearCrewmateError(); sharing = null }
        val title = dives.find { it.sessionId == target.diveId }?.displayTitle ?: crewmate.name
        CrewmatePanel(title, "Share message", state, controller, ::dismiss) {
            ShareMessage(state, controller, crewmate, target, peers, ::dismiss)
        }
    }
}

@Composable
private fun Participant(name: String, dive: String, enabled: Boolean, open: () -> Unit) {
    SettingsRow(name, dive, Modifier.fillMaxWidth().clickable(enabled, role = Role.Button, onClick = open),
        leading = { ChatIcon.Compass.Draw(SosColors.onSurfaceVariant, Modifier.size(20.dp)) })
    HorizontalDivider(color = SosColors.onSurface.copy(alpha = .1f))
}

private fun CrewmateExchange.displayName(peer: Crewmate?) = peer?.name ?: peerName.ifBlank { crewmateId }

@Composable
private fun ExchangeView(crewmate: Crewmate, dive: CrewmateConversation, exchange: CrewmateExchange,
                         peer: Crewmate?, enabled: Boolean, open: (String, String) -> Unit) {
    val linked = peer?.dives?.find { it.sessionId == exchange.sessionId }
    val peerName = exchange.displayName(peer)
    Column {
        Participant(crewmate.name, dive.displayTitle, enabled) { open(crewmate.id, dive.sessionId) }
        if (linked == null) SettingsRow(peerName, "Dive unavailable", Modifier.fillMaxWidth(), trailing = {})
        else Participant(peerName, linked.displayTitle, enabled) {
            open(exchange.crewmateId, exchange.sessionId)
        }
    }
    if (exchange.messages.isEmpty()) Muted("No shared messages yet.")
    for (message in exchange.messages) {
        val fromPeer = message.crewmateId == exchange.crewmateId
        if (!fromPeer && message.crewmateId != crewmate.id) continue
        val color = if (fromPeer) Sky else Lagoon
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            ChatIcon.Compass.Draw(color)
            Text(if (fromPeer) peerName else crewmate.name, color = color, style = MaterialTheme.typography.titleMedium)
        }
        SelectionContainer { Text(message.text, Modifier.padding(start = 28.dp, bottom = 12.dp)) }
    }
    HorizontalDivider()
}

@Composable
private fun ShareMessage(state: MobileState, controller: MobileController, crewmate: Crewmate, target: ShareTarget,
                         peers: Map<String, Crewmate>, close: () -> Unit) {
    var source by rememberSaveable(target) { mutableStateOf(target.diveId) }
    var recipient by rememberSaveable(target) { mutableStateOf(target.peerId) }
    var text by rememberSaveable(target) { mutableStateOf("") }
    val dives = crewmate.dives.associate { it.sessionId to it.displayTitle }
    val peer = peers[recipient]
    ScreenColumn {
        CrewmateSelect("Source dive", source, mapOf("" to "Choose a dive") + dives,
            target.diveId.isEmpty() && !state.crewmateBusy) { source = it }
        CrewmateSelect("Co-Crewmate", recipient, mapOf("" to "Choose a Co-Crewmate") + peers.mapValues { it.value.name },
            !state.crewmateBusy && (peers.size > 1 || target.peerId !in peers)) { recipient = it }
        Field("Message", text, { text = it }, lines = 5, enabled = !state.crewmateBusy)
        Muted("Only this message will be shared with ${peer?.name ?: "the selected Co-Crewmate"}.")
        val valid = text.isNotBlank() && source in dives && peer != null
        CrewmateFormActions(state, "Share", valid, close) {
            controller.crewmateRequest("crewmate.share", "crewmateId" to crewmate.id, "sessionId" to source,
                "peerId" to recipient, "text" to text) { close() }
        }
    }
}
