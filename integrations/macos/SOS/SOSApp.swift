import SwiftUI

@main
struct SOSApp: App {
    @State private var model = WorkspaceModel()
    @NSApplicationDelegateAdaptor(ApplicationCoordinator.self) private var coordinator

    var body: some Scene {
        WindowGroup("SOS", id: "workspace", for: WindowSeed.self) { $seed in
            WorkspaceWindow(model: model, seed: seed, coordinator: coordinator)
                .onOpenURL(perform: model.open)
        }
        .defaultSize(width: 1050, height: 720)
        .commands { ReaderCommands(); UpdateCommands() }
        Settings { MenuPreferences(model: model) }
    }
}

// Keep the watcher and the menu alive independently of any one reader window.
@MainActor private final class ApplicationCoordinator: NSObject, NSApplicationDelegate {
    private var menu: MenuController?
    private var pending: [UUID: MenuAction] = [:]
    private weak var workspace: WorkspaceModel?

    #if SOS_MEASURE
    private var closeSignal: DispatchSourceSignal?

    func reportReady(_ window: NSWindow) {
        guard closeSignal == nil else { return }
        signal(SIGUSR1, SIG_IGN)
        let source = DispatchSource.makeSignalSource(signal: SIGUSR1, queue: .main)
        source.setEventHandler { [weak window] in
            window?.close()
            FileHandle.standardOutput.write(Data("MENU\n".utf8))
        }
        closeSignal = source
        source.resume()
        FileHandle.standardOutput.write(Data("READY\n".utf8))
    }
    #endif

    #if DEBUG
    func applicationWillFinishLaunching(_ notification: Notification) {
        if let style = ProcessInfo.processInfo.environment["SOS_TEST_APPEARANCE"] {
            NSApp.appearance = NSAppearance(named: style == "Light" ? .aqua : .darkAqua)
        }
    }
    #endif

    func install(_ model: WorkspaceModel, open: OpenWindowAction, settings: OpenSettingsAction) {
        guard menu == nil else { return }
        workspace = model
        NSWorkspace.shared.notificationCenter.addObserver(self, selector: #selector(wake),
            name: NSWorkspace.didWakeNotification, object: nil)
        menu = MenuController(model: model) { [weak self, weak model] action in
            guard let self, let model else { return }
            switch action {
            case .settings: settings()
            case .folder: model.chooseFolderAndShow(open)
            case .show:
                if let window = NSApp.orderedWindows.first(where: { $0.tabbingIdentifier == "SOS.conversations" }) {
                    window.makeKeyAndOrderFront(nil)
                } else { open(id: "workspace") }
            default:
                var seed = WindowSeed()
                if let current = model.current {
                    seed.scope = ReadingScope(daemon: model.daemonID(for: current.target), launch: current.workspace.path)
                }
                if case .open(let id) = action { seed.selection = id }
                else { pending[seed.id] = action }
                open(id: "workspace", value: seed)
            }
        }
    }

    @objc private func wake() { workspace?.wake() }
    func take(_ id: UUID) -> MenuAction? { pending.removeValue(forKey: id) }

    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool {
        !MenuController.keepRunning
    }
}

private extension WorkspaceModel {
    func chooseFolderAndShow(_ open: OpenWindowAction) {
        if !NSApp.windows.contains(where: { $0.tabbingIdentifier == "SOS.conversations" && $0.isVisible }) {
            open(id: "workspace")
        }
        chooseFolder()
    }
}

struct WindowSeed: Codable, Hashable {
    var id = UUID()
    var tabParent: Int?
    var scope: ReadingScope?
    var selection: String?
}

private struct Bookmark: Codable, Equatable {
    let scope: ReadingScope
    let selection: String?
    let workspace: String?
    let anchor: String?
    let offset: Int?
    let following: Bool
}

