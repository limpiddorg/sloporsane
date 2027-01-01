@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package org.limpidd.sos.mobile

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.onFocusedBoundsChanged
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal enum class Screen(val title: String) {
    HOME("Discussion"), INBOX("Flow Inbox"), FLOWS("Flows"), CREWMATE("Crewmates"),
    PROVIDERS("Providers"), MODELS("Model & reasoning"), PERMISSIONS("Permissions"), MCPS("MCP servers"),
    WORKTREES("Worktrees"), FOLDERS("Choose workspace"), WALKTHROUGH("Walkthrough"),
    BTW("Side conversations"), PARENT("Discussion preview"), ABOUT("About SOS"),
}

private data class InboxVisit(
    val parent: Screen, val sessionId: String, val temporary: Boolean, val crewmateChat: CrewmateChat?,
    val jobSessionId: String? = null, val returning: Boolean = false,
) {
    constructor(parent: Screen, state: MobileState) : this(parent, state.sessionId, state.info.flag("ephemeral"), state.crewmateChat)

    fun matches(state: MobileState) = sessionId == state.sessionId && crewmateChat == state.crewmateChat
}

@Composable
internal fun MobileApp(controller: MobileController) {
    // Settings, discussion and review must see the same local model selection.
    CompositionLocalProvider(LocalMicrophone provides rememberMicrophone()) { MobileContent(controller) }
}

