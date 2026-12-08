@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package org.limpidd.sos.mobile

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties

internal enum class Screen(val title: String) {
    HOME("Discussion"), CONNECTIONS("Daemons"), SESSIONS("Sessions"), ACTIONS("Actions"),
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
    fun go(page: Screen) { controller.clearError(); screen = page }
    fun home() { go(Screen.HOME) }
    fun openNew() {
        if (state.busy) controller.error("Wait for the current work or stop it before starting a new session.")
        else confirm = ActionConfirmation("New conversation?", "The current session stays in the session list.", "Start new") {
            controller.task { controller.freshSession(); home() }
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
        if (first != "/btw" && first != trimmed) { controller.error("This action does not accept arguments."); return true }
        if (state.draft.images.isNotEmpty()) { controller.error("Remove the attachments before running a command, or use Actions to keep the draft."); return true }
        controller.editDraft("")
        when (first) {
            "/daemon" -> go(Screen.CONNECTIONS)
            "/new" -> openNew()
            "/resume" -> go(Screen.SESSIONS)
            "/connect" -> go(Screen.PROVIDERS)
            "/model" -> go(Screen.MODELS)
            "/permissions" -> go(Screen.PERMISSIONS)
            "/mcps" -> go(Screen.MCPS)
            "/worktree" -> go(Screen.WORKTREES)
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

    MaterialTheme(colorScheme = SosColors) {
        LaunchedEffect(screen) { if (screen != Screen.BTW) { sideId = ""; sideText = "" } }
        PlatformBack(screen != Screen.HOME) { home() }
        LaunchedEffect(screen) { controller.discussionVisible(screen == Screen.HOME) }
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = WindowInsets.safeDrawing,
            topBar = {
                TopAppBar(
                    title = {
                        if (screen == Screen.HOME) Column {
                            Text("SOS", color = Mint, fontWeight = FontWeight.Black, style = MaterialTheme.typography.titleLarge)
                            val label = state.endpoints.saved.firstOrNull { it.url == state.endpoint }?.name ?: "Mobile workspace"
                            Muted(label)
                        } else Text(screen.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    },
                    navigationIcon = { if (screen != Screen.HOME) TextButton(onClick = ::home) { Text("Back") } },
                    actions = {
                        if (screen == Screen.HOME) {
                            TextButton(onClick = { go(if (state.connected) Screen.SESSIONS else Screen.CONNECTIONS) }) { Text(if (state.connected) "Sessions" else "Daemons") }
                            FilledTonalButton(onClick = { go(Screen.ACTIONS) }, modifier = Modifier.padding(end = 10.dp)) { Text("Actions") }
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = Ink),
                )
            },
        ) { padding ->
            Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding()) {
                if (state.failure.isNotEmpty()) Box(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) { Failure(state.failure, controller::clearError) }
                if (state.notice.isNotEmpty()) Box(Modifier.padding(horizontal = 16.dp, vertical = 5.dp)) { Muted(state.notice) }
                if (state.connecting && screen != Screen.CONNECTIONS) Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) { Progress(state.connectionLabel) }
                    TextButton(onClick = controller::cancelConnect) { Text("Stop retrying") }
                }
                if ((state.permission.isNotEmpty() || state.question.isNotEmpty()) && !state.historyBusy) HumanRequests(state, controller)
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    when (screen) {
                        Screen.HOME -> when {
                            state.endpoint.isEmpty() && !state.connected -> Welcome(state) { go(Screen.CONNECTIONS) }
                            state.implementationView && state.constructing -> saveableScreenState.SaveableStateProvider("implement:${state.endpoint}:${state.sessionId}") {
                                ImplementationScreen(state, controller, onParent = { go(Screen.PARENT) }, onSettings = ::go)
                            }
                            else -> saveableScreenState.SaveableStateProvider("discussion:${state.endpoint}:${state.sessionId}") {
                                DiscussionScreen(state, controller, ::invoke, onParent = { go(Screen.PARENT) }, onSide = { id -> sideId = id; go(Screen.BTW) },
                                    onPickSkills = { go(Screen.SKILLS) }, onConnect = { go(Screen.CONNECTIONS) }, onSessions = { go(Screen.SESSIONS) }, incomingSkill = insertSkill,
                                    consumeSkill = { insertSkill = "" }, locate = locate, consumeLocate = { locate = null })
                            }
                        }
                        Screen.CONNECTIONS -> ConnectionsScreen(state, controller, ::home)
                        Screen.SESSIONS -> SessionsScreen(state, controller, ::openNew, ::home)
                        Screen.ACTIONS -> ActionsScreen(state, controller, ::go, ::openNew, ::turnNavigation)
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
        confirm?.let { action -> Confirm(action.title, action.body, action.accept, { confirm = null }, action.run) }
    }
}

internal data class ActionConfirmation(val title: String, val body: String, val accept: String, val run: () -> Unit)

@Composable
private fun Welcome(state: MobileState, open: () -> Unit) {
    ScreenColumn {
        Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(22.dp)) {
            Column(Modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("YOUR WORKSPACE, ON THE GO", style = MaterialTheme.typography.labelLarge, color = Mint)
                Text("AI code,\nhuman steering", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
                Text("Start a conversation, review changes, and decide what runs. Your files and execution stay on your daemon.")
                Button(onClick = open) { Text(if (state.endpoints.saved.isEmpty()) "Connect a daemon" else "Choose a daemon") }
            }
        }
        Panel { Section("Sane", "Plan changes, inspect the work, and validate it step by step.") }
        Panel { Section("Slop", "Delegate directly, with the permissions you choose.") }
    }
}

@Composable
private fun ActionsScreen(state: MobileState, controller: MobileController, go: (Screen) -> Unit, fresh: () -> Unit,
                          navigateTurn: (Boolean) -> Unit) {
    ScreenColumn {
        Section("Workspace", "Commands are available as touch actions. Slash commands also work from the composer.")
        Panel {
            FlowActions {
                OutlinedButton(onClick = { go(Screen.CONNECTIONS) }) { Text("Daemons") }
                OutlinedButton(onClick = { go(Screen.SESSIONS) }, enabled = state.connected) { Text("Resume session") }
                OutlinedButton(onClick = fresh, enabled = state.connected && !state.constructing && !state.archive) { Text("New session") }
                OutlinedButton(onClick = { go(Screen.WORKTREES) }, enabled = state.connected && !state.implementationView) { Text("Worktrees") }
                OutlinedButton(onClick = { go(Screen.SKILLS) }, enabled = state.connected) { Text("Skills") }
            }
        }
        Section("Conversation")
        Panel {
            FlowActions {
                val idleSession = state.canCompose && !state.busy && state.sessionId.isNotBlank()
                OutlinedButton(onClick = { go(Screen.BTW) }, enabled = state.canCompose && state.sessionId.isNotBlank()) { Text("Side conversations") }
                OutlinedButton(onClick = { controller.summarize(true); go(Screen.HOME) }, enabled = idleSession) { Text("Recap") }
                OutlinedButton(onClick = { controller.summarize(false); go(Screen.HOME) }, enabled = idleSession) { Text("Compact") }
                OutlinedButton(onClick = { navigateTurn(false) }, enabled = idleSession) { Text("Undo turn") }
                OutlinedButton(onClick = { navigateTurn(true) }, enabled = idleSession) { Text("Redo turn") }
                if (state.implementationView) OutlinedButton(onClick = { go(Screen.PARENT) }) { Text("Discussion preview") }
            }
        }
        Section("Settings")
        Panel {
            FlowActions {
                for (page in listOf(Screen.PROVIDERS, Screen.MODELS, Screen.PERMISSIONS, Screen.MCPS, Screen.ABOUT)) {
                    OutlinedButton(onClick = { go(page) }, enabled = state.connected || page == Screen.ABOUT) { Text(page.title) }
                }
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