private struct WorkspaceWindow: View {
    let model: WorkspaceModel
    let seed: WindowSeed?
    let coordinator: ApplicationCoordinator
    @Environment(\.openWindow) private var openWindow
    @Environment(\.openSettings) private var openSettings
    @State private var pane = ReadingPane()
    @SceneStorage("readingBookmark") private var saved: Data?
    @SceneStorage("tabPlaced") private var tabPlaced = false
    @SceneStorage("inspector") private var inspector = false
    @State private var columns = NavigationSplitViewVisibility.all
    @State private var focusSearch = false
    @State private var showConnections = false
    @State private var showEnvironment = false
    @State private var workspaceSheet: ReaderCommand?
    @State private var showFlows = false
    @State private var cleanup: WorktreeOffer?
    @State private var palette = false
    @State private var window: NSWindow?
    @State private var restored = false
    #if SOS_MEASURE
    @State private var visible = false
    #endif
    @State private var closed = false

    private var summary: SessionSummary? {
        model.catalog.snapshot.sessions.first { $0.id == pane.selected }
    }

    private var bookmark: Bookmark? {
        guard let scope = pane.scope else { return nil }
        let position = pane.reader.position
        return Bookmark(scope: scope, selection: pane.selected, workspace: summary?.workspace,
                        anchor: position.anchor, offset: position.offset, following: position.following)
    }

    private var actions: ReaderActions {
        let reader = pane.reader
        var available: Set<ReaderCommand> = [.tab, .folder, .connections, .palette]
        if model.current != nil { available.formUnion([.disconnect, .refresh, .resume]) }
        if model.current != nil && model.catalog.ready {
            available.insert(.newChat)
            if model.catalog.capabilities.contains("agent_flows") { available.insert(.flows) }
            if model.catalog.capabilities.contains("temporary_chats") { available.insert(.temporary) }
        }
        if model.current != nil && (pane.selected == nil || reader.ready) {
            available.insert(.environment)
            if !pane.removingWorktrees && !reader.flowSession && !reader.implementationArchive && reader.request?.switchesImplementation != true {
                available.formUnion([.workspace, .worktrees])
            }
        }
        if pane.selected != nil || reader.composing { available.insert(.close) }
        if reader.ready && reader.page != nil { available.insert(.inspector) }
        let visiblePage = reader.showImplementation && reader.sane.readingDiscussion ? reader.sane.preview : reader.page
        if reader.canNavigate, reader.branches.reading == nil, let bounds = visiblePage?.bounds {
            if bounds.hasOlder { available.insert(.older) }
            if bounds.hasNewer { available.insert(.newer) }
            available.insert(.latest)
        }
        return ReaderActions(available: available) { action in
            switch action {
            case .tab:
                openWindow(id: "workspace", value: WindowSeed(tabParent: window?.windowNumber ?? NSApp.mainWindow?.windowNumber,
                                                              scope: pane.scope, selection: pane.selected))
            case .folder: model.chooseFolder()
            case .newChat, .temporary: pane.newChat(model, temporary: action == .temporary)
            case .workspace, .worktrees: workspaceSheet = action
            case .flows: showFlows = true
            case .connections: showConnections = true
            case .environment: showEnvironment = true
            case .disconnect: model.disconnect()
            case .refresh: model.catalog.refresh()
            case .resume: columns = .all; focusSearch = true
            case .close: pane.select(nil, model: model)
            case .inspector: inspector.toggle()
            case .older: reader.navigate("before")
            case .newer: reader.navigate("after")
            case .latest: reader.navigate("latest")
            case .palette: palette = true
            }
        }
    }

