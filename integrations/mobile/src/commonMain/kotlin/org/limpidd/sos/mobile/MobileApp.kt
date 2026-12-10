@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package org.limpidd.sos.mobile

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.launch

internal enum class Screen(val title: String) {
    HOME("Discussion"), CONNECTIONS("Daemon connections"),
    PROVIDERS("Providers"), MODELS("Model & reasoning"), PERMISSIONS("Permissions"), MCPS("MCP servers"),
    WORKTREES("Worktrees"), SKILLS("Skills"), BTW("Side conversations"), PARENT("Discussion preview"), ABOUT("About SOS"),
}

@Composable
internal fun MobileApp(controller: MobileController) {
    val state by controller.state.collectAsState()
    var screen by remember { mutableStateOf(Screen.HOME) }
    var confirm by remember { mutableStateOf<ActionConfirmation?>(null) }
    var sideText by remember { mutableStateOf("") }
    var sideId by remember { mutableStateOf("") }
    var insertSkill by remember { mutableStateOf("") }
    var locate by remember { mutableStateOf<Pair<String, String>?>(null) }
    val saveableScreenState = rememberSaveableStateHolder()
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val drawerVisible = drawer.currentValue != DrawerValue.Closed || drawer.targetValue != DrawerValue.Closed
    fun closeDrawer() { scope.launch { drawer.close() } }
    fun openDrawer() { focus.clearFocus(); scope.launch { drawer.open() } }
    fun go(page: Screen) { controller.clearError(); screen = page }
    fun home() { go(Screen.HOME) }
    fun openDaemon() { closeDrawer(); go(Screen.CONNECTIONS) }
    fun openNew() {
        if (!state.connected && state.sessionId.isEmpty() && state.unavailableSession.isEmpty()) closeDrawer()
        else controller.task { controller.freshSession(); closeDrawer() }
    }
    fun openSession(session: Record) {
        val id = session.str("id")
        if (id == state.discussionId || id == state.sessionId) {
            closeDrawer()
            return
        }
        val endpoint = state.endpoint
        val attach: () -> Unit = {
            controller.task {
                require(controller.state.value.endpoint == endpoint) { "The daemon connection changed. Choose a session again." }
                controller.attach(id)
                closeDrawer()
            }
        }
        if (state.busy) confirm = ActionConfirmation("Switch conversations?", "Queued messages stay as a draft. Switching does not explicitly stop the current turn.", "Switch", attach)
        else attach()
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
        if (first != "/btw" && first != trimmed) { controller.error("This action does not accept arguments."); return true }
        if (state.draft.images.isNotEmpty()) { controller.error("Remove the attachments before running a command, or use Actions to keep the draft."); return true }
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

    SosTheme {
        LaunchedEffect(screen) { if (screen != Screen.BTW) { sideId = ""; sideText = "" } }
        PlatformBack(screen != Screen.HOME || drawerVisible) { if (drawerVisible) closeDrawer() else home() }
        LaunchedEffect(screen, drawerVisible) {
            controller.discussionVisible(screen == Screen.HOME && !drawerVisible)
        }
        ModalNavigationDrawer(
            drawerState = drawer,
            gesturesEnabled = screen == Screen.HOME && drawerVisible,
            drawerContent = {
                ModalDrawerSheet(drawerContainerColor = MaterialTheme.colorScheme.background, drawerShape = SosShapes.extraSmall) {
                    ConversationsDrawer(drawer.targetValue == DrawerValue.Open, state, controller, ::openDaemon, ::openNew, ::openSession)
                }
            },
            scrimColor = Color.Black.copy(alpha = 0.55f),
        ) {
            val background = MaterialTheme.colorScheme.background
            val discussion = screen == Screen.HOME && !(state.implementationView && state.constructing)
            Scaffold(
                containerColor = if (discussion) WorkspaceBottom else background,
                contentColor = MaterialTheme.colorScheme.onSurface,
                contentWindowInsets = WindowInsets.safeDrawing,
                topBar = {
                    val conversationTitle = state.session.str("title").ifBlank {
                        when {
                            state.unavailableSession.isNotEmpty() -> "Conversation not attached"
                            state.implementationView -> "Implementation planning"
                            state.sessionId.isNotEmpty() -> "Untitled conversation"
                            else -> ""
                        }
                    }
                    TopAppBar(
                        title = {
                            if (screen != Screen.HOME) Text(screen.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        },
                        navigationIcon = {
                            if (screen != Screen.HOME) TextButton(onClick = ::home) { Text("Back") }
                            else if (conversationTitle.isEmpty()) ConversationMenu(::openDrawer)
                            else Row(Modifier.fillMaxWidth(0.6f), verticalAlignment = Alignment.CenterVertically) {
                                LeadingEllipsisText(conversationTitle, Modifier.weight(1f, fill = false),
                                    style = MaterialTheme.typography.labelLarge)
                                ConversationMenu(::openDrawer)
                            }
                        },
                        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                    )
                },
            ) { padding ->
                Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding().background(background)) {
                    if (state.failure.isNotEmpty() && !drawerVisible) Box(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) { Failure(state.failure, controller::clearError) }
                    if (state.notice.isNotEmpty()) Box(Modifier.padding(horizontal = 16.dp, vertical = 5.dp)) { Muted(state.notice) }
                    if (state.connecting && screen != Screen.CONNECTIONS) Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) { Progress(state.connectionLabel) }
                        TextButton(onClick = controller::cancelConnect) { Text("Stop retrying") }
                    }
                    if ((state.permission.isNotEmpty() || state.question.isNotEmpty()) && !state.historyBusy) HumanRequests(state, controller)
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        when (screen) {
                            Screen.HOME -> if (state.implementationView && state.constructing) {
                                saveableScreenState.SaveableStateProvider("implement:${state.endpoint}:${state.sessionId}") {
                                    ImplementationScreen(state, controller, onParent = { go(Screen.PARENT) }, onSettings = ::go)
                                }
                            } else {
                                saveableScreenState.SaveableStateProvider("discussion:${state.endpoint}:${state.sessionId}") {
                                    DiscussionScreen(state, controller, ::invoke, onParent = { go(Screen.PARENT) }, onSide = { id -> sideId = id; go(Screen.BTW) },
                                        onPickSkills = { go(Screen.SKILLS) }, onConnect = ::openDaemon, onSessions = ::openDrawer, incomingSkill = insertSkill,
                                        consumeSkill = { insertSkill = "" }, locate = locate, consumeLocate = { locate = null },
                                        animateWaves = !drawerVisible)
                                }
                            }
                            Screen.CONNECTIONS -> ConnectionsScreen(state, controller, ::home)
                            Screen.PROVIDERS -> ProvidersScreen(state, controller, ::home)
                            Screen.MODELS -> ModelsScreen(state, controller, ::home)
                            Screen.PERMISSIONS -> PoliciesScreen(state, controller, ::home)
                            Screen.MCPS -> McpsScreen(state, controller)
                            Screen.WORKTREES -> WorktreesScreen(state, controller)
                            Screen.SKILLS -> SkillsScreen(state) { insertSkill = it; home() }
                            Screen.BTW -> SideConversationScreen(state, controller, sideId, sideText) { anchor, pageAnchor ->
                                locate = anchor to pageAnchor; home()
                            }
                            Screen.PARENT -> ParentScreen(state, controller, ::home)
                            Screen.ABOUT -> AboutScreen()
                        }
                    }
                }
            }
        }
        confirm?.let { action -> Confirm(action.title, action.body, action.accept, { confirm = null }, action.run) }
    }
}