@Composable
private fun MobileContent(controller: MobileController) {
    val live = controller.state.collectAsState()
    // Only the composer reads the draft, and only the discussion reads incoming records.
    val draft by remember(live) { derivedStateOf(structuralEqualityPolicy()) { live.value.draft } }
    val records by remember(live) { derivedStateOf(structuralEqualityPolicy()) { live.value.records } }
    val state by remember(live) {
        derivedStateOf(structuralEqualityPolicy()) {
            live.value.copy(draft = Draft(), records = emptyList(), sessionActivity = emptyRecord, sessionExpiries = emptyMap(),
                catalogRevision = 0, catalogUpdate = null)
        }
    }
    val drawerState by remember(live) {
        derivedStateOf(structuralEqualityPolicy()) {
            live.value.copy(draft = Draft(), records = emptyList(), page = emptyRecord, groupDetails = emptyMap(), itemDetails = emptyMap())
        }
    }
    var screen by remember { mutableStateOf(Screen.HOME) }
    var inbox by remember(state.endpoint, state.connected) {
        mutableStateOf(if (screen == Screen.INBOX) InboxVisit(Screen.HOME, state) else null)
    }
    val visit = inbox
    if (visit?.jobSessionId != null && visit.jobSessionId != state.sessionId) SideEffect { inbox = null }
    var initialFlow by remember(state.endpoint) { mutableStateOf("") }
    var crewmate by remember(state.endpoint, state.crewmateWorkspace) { mutableStateOf<CrewmateRoute?>(null) }
    var chatOrigin by remember(state.endpoint, state.crewmateWorkspace) { mutableStateOf<CrewmateRoute?>(null) }
    val crewmateChat = state.crewmateId.isNotBlank() && !state.implementationView
    val journalDive = if (crewmateChat && state.sessionId.isNotBlank()) state.crewmateCatalog.crewmates
        .find { it.id == state.crewmateId }?.dives?.find { it.navigationSessionId == state.sessionId } else null
    val reading = remember(screen, state.endpoint, state.sessionId) { SubsessionNavigation() }
    var confirm by remember { mutableStateOf<ActionConfirmation?>(null) }
    var sideText by remember { mutableStateOf("") }
    var sideId by remember { mutableStateOf("") }
    var locate by remember { mutableStateOf<Pair<String, String>?>(null) }
    val saveableScreenState = rememberSaveableStateHolder()
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val drawerVisible by remember(drawer) {
        derivedStateOf { drawer.currentValue != DrawerValue.Closed || drawer.targetValue != DrawerValue.Closed }
    }
    var showDaemons by remember { mutableStateOf(false) }
    fun closeDrawer() { showDaemons = false; scope.launch { drawer.close() } }
    fun openDrawer() { focus.clearFocus(); scope.launch { drawer.open() } }
    fun go(page: Screen) {
        controller.clearError()
        inbox = if (page == Screen.INBOX) {
            inbox?.copy(jobSessionId = null) ?: InboxVisit(screen, controller.state.value)
        } else null
        initialFlow = ""
        if (page != Screen.CREWMATE && !(screen == Screen.CREWMATE && page == Screen.FLOWS)) crewmate = null
        screen = page
    }
    fun home() { go(Screen.HOME) }
    fun openDaemon() { openDrawer(); showDaemons = true }
    fun switchConversation(action: () -> Unit) {
        if (controller.state.value.needsSwitchConfirmation) {
            confirm = ActionConfirmation("Switch conversations?",
                "Unsent messages stay with this conversation as a draft. Switching does not cancel the current turn.", "Switch", run = action)
        } else action()
    }
    fun showCrewmate(route: CrewmateRoute) {
        focus.clearFocus()
        closeDrawer()
        controller.clearCrewmateError()
        crewmate = route
        go(Screen.CREWMATE)
    }
    fun leaveChat(route: CrewmateRoute) {
        val current = controller.state.value
        if (!crewmateChat) showCrewmate(route)
        else switchConversation {
            controller.task {
                val latest = controller.state.value
                if (latest.endpoint != current.endpoint || latest.crewmateWorkspace != current.crewmateWorkspace ||
                    latest.sessionId != current.sessionId || latest.crewmateId != current.crewmateId) return@task
                controller.leaveCrewmate()
                if (controller.state.value.endpoint == current.endpoint) showCrewmate(route)
            }
        }
    }
    fun openCrewmate(owner: String, direct: Boolean, id: String) {
        val source = screen
        val route = crewmate
        val current = controller.state.value
        if (id.isNotBlank() && current.sessionId == id) { home(); return }
        switchConversation {
            controller.task {
                val liveState = controller.state.value
                if (liveState.endpoint != current.endpoint || liveState.crewmateWorkspace != current.crewmateWorkspace ||
                    !liveState.crewmates || screen != source || crewmate !== route) return@task
                controller.openCrewmate(owner, direct, id)
                if (screen != source || crewmate !== route) return@task
                chatOrigin = route?.takeIf { source == Screen.CREWMATE && it.owner == owner && !it.fromChat }
                home()
            }
        }
    }
    val onInboxBack: (() -> Unit)? = visit?.takeIf { it.jobSessionId == state.sessionId }?.let { job ->
        // A decision response belongs to this visit, not a later opening of the same job.
        { if (inbox === job && !drawerVisible && reading.active == null) go(Screen.INBOX) }
    }
    fun back() {
        if ((screen == Screen.CREWMATE || crewmateChat) && state.historyBusy) return
        if (screen == Screen.CREWMATE) {
            val route = crewmate
            when {
                route == null || route.fromChat -> home()
                route.page == CrewmatePage.OVERVIEW || route.page == CrewmatePage.CREATE -> { home(); openDrawer() }
                else -> showCrewmate(CrewmateRoute(route.owner))
            }
            return
        }
        if (screen == Screen.HOME && crewmateChat) {
            if (journalDive != null) {
                openCrewmate(state.crewmateId, false, journalDive.sessionId)
                return
            }
            val section = if (state.crewmateSession) CrewmatePage.SESSIONS else CrewmatePage.DIVES
            leaveChat(chatOrigin?.takeIf { it.owner == state.crewmateId } ?: CrewmateRoute(state.crewmateId, section))
            return
        }
        val origin = inbox
        if (screen != Screen.INBOX || origin == null) {
            if (onInboxBack != null) onInboxBack() else home()
            return
        }
        if (origin.returning) return
        val current = controller.state.value
        if (origin.parent != Screen.HOME || (!current.historyBusy && origin.matches(current))) {
            go(origin.parent)
            return
        }
        switchConversation {
            // HOME shares the daemon attachment with the job. Restore it only on leaving Inbox.
            val leaving = origin.copy(returning = true)
            inbox = leaving
            controller.task {
                try {
                    val attached = controller.state.first { !it.historyBusy }
                    if (inbox !== leaving || !attached.connected || attached.endpoint != current.endpoint) return@task
                    if (!origin.matches(attached)) {
                        controller.restoreInboxOrigin(origin.sessionId, origin.crewmateChat, origin.temporary)
                    }
                    if (inbox === leaving) home()
                } finally {
                    if (inbox === leaving) inbox = origin
                }
            }
        }
    }
    fun showChat() {
        closeDrawer()
        if (screen == Screen.FLOWS || screen == Screen.INBOX || screen == Screen.CREWMATE || inbox != null) home()
    }
    fun openNew(temporary: Boolean = false) {
        if (!state.connected && state.sessionId.isEmpty() && state.unavailableSession.isEmpty()) showChat()
        else switchConversation { controller.task { controller.freshSession(temporary); showChat() } }
    }
    fun openSession(id: String, fromInbox: InboxVisit? = null, fromDrawer: Boolean = false) {
        val current = controller.state.value
        val source = screen
        if (fromInbox?.returning == true) return
        fun opened() {
            if (screen != source || (fromInbox != null && inbox !== fromInbox)) return
            showChat()
            if (fromInbox != null) inbox = fromInbox.copy(jobSessionId = id)
        }
        if (id == current.discussionId || id == current.sessionId) {
            opened()
            return
        }
        val endpoint = current.endpoint
        switchConversation {
            controller.task {
                require(controller.state.value.endpoint == endpoint) { "The daemon connection changed. Choose a session again." }
                closeDrawer()
                if (fromDrawer) home()
                controller.attach(id)
                // A drawer reopened during the transfer belongs to the next interaction.
                if (!fromDrawer) opened()
            }
        }
    }
    fun turnNavigation(redo: Boolean) {
        val name = if (redo) "Redo" else "Undo"
        confirm = ActionConfirmation("$name last turn?", "This also restores the recorded file changes on the daemon host, without rerunning tools.", name) {
            controller.task { controller.navigateTurn(redo); home() }
        }
    }
    fun invoke(text: String): Boolean {
        val trimmed = text.trim()
        val first = trimmed.takeWhile { !it.isWhitespace() }
        if (first !in nativeCommands) return false
        if (first !in live.value.discussionCommands) { controller.error("This action is unavailable on a completed dive."); return true }
        if (first != "/btw" && first != trimmed) { controller.error("This action does not accept arguments."); return true }
        if (live.value.draft.attachments.isNotEmpty()) { controller.error("Remove the attachments before running a command, or use Actions to keep the draft."); return true }
        controller.editDraft("")
        when (first) {
            "/daemon" -> openDaemon()
            "/new" -> openNew()
            "/resume" -> openDrawer()
            "/connect" -> go(Screen.PROVIDERS)
            "/model" -> go(Screen.MODELS)
            "/permissions" -> go(Screen.PERMISSIONS)
            "/mcps" -> go(Screen.MCPS)
            "/worktree" -> go(Screen.WORKTREES)
            "/walkthrough" -> go(Screen.WALKTHROUGH)
            "/about" -> go(Screen.ABOUT)
            "/btw" -> {
                val input = trimmed.removePrefix(first).trimStart()
                sideId = input.substringBefore(' ').takeIf { id -> state.threads[id]?.branch?.flag("review") == false }.orEmpty()
                sideText = input.removePrefix(sideId).trimStart()
                go(Screen.BTW)
            }
            "/recap", "/compact" -> controller.summarize(first == "/recap")
            "/undo", "/redo" -> turnNavigation(first == "/redo")
        }
        return true
    }

    val crewmateActions = CrewmateActions(::back, { page ->
        if (screen == Screen.HOME) showCrewmate(CrewmateRoute(state.crewmateId, page, state.sessionId, fromChat = true))
        else crewmate?.let { showCrewmate(CrewmateRoute(it.owner, page)) }
    }, ::openCrewmate)
    val panel = crewmate
    val panelKey = "crewmate:${state.endpoint}:${state.crewmateWorkspace}:$panel"
    if (panel != null && panel.owner.isNotBlank() && state.crewmates && !state.crewmateBusy &&
        state.crewmateCatalog.crewmates.none { it.id == panel.owner }) SideEffect {
        saveableScreenState.removeState(panelKey)
        crewmate = null
        if (screen == Screen.CREWMATE) home()
    }
    if (screen == Screen.CREWMATE && (panel == null || !state.crewmates && !state.connecting)) SideEffect { home() }
    SosTheme {
        LaunchedEffect(controller, state.endpoint, state.connected) {
            controller.notificationTap.collect { target ->
                if (target != null) {
                    controller.notificationTap.value = null
                    switchConversation {
                        closeDrawer()
                        controller.openReply(target, openDiscussion = ::home, openInbox = { go(Screen.INBOX) })
                    }
                }
            }
        }
        LaunchedEffect(screen) { if (screen != Screen.BTW) { sideId = ""; sideText = "" } }
        PlatformBack(screen != Screen.HOME || crewmateChat || drawerVisible || reading.active != null || onInboxBack != null) {
            if (drawerVisible) closeDrawer() else if (reading.active != null) reading.back() else back()
        }
        LaunchedEffect(screen, drawerVisible) {
            if (!drawerVisible) showDaemons = false
            controller.discussionVisible(screen == Screen.HOME && !drawerVisible)
        }
        var root by remember { mutableStateOf<LayoutCoordinates?>(null) }
        var focused by remember { mutableStateOf<LayoutCoordinates?>(null) }
        var modeButton by remember { mutableStateOf<LayoutCoordinates?>(null) }
        var desktopButton by remember { mutableStateOf<LayoutCoordinates?>(null) }
        ModalNavigationDrawer(
            modifier = Modifier.onGloballyPositioned { root = it }.onFocusedBoundsChanged { focused = it }
                .pointerInput(focus) {
                    // Observe taps before children handle them, without consuming clicks or drags.
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        val field = focused?.takeIf { it.isAttached } ?: return@awaitEachGesture
                        val point = root?.localToRoot(down.position) ?: return@awaitEachGesture
                        if (point in field.boundsInRoot()) return@awaitEachGesture
                        if (drawer.isClosed && modeButton?.let { it.isAttached && point in it.boundsInRoot() } == true) return@awaitEachGesture
                        if (drawer.isClosed && desktopButton?.let { it.isAttached && point in it.boundsInRoot() } == true) return@awaitEachGesture
                        while (true) {
                            val change = awaitPointerEvent(PointerEventPass.Initial).changes.singleOrNull() ?: break
                            if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop) break
                            if (!change.pressed) {
                                if (focused === field) focus.clearFocus()
                                break
                            }
                        }
                    }
                },
            drawerState = drawer,
            gesturesEnabled = (screen == Screen.HOME || screen == Screen.FLOWS) && drawerVisible,
            drawerContent = {
                ModalDrawerSheet(modifier = Modifier.graphicsLayer(), drawerContainerColor = MaterialTheme.colorScheme.background, drawerShape = SosShapes.extraSmall) {
                    ConversationsDrawer(drawerVisible, drawer.isOpen, drawerState, controller,
                        showDaemons, { showDaemons = it }, ::showChat, ::openNew, { openSession(it.str("id"), fromDrawer = true) },
                        crewmate = { id -> leaveChat(if (id.isBlank()) CrewmateRoute("", CrewmatePage.CREATE) else CrewmateRoute(id)) }) {
                        page -> closeDrawer(); go(page)
                    }
                }
            },
            scrimColor = Color.Black.copy(alpha = 0.55f),
        ) {
            val background = MaterialTheme.colorScheme.background
            val switching = screen == Screen.HOME && state.pendingSessionId != null
            val discussion = screen == Screen.HOME && (switching || !(state.implementationView && state.constructing)) ||
                screen == Screen.PARENT && reading.active != null
            val implementationWorkspace = screen == Screen.HOME && state.implementationView && state.constructing &&
                !state.info.flag("auto_plan_pending") && state.implementation.isNotEmpty()
            val settingsPage = screen == Screen.MCPS || screen == Screen.PERMISSIONS || screen == Screen.PROVIDERS
            Scaffold(
                // Material's closed drawer can snap back on a slow rightward drag. Handle opening
                // on the content, after horizontal code scrollers, and leave dismissal to the sheet.
                modifier = if (screen != Screen.HOME || drawerVisible) Modifier else Modifier.pointerInput(focus) {
                    val threshold = 64.dp.toPx()
                    var distance = 0f
                    detectHorizontalDragGestures(
                        onDragStart = { distance = 0f },
                        onDragEnd = { if (distance >= threshold) openDrawer() },
                    ) { _, delta -> distance += delta }
                },
                containerColor = background,
                contentColor = MaterialTheme.colorScheme.onSurface,
                contentWindowInsets = if (discussion) WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
                    else WindowInsets.safeDrawing,
                topBar = {
                    if (!discussion && !implementationWorkspace && screen != Screen.WORKTREES && screen != Screen.FLOWS && screen != Screen.CREWMATE) TopAppBar(
                        title = {
                            if (screen != Screen.HOME) Text(screen.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        },
                        navigationIcon = {
                            if (settingsPage || screen == Screen.INBOX) IconButton(onClick = ::back, modifier = Modifier.semantics { contentDescription = "Back" }) {
                                ChatIcon.Back.Draw(LocalContentColor.current, Modifier.size(22.dp))
                            } else if (screen != Screen.HOME) TextButton(onClick = ::home) { Text(if (screen == Screen.FOLDERS) "Cancel" else "Back") }
                            else ConversationMenu(::openDrawer)
                        },
                        actions = {
                            if (screen == Screen.INBOX) {
                                val jobs = state.flowState.clearableNotifications
                                ClearButton("Clear all", !state.flowUnavailable && jobs.isNotEmpty(), Modifier.padding(end = 10.dp)) {
                                    controller.clearFlowNotifications(jobs)
                                }
                            }
                        },
                        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                    )
                },
            ) { padding ->
                val frame = if (settingsPage) Modifier.fillMaxWidth().wrapContentWidth().widthIn(max = 600.dp) else Modifier
                Column(frame.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding().clipToBounds()) {
                    if (state.failure.isNotEmpty() && !drawerVisible) Box(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) { Failure(state.failure, controller::clearError) }
                    if (state.notice.isNotEmpty()) Box(Modifier.padding(horizontal = 16.dp, vertical = 5.dp)) { Muted(state.notice) }
                    if (screen != Screen.CREWMATE && journalDive == null && !state.historyBusy && state.bashPrompt == null &&
                        (state.permission.isNotEmpty() || state.question.isNotEmpty())) HumanRequests(state, controller)
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        when (screen) {
                            Screen.HOME -> if (switching) {
                                Box(Modifier.align(Alignment.TopStart).padding(start = 6.dp, top = 4.dp)) { ConversationMenu(::openDrawer) }
                                Progress("Loading conversation…", modifier = Modifier.align(Alignment.Center).size(50.dp))
                            } else if (state.implementationView && state.constructing) {
                                saveableScreenState.SaveableStateProvider("implement:${state.endpoint}:${state.sessionId}") {
                                    ImplementationScreen(state, controller, onParent = { go(Screen.PARENT) }, onSettings = ::go, onSessions = ::openDrawer)
                                }
                            } else {
                                // The font and glyph order are independent of the selected conversation.
                                val waveAtlas = rememberWaveAtlas()
                                val identity = state.newCrewmateChat?.let { "${state.crewmateWorkspace}:$it" } ?: state.sessionId
                                saveableScreenState.SaveableStateProvider("discussion:${state.endpoint}:$identity") {
                                    DiscussionScreen(state, controller, ::invoke, onParent = { go(Screen.PARENT) }, onSide = { id -> sideId = id; go(Screen.BTW) },
                                        onConnect = ::openDaemon, onSessions = ::openDrawer, locate = locate, consumeLocate = { locate = null },
                                        chatVisible = !drawerVisible && !state.connecting && !state.restoring && state.connectionError.isEmpty(),
                                        waveAtlas = waveAtlas, reading = reading,
                                        desktopModifier = Modifier.onGloballyPositioned { desktopButton = it },
                                        onFlow = { go(Screen.FLOWS); initialFlow = it }, onInboxBack = onInboxBack,
                                        onOpenRun = { openSession(it.conversationId) },
                                        crewmateActions = crewmateActions.takeIf { crewmateChat },
                                        currentDraft = { draft }, currentRecords = { records }, onWorktrees = { go(Screen.WORKTREES) }, onFolders = { go(Screen.FOLDERS) },
                                        modeModifier = Modifier.onGloballyPositioned { modeButton = it })
                                }
                            }
                            Screen.CREWMATE -> if (panel != null && state.crewmates) {
                                saveableScreenState.SaveableStateProvider(panelKey) {
                                    CrewmateScreen(state, controller, panel, crewmateActions, onSaved = { id ->
                                        saveableScreenState.removeState(panelKey)
                                        if (screen == Screen.CREWMATE && crewmate === panel) showCrewmate(CrewmateRoute(id))
                                    }, onFlow = { id ->
                                        if (state.agentFlows && state.flowState.flows.any { it.id == id }) {
                                            go(Screen.FLOWS); initialFlow = id
                                        } else controller.error("This flow is unavailable. Refresh to see the latest flows.")
                                    })
                                }
                            }
                            Screen.INBOX -> FlowInbox(state, controller) { openSession(it, visit) }
                            Screen.FLOWS -> key(state.endpoint) {
                                FlowsScreen(state, controller, initialFlow, ::openDrawer,
                                    onBackToProfile = panel?.let { { showCrewmate(it) } }) { openSession(it) }
                            }
                            Screen.PROVIDERS -> ProvidersScreen(state, controller, ::home)
                            Screen.MODELS -> ModelsScreen(state, controller, ::home)
                            Screen.PERMISSIONS -> PoliciesScreen(state, controller, ::home)
                            Screen.MCPS -> McpsScreen(state, controller)
                            Screen.WORKTREES -> WorktreesScreen(state, controller, ::home)
                            Screen.FOLDERS -> FoldersScreen(state, controller, ::home)
                            Screen.WALKTHROUGH -> key(state.endpoint, state.sessionId, state.info.str("workspace")) { WalkthroughScreen(state, controller) }
                            Screen.BTW -> SideConversationScreen(state, controller, sideId, sideText) { anchor, pageAnchor ->
                                locate = anchor to pageAnchor; home()
                            }
                            Screen.PARENT -> ParentScreen(state, controller, ::home, reading, ::openDrawer)
                            Screen.ABOUT -> AboutScreen()
                        }
                    }
                }
            }
        }
        confirm?.let { action -> Confirm(action.title, action.body, action.accept, { confirm = null }, action.approval, action.run) }
        if ((state.connecting && !state.connectingInEditor) || state.restoring || state.connectionError.isNotEmpty()) {
            ConnectionDialog(state, controller) { home(); openDaemon() }
        }
    }
}