    var body: some View {
        let commands = actions
        Group {
            if model.current != nil {
                NavigationSplitView(columnVisibility: $columns) {
                    SessionSidebar(catalog: model.catalog, flows: model.flows, commands: commands, focusSearch: $focusSearch, selection: Binding(
                        get: { pane.selected }, set: { id in
                            if id != pane.selected { pane.select(id, model: model) }
                        }), review: { cleanup = $0 }) { id in
                            openWindow(id: "workspace", value: WindowSeed(scope: pane.scope, selection: id))
                        }
                        .navigationSplitViewColumnWidth(min: 218, ideal: 268, max: 420)
                        .id(model.current?.id)
                } detail: {
                    GeometryReader { area in
                        if pane.selected != nil || pane.reader.composing {
                            ConversationView(reader: pane.reader, actions: commands) {
                                if let id = pane.selected { pane.select(id, model: model) }
                                else { pane.newChat(model, temporary: pane.reader.temporary) }
                            }
                            .id(pane.reader.generation)
                            .frame(width: area.size.width, height: area.size.height)
                        } else { welcome }
                    }
                    .frame(minWidth: 320)
                    .inspector(isPresented: Binding(get: { inspector && pane.reader.page != nil }, set: { inspector = $0 })) {
                        ConversationInspector(reader: pane.reader)
                            .inspectorColumnWidth(min: 200, ideal: 260, max: 380)
                    }
                }
                .navigationSplitViewStyle(.balanced)
                .toolbar {
                    if columns == .detailOnly {
                        Button("Commands", systemImage: "command") { commands.perform(.palette) }.help("Commands (⌘K)")
                    }
                    Button("Folders and Worktrees", systemImage: "folder") { commands.perform(.workspace) }
                        .disabled(!commands.available.contains(.workspace)).help("Folders and Worktrees (⇧⌘O)")
                    Button("Connections", systemImage: "network") { commands.perform(.connections) }.help("Connections (⇧⌘K)")
                    Button("Environment Settings", systemImage: "gearshape") { commands.perform(.environment) }
                        .disabled(!commands.available.contains(.environment)).help("Environment Settings (⇧⌘E)")
                    Button("Inspector", systemImage: "sidebar.right") { commands.perform(.inspector) }
                        .disabled(!commands.available.contains(.inspector)).help("Conversation inspector (⌥⌘I)")
                }
            } else { welcome }
        }
        .frame(minWidth: 620, minHeight: 420)
        .dropDestination(for: URL.self) { urls, _ in
            if pane.reader.discussion, !urls.isEmpty, urls.allSatisfy({ $0.isFileURL && !$0.hasDirectoryPath }) {
                pane.reader.position.attach(urls)
                return true
            }
            guard urls.count == 1, let folder = urls.first, folder.isFileURL else { return false }
            model.open(folder)
            return model.progress != nil
        }
        .safeAreaInset(edge: .bottom) {
            if model.current != nil, pane.selected != nil || pane.reader.composing, !showConnections,
               model.failure != nil || model.progress != nil {
                HStack(spacing: 12) {
                    ConnectionStatus(model: model)
                    if model.failure != nil { Button("Dismiss", action: model.cancelAttempt) }
                }.padding(12).background(.bar)
            } else if let message = pane.workspaceNotice {
                HStack {
                    Text(message).textSelection(.enabled)
                    Spacer()
                    Button("Dismiss") { pane.workspaceNotice = nil }
                }.padding(10).background(.bar)
            }
        }
        .navigationTitle(summary?.label ?? pane.reader.flowJob?.title ?? "SOS")
        .focusedSceneValue(\.readerActions, commands)
        .background(WindowHandle { attached in
            guard window == nil else { return }
            window = attached
            #if SOS_MEASURE
            visible = attached.occlusionState.contains(.visible)
            #endif
            if !tabPlaced, let number = seed?.tabParent, let parent = NSApp.window(withWindowNumber: number), parent !== attached {
                tabPlaced = true
                if parent.tabbedWindows?.contains(attached) != true { parent.addTabbedWindow(attached, ordered: .above) }
                attached.makeKeyAndOrderFront(nil)
            }
        })
        .onReceive(NotificationCenter.default.publisher(for: NSWindow.willCloseNotification)) { event in
            if let window, event.object as? NSWindow === window {
                macPerformance.emitEvent("Window closed")
                closed = true
                pane.reader.stop()
                self.window = nil
            }
        }
        .onAppear {
            macPerformance.emitEvent("Window appeared")
            coordinator.install(model, open: openWindow, settings: openSettings)
            if let image = BrandAssets.icon { NSApp.applicationIconImage = image }
            #if SOS_MEASURE
            if let path = ProcessInfo.processInfo.environment["SOS_MEASURE_FOLDER"] {
                NSApp.activate(ignoringOtherApps: true)
                model.open(URL(filePath: path, directoryHint: .isDirectory))
                return
            }
            #endif
            resume()
            if let seed, let action = coordinator.take(seed.id) {
                switch action {
                case .connections: showConnections = true
                case .newChat where pane.scope == seed.scope: commands.perform(.newChat)
                case .flows where pane.scope == seed.scope: commands.perform(.flows)
                default: break
                }
            }
        }
        .onChange(of: model.current?.id) { _, id in
            showEnvironment = false
            showFlows = false
            workspaceSheet = nil
            cleanup = nil
            if id != nil { showConnections = false }
            if id == nil && model.retryTarget == nil && model.progress == nil { saved = nil }
            bind()
        }
        .onChange(of: model.catalog.ready) { _, ready in
            if ready { macPerformance.emitEvent("Catalog ready") }
            bind()
        }
        #if SOS_MEASURE
        .onReceive(NotificationCenter.default.publisher(for: NSWindow.didChangeOcclusionStateNotification)) { event in
            if let window, event.object as? NSWindow === window { visible = window.occlusionState.contains(.visible) }
        }
        .onChange(of: visible && model.catalog.ready, initial: true) { _, ready in
            if ready, let window { coordinator.reportReady(window) }
        }
        #endif
        .onChange(of: model.flows.ready) { _, ready in if ready { bind() } }
        .onChange(of: model.catalog.snapshot.version) { _, _ in bind() }
        .onChange(of: pane.reader.forkID) { _, id in if id != nil { openFork() } }
        .onChange(of: model.current?.workspace.path) { _, _ in bind() }
        .onChange(of: summary?.workspace) { _, _ in bind() }
        .onChange(of: bookmark) { _, next in
            if restored, let next { saved = try? JSONEncoder().encode(next) }
        }
        .sheet(isPresented: $showConnections) { ConnectionSheet(model: model) }
        .sheet(isPresented: $showFlows) {
            FlowBrowser(model: model) { id in
                showFlows = false
                pane.select(id, model: model)
            }
        }
        .sheet(isPresented: $showEnvironment) {
            if let active = model.current {
                EnvironmentSheet(model: model, active: active, pane: pane)
            }
        }
        .sheet(item: $workspaceSheet) { action in
            if let active = model.current { WorkspaceSheet(model: model, active: active, pane: pane, worktrees: action == .worktrees) }
        }
        .sheet(item: $cleanup) { offer in
            if let active = model.current { WorkspaceSheet(model: model, active: active, pane: pane, offer: offer) }
        }
        .onChange(of: pane.reader.generation) { _, _ in showEnvironment = false; workspaceSheet = nil }
        .sheet(isPresented: $palette) { CommandPalette(actions: actions) }
    }