internal data class ActionConfirmation(val title: String, val body: String, val accept: String, val run: () -> Unit)

@Composable
private fun ConversationMenu(open: () -> Unit) {
    val color = LocalContentColor.current
    IconButton(onClick = open, modifier = Modifier.semantics { contentDescription = "Open conversations" }) {
        Canvas(Modifier.size(20.dp)) {
            for (height in listOf(5.dp, 10.dp, 15.dp)) {
                drawLine(color, Offset(3.dp.toPx(), height.toPx()), Offset(17.dp.toPx(), height.toPx()), 1.5.dp.toPx(), StrokeCap.Round)
            }
        }
    }
}

@Composable
private fun HumanRequests(state: MobileState, controller: MobileController) {
    val permission = state.permission
    val question = state.question
    var reviewing by remember(state.endpoint, state.sessionId, permission.str("permissionId"), question.str("questionId")) { mutableStateOf(false) }
    val label = if (permission.isNotEmpty()) "Approval required · ${permission.str("tool")}" else
        if (question.kind == "bash_prompt.requested") "Bash input required" else "Question from SOS"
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
        AlertDialog(onDismissRequest = { reviewing = false }, title = { Text("Allow ${permission.str("tool")}?", color = Sand) },
            text = {
                Column(Modifier.heightIn(max = 360.dp).verticalScrollCompat(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val directory = details.str("workdir").ifEmpty { permission.str("working_directory") }
                    if (directory.isNotEmpty()) Muted("Working directory: $directory")
                    permission.words("patterns").takeIf { it.isNotEmpty() }?.let { Text(it.joinToString("\n")) }
                    if (details.str("command").isNotEmpty()) CodeBlock(visibleControls(details.str("command")), "Bash")
                    if (details.str("diff").isNotEmpty()) CodeBlock(details.str("diff"), diff = true)
                    val other = details.filterKeys { it !in setOf("workdir", "command", "diff") }
                    for ((key, value) in other) Text("$key: ${renderValue(value)}")
                    if (permission.obj("arguments").isNotEmpty()) Folding("Exact arguments") { CodeBlock(pretty(permission.obj("arguments")), "JSON") }
                    Muted("Always yes is remembered by this daemon integration, even across a live reconnect. It is not saved in session history.")
                    if (permission.words("always").isNotEmpty()) Muted("Remembered scope: ${permission.words("always").joinToString()}")
                }
            },
            confirmButton = {
                FlowActions {
                    TextButton(onClick = { reviewing = false }, enabled = !state.answering) { Text("Later") }
                    TextButton(onClick = { controller.replyPermission(permission.str("permissionId"), "no") }, enabled = !state.answering) { Text("No", color = Rose) }
                    OutlinedButton(onClick = { controller.replyPermission(permission.str("permissionId"), "always") }, enabled = !state.answering) { Text("Always yes") }
                    Button(onClick = { controller.replyPermission(permission.str("permissionId"), "yes") }, enabled = !state.answering) { Text("Yes") }
                }
            }, properties = DialogProperties(usePlatformDefaultWidth = false), modifier = Modifier.fillMaxWidth(0.94f))
    } else if (question.kind == "bash_prompt.requested") {
        val fields = question.obj("fields")
        val values = remember(question.str("questionId")) { mutableStateMapOf<String, String>() }
        val valid = values.values.all { '\u0000' !in it && it.encodeToByteArray().size <= 4096 }
        AlertDialog(onDismissRequest = { reviewing = false }, title = { Text("Bash prompt") }, text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScrollCompat(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                CodeBlock(visibleControls(question.str("command")), "Bash")
                Muted(visibleControls(question.str("workdir")))
                fields.keys.forEach { field ->
                    Field(if (fields.flag(field)) "$field (secret)" else field, values[field].orEmpty(), { values[field] = it }, secret = fields.flag(field))
                }
                Muted("The model does not see prompt values in the command, but can see them if the command prints them.")
                if (!valid) Failure("Each value must be at most 4 KiB and contain no null bytes.")
            }
        }, confirmButton = { Button(onClick = { controller.replyQuestion(question.str("questionId"), values = obj(*fields.keys.map { it to values[it].orEmpty() }.toTypedArray())) },
            enabled = valid && !state.answering) { Text("Send values") } }, dismissButton = {
            TextButton(onClick = { controller.replyQuestion(question.str("questionId")) }, enabled = !state.answering) { Text("Reject") }
        })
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