@Composable
private fun ConnectionDialog(state: MobileState, controller: MobileController, select: () -> Unit) {
    val pending = state.connecting || state.restoring
    var visible by remember { mutableStateOf(!pending) }
    LaunchedEffect(pending) {
        if (pending && !visible) kotlinx.coroutines.delay(150)
        visible = true
    }
    if (!visible && pending) return
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    androidx.compose.ui.window.Dialog(onDismissRequest = {
        if (!pending) controller.dismissConnectionError()
    }, properties = DialogProperties(dismissOnClickOutside = false)) {
        Surface(shape = CompactShape, color = WorkspaceBottom, contentColor = MaterialTheme.colorScheme.onSurface) {
            Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (pending || state.waitingToReconnect) {
                    LoadingBuoy(if (state.waitingToReconnect) SlopModeColor else secondary, Modifier.size(50.dp))
                }
                Text(when {
                    state.restoring -> "Restoring your conversation"
                    state.connecting -> state.connectionLabel
                    else -> "Connection lost"
                }, style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface, textAlign = TextAlign.Center)
                if (!pending) {
                    Text(state.connectionError, color = SlopModeColor, textAlign = TextAlign.Center)
                    Button(onClick = controller::retry, modifier = Modifier.fillMaxWidth(), shape = CompactShape) { Text("Retry") }
                    OutlinedButton(onClick = { controller.dismissConnectionError(); select() },
                        modifier = Modifier.fillMaxWidth(), shape = CompactShape) { Text("Select or add a daemon") }
                } else if (state.connecting) {
                    TextButton(onClick = controller::cancelConnect) { Text("Cancel") }
                }
            }
        }
    }
}

