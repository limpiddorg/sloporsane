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

private data class ExchangeKey(val voyageId: String, val peerId: String, val peerVoyageId: String)
private data class ShareTarget(val voyageId: String, val peerId: String)

@Composable
internal fun NavigatorExchanges(state: MobileState, controller: MobileController, navigator: Navigator,
                                voyage: NavigatorConversation?, close: () -> Unit = {}, open: (String, String) -> Unit) {
    val owners = state.navigatorCatalog.navigators.associateBy { it.id }
    val peers = owners.filter { (id, peer) -> !peer.deleted && id in navigator.conavigatorIds && id != navigator.id }
    val voyages = if (voyage == null) navigator.voyages else listOf(voyage)
    val exchanges = buildMap {
        for (source in voyages) for (exchange in source.exchanges) {
            put(ExchangeKey(source.sessionId, exchange.navigatorId, exchange.sessionId), source to exchange)
        }
    }
    var selected by remember(navigator.id, voyage?.sessionId) { mutableStateOf<ExchangeKey?>(null) }
    var sharing by remember(navigator.id, voyage?.sessionId) { mutableStateOf<ShareTarget?>(null) }
    var managing by remember { mutableStateOf(false) }
    val enabled = state.connected && !state.navigatorBusy
    val single = voyage != null && exchanges.size == 1
    val detail = if (single) exchanges.values.single() else selected?.let { exchanges[it] }
    PlatformBack(selected != null && !single) { selected = null }
    ScreenColumn {
        if (detail == null) {
            if (voyage == null) {
                CoNavigatorLinks(state, controller, navigator, close)
                Text("Shared sessions", Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleMedium)
            }
            if (exchanges.isEmpty()) Muted(if (navigator.deleted) "No shared messages." else "Share a message from a voyage to start an exchange.")
            for ((key, pair) in exchanges) {
                val (source, exchange) = pair
                val peer = owners[exchange.navigatorId]
                val title = peer?.voyages?.find { it.sessionId == exchange.sessionId }?.displayTitle ?: exchange.sessionId
                Participant(peer?.name ?: exchange.navigatorId, "${source.displayTitle} · $title", true) { selected = key }
            }
        } else {
            if (!single) NavigatorLink("Back to Co-Navigators") { selected = null }
            val (source, exchange) = detail
            ExchangeView(navigator, source, exchange, owners[exchange.navigatorId], state.connected && !state.historyBusy, open)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            ChatIcon.Lock.Draw(SosColors.onSurfaceVariant)
            Muted("Only shared messages are visible. Each Navigator keeps its own memory.")
        }
        if (navigator.deleted) return@ScreenColumn
        val peerId = detail?.second?.navigatorId.orEmpty()
        if (voyages.isNotEmpty() && peers.isNotEmpty() && (detail == null || peerId in peers)) {
            Button({ sharing = ShareTarget(detail?.first?.sessionId ?: voyage?.sessionId.orEmpty(), peerId.takeIf { it in peers }.orEmpty()) },
                enabled = enabled, shape = CompactShape, modifier = Modifier.heightIn(min = 48.dp)) { Text("Share message") }
        }
        if (voyage != null) NavigatorLink("Manage Co-Navigators", enabled) { managing = true }
    }
    if (navigator.deleted) return
    if (managing) NavigatorPanel(navigator.name, "Co-Navigators", state, controller, { managing = false }) {
        ScreenColumn { CoNavigatorLinks(state, controller, navigator) { managing = false } }
    }
    sharing?.let { target ->
        fun dismiss() { controller.clearNavigatorError(); sharing = null }
        val title = voyages.find { it.sessionId == target.voyageId }?.displayTitle ?: navigator.name
        NavigatorPanel(title, "Share message", state, controller, ::dismiss) {
            ShareMessage(state, controller, navigator, target, peers, ::dismiss)
        }
    }
}

@Composable
private fun Participant(name: String, voyage: String, enabled: Boolean, open: () -> Unit) {
    SettingsRow(name, voyage, Modifier.fillMaxWidth().clickable(enabled, role = Role.Button, onClick = open),
        leading = { ChatIcon.Compass.Draw(SosColors.onSurfaceVariant, Modifier.size(20.dp)) })
    HorizontalDivider(color = SosColors.onSurface.copy(alpha = .1f))
}

@Composable
private fun ExchangeView(navigator: Navigator, voyage: NavigatorConversation, exchange: NavigatorExchange,
                         peer: Navigator?, enabled: Boolean, open: (String, String) -> Unit) {
    val linked = peer?.voyages?.find { it.sessionId == exchange.sessionId }
    val peerName = peer?.name ?: exchange.navigatorId
    Column {
        Participant(navigator.name, voyage.displayTitle, enabled) { open(navigator.id, voyage.sessionId) }
        Participant(peerName, linked?.displayTitle ?: exchange.sessionId, enabled && linked != null) {
            open(exchange.navigatorId, exchange.sessionId)
        }
    }
    if (exchange.messages.isEmpty()) Muted("No shared messages yet.")
    for (message in exchange.messages) {
        val fromPeer = message.navigatorId == exchange.navigatorId
        if (!fromPeer && message.navigatorId != navigator.id) continue
        val color = if (fromPeer) Sky else Lagoon
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            ChatIcon.Compass.Draw(color)
            Text(if (fromPeer) peerName else navigator.name, color = color, style = MaterialTheme.typography.titleMedium)
        }
        SelectionContainer { Text(message.text, Modifier.padding(start = 28.dp, bottom = 12.dp)) }
    }
    HorizontalDivider()
}

@Composable
private fun ShareMessage(state: MobileState, controller: MobileController, navigator: Navigator, target: ShareTarget,
                         peers: Map<String, Navigator>, close: () -> Unit) {
    var source by rememberSaveable(target) { mutableStateOf(target.voyageId) }
    var recipient by rememberSaveable(target) { mutableStateOf(target.peerId) }
    var text by rememberSaveable(target) { mutableStateOf("") }
    val voyages = navigator.voyages.associate { it.sessionId to it.displayTitle }
    val peer = peers[recipient]
    ScreenColumn {
        NavigatorSelect("Source voyage", source, mapOf("" to "Choose a voyage") + voyages,
            target.voyageId.isEmpty() && !state.navigatorBusy) { source = it }
        NavigatorSelect("Co-Navigator", recipient, mapOf("" to "Choose a Co-Navigator") + peers.mapValues { it.value.name },
            !state.navigatorBusy && (peers.size > 1 || target.peerId !in peers)) { recipient = it }
        Field("Message", text, { text = it }, lines = 5, enabled = !state.navigatorBusy)
        Muted("Only this message will be shared with ${peer?.name ?: "the selected Co-Navigator"}.")
        val valid = text.isNotBlank() && source in voyages && peer != null
        NavigatorFormActions(state, "Share", valid, close) {
            controller.navigatorRequest("navigator.share", "navigatorId" to navigator.id, "sessionId" to source,
                "peerId" to recipient, "text" to text) { close() }
        }
    }
}