    private func resume() {
        guard !restored, !closed else { return }
        guard model.current == nil, model.progress == nil, let saved,
              let mark = try? JSONDecoder().decode(Bookmark.self, from: saved) else { bind(); return }
        let folder = URL(filePath: mark.scope.launch, directoryHint: .isDirectory)
        if model.daemonID(for: .local(folder)) == mark.scope.daemon {
            model.open(folder)
        } else if let profile = model.profiles.first(where: { $0.id == mark.scope.daemon }) {
            model.connect(.remote(profile))
        }
    }

    private func openFork() {
        guard !closed, let id = pane.reader.forkID, model.catalog.ready,
              model.catalog.snapshot.sessions.contains(where: { $0.id == id }) else { return }
        pane.reader.forkID = nil
        openWindow(id: "workspace", value: WindowSeed(scope: pane.scope, selection: id))
    }

    private func bind() {
        guard !closed else { return }
        openFork()
        guard !restored, let active = model.current, model.catalog.ready else {
            if restored || model.current == nil { pane.bind(model) }
            return
        }
        let scope = ReadingScope(daemon: model.daemonID(for: active.target), launch: active.workspace.path)
        let mark = saved.flatMap { try? JSONDecoder().decode(Bookmark.self, from: $0) }
        let selection = mark?.scope == scope ? mark?.selection : (seed?.scope == scope ? seed?.selection : nil)
        pane.bind(model, restored: selection)
        if let mark, mark.scope == scope, mark.workspace == summary?.workspace, pane.selected != nil {
            pane.reader.position.anchor = mark.anchor
            pane.reader.position.offset = mark.offset
            pane.reader.position.following = mark.following
        }
        restored = true
    }