internal data class ActionConfirmation(val title: String, val body: String, val accept: String, val approval: Boolean = false, val run: () -> Unit)

@Composable
internal fun ConversationMenu(open: () -> Unit) {
    val color = MaterialTheme.colorScheme.onSurface
    IconButton(onClick = open, modifier = Modifier.semantics { contentDescription = "Open conversations" }) {
        Canvas(Modifier.size(24.dp)) {
            for (height in listOf(6.dp, 12.dp, 18.dp)) {
                drawLine(color, Offset(3.dp.toPx(), height.toPx()), Offset(21.dp.toPx(), height.toPx()), 2.dp.toPx(), StrokeCap.Round)
            }
        }
    }
}

@Composable
internal fun HumanRequests(state: MobileState, controller: MobileController) {
    val permission = state.permission
    val question = state.question
    var reviewing by remember(state.endpoint, state.sessionId, permission.str("permissionId"), question.str("questionId")) { mutableStateOf(false) }
    val label = if (permission.isNotEmpty()) "Approval required · ${permission.str("tool")}" else "Question from SOS"
    Box(Modifier.padding(horizontal = 12.dp, vertical = 5.dp)) {
        Panel(color = Ink) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(label, Modifier.weight(1f), color = Sand, style = MaterialTheme.typography.titleSmall)
                Button(onClick = { reviewing = true }, enabled = !state.answering) { Text(if (state.answering) "Responding…" else "Review") }
            }
        }
    }
    if (!reviewing) return
    if (permission.isNotEmpty()) {
        val details = permission.obj("details")
        val arguments = details.obj("arguments").ifEmpty { permission.obj("arguments") }
        val edit = permission.str("tool") == "edit" && (arguments.isBatchEdit() || "files" in details)
        val deletingFlow = permission.str("tool") == "delete_flow"
        val title = if (deletingFlow) details.str("title").ifEmpty { "Delete flow?" } else "Allow ${permission.str("tool")}?"
        AlertDialog(onDismissRequest = { reviewing = false }, title = { Text(title, color = Sand) },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScrollCompat(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (deletingFlow) {
                        Muted(listOf(arguments.str("flowId"), details.str("workspace")).filter { it.isNotBlank() }.joinToString(" · "))
                        Text(details.str("consequences").ifEmpty { permission.words("patterns").joinToString("\n") })
                        return@Column
                    }
                    val directory = details.str("workdir").ifEmpty { permission.str("working_directory") }
                    if (directory.isNotEmpty()) Muted("Working directory: $directory")
                    permission.words("patterns").takeIf { it.isNotEmpty() }?.let { Text(it.joinToString("\n")) }
                    if (details.str("command").isNotEmpty()) CodeBlock(visibleControls(details.str("command")), "Bash")
                    if (edit) EditPreview(editFiles(arguments, details))
                    if ((!edit || details.items("files").isEmpty()) && details.str("diff").isNotEmpty()) CodeBlock(details.str("diff"), diff = true)
                    val other = details.filterKeys { it !in setOf("workdir", "command", "diff") && (!edit || it !in setOf("files", "arguments")) }
                    for ((key, value) in other) Text("$key: ${renderValue(value)}")
                    if (!edit && permission.obj("arguments").isNotEmpty()) Folding("Exact arguments") { CodeBlock(pretty(permission.obj("arguments")), "JSON") }
                    Muted("Always yes is remembered by this daemon integration, even across a live reconnect. It is not saved in session history.")
                    if (permission.words("always").isNotEmpty()) Muted("Remembered scope: ${permission.words("always").joinToString()}")
                }
            },
            confirmButton = {
                FlowActions {
                    TextButton(onClick = { reviewing = false }, enabled = !state.answering) { Text("Later") }
                    TextButton(onClick = { controller.replyPermission(permission.str("permissionId"), "no") }, enabled = !state.answering,
                        colors = ButtonDefaults.textButtonColors(contentColor = SlopModeColor)) { Text("No") }
                    if (deletingFlow) {
                        DeleteButton("Delete flow", !state.answering) { controller.replyPermission(permission.str("permissionId"), "yes") }
                    } else {
                        OutlinedButton(onClick = { controller.replyPermission(permission.str("permissionId"), "always") }, enabled = !state.answering,
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = SaneModeColor)) { Text("Always yes") }
                        Button(onClick = { controller.replyPermission(permission.str("permissionId"), "yes") }, enabled = !state.answering,
                            colors = decisionButtonColors(approved = true)) { Text("Yes") }
                    }
                }
            }, properties = DialogProperties(usePlatformDefaultWidth = false), modifier = Modifier.fillMaxWidth(0.94f))
    } else if (question.isNotEmpty()) {
        AlertDialog(onDismissRequest = { reviewing = false }, title = { Text("Question from SOS") }, text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScrollCompat(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Markdown(question.str("question"))
                question.words("options").forEachIndexed { index, option ->
                    OutlinedButton(onClick = { controller.replyQuestion(question.str("questionId"), choice = index) },
                        enabled = !state.answering, modifier = Modifier.fillMaxWidth()) { Text(option) }
                }
            }
        }, confirmButton = { TextButton(onClick = { controller.replyQuestion(question.str("questionId")) }, enabled = !state.answering) { Text("Decline to answer") } })
    }
}

internal fun visibleControls(text: String) = buildString {
    text.forEach { char -> if ((char.isISOControl() && char != '\n') || char in '\u202A'..'\u202E' || char in '\u2066'..'\u2069') append("\\u${char.code.toString(16).padStart(4, '0')}") else append(char) }
}

@Composable
private fun AboutScreen() {
    ScreenColumn {
        Section("SOS Mobile", "dev · Daemon protocol $ProtocolVersion")
        Panel { Text("AI code, human steering. The Android and iOS app connects to a remote SOS daemon over TLS. Active work is owned by the daemon, not this device.") }
        OpenLink("https://github.com/limpiddorg/sloporsane", "Source and releases")
        OpenLink("https://www.limpidd.com/", "SOS website")
        Muted("Mobile updates are distributed independently from the daemon. This development build does not check for updates automatically.")
    }
}