    private var welcome: some View {
        GeometryReader { area in
            let compact = model.current != nil && (area.size.width < 490 || area.size.height < 550)
            let waterHeight = min(230, area.size.height * (compact ? 0.21 : 0.30))
            ZStack(alignment: .bottom) {
                SiteSky().ignoresSafeArea()
                ASCIIWater().frame(height: waterHeight)
                ScrollView {
                    welcomeActions(compact: compact)
                        .padding(.horizontal, 24).padding(.vertical, compact ? 16 : 44)
                        .frame(maxWidth: .infinity, minHeight: max(0, area.size.height - waterHeight))
                }.scrollBounceBehavior(.basedOnSize).padding(.bottom, waterHeight)
            }.overlay(alignment: .topLeading) {
                if model.current == nil { Wordmark(width: 74).padding(.horizontal, 26).padding(.top, 12) }
            }
        }
    }

    private func welcomeActions(compact: Bool) -> some View {
        VStack(spacing: compact ? 12 : 16) {
            if let current = model.current {
                Text((current.workspace.path as NSString).lastPathComponent).heroTitle(compact ? 26 : 34)
                    .lineLimit(2).truncationMode(.middle)
                Label("Connected to \(current.target.label)", systemImage: "checkmark.circle")
                Text(current.workspace.path).lineLimit(2).truncationMode(.middle).help(current.workspace.path)
                    .foregroundStyle(.secondary).textSelection(.enabled)
                Button("New Chat", systemImage: "square.and.pencil") { actions.perform(.newChat) }
                    .buttonStyle(.borderedProminent).controlSize(.large).disabled(!actions.available.contains(.newChat))
                HStack {
                    if model.browser.destination(.webApp, for: current.target) != nil {
                        Button("Open Web App") { model.browser.open(.webApp, for: current.target) }
                            .help(model.browser.instructions(for: current))
                    } else if current.target.account == nil {
                        Button("Pair Web App…") { showConnections = true }
                    }
                    if current.target.account != nil {
                        Button("Open Portal") { model.browser.open(.portal, for: current.target) }
                    }
                }
            } else {
                Text("Open a workspace").heroTitle(36)
                Text("Choose a local folder or connect to a remote daemon.").foregroundStyle(.secondary)
            }
            ConnectionStatus(model: model)
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 12) { connectionButtons }.fixedSize()
                HStack(spacing: 12) { connectionButtons }.labelStyle(.iconOnly)
            }.controlSize(compact ? .regular : .large).padding(.top, compact ? 0 : 8)
        }
        .multilineTextAlignment(.center).font(.custom("DM Sans", size: 15))
    }

    @ViewBuilder private var connectionButtons: some View {
        if model.current != nil {
            Button("Disconnect", systemImage: "power", action: model.disconnect).help("Disconnect")
            Button("Connections…", systemImage: "network") { showConnections = true }.help("Connections (⇧⌘K)")
            Button("Open Folder…", systemImage: "folder", action: model.chooseFolder).help("Open Folder (⌘O)")
        } else {
            Button("Connections…", systemImage: "network") { showConnections = true }
            Button("Open Folder…", systemImage: "folder", action: model.chooseFolder).buttonStyle(.borderedProminent)
        }
    }
}

private struct WindowHandle: NSViewRepresentable {
    let attach: @MainActor (NSWindow) -> Void

    final class Handle: NSView {
        var attach: (@MainActor (NSWindow) -> Void)?
        override func viewDidMoveToWindow() {
            super.viewDidMoveToWindow()
            guard let window else { return }
            window.tabbingIdentifier = "SOS.conversations"
            Task { @MainActor in self.attach?(window) }
        }
    }

    func makeNSView(context: Context) -> Handle {
        let view = Handle()
        view.attach = attach
        return view
    }
    func updateNSView(_ nsView: Handle, context: Context) {}
}
