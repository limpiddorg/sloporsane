import SwiftUI
import UniformTypeIdentifiers

extension Destination {
    func localItem(_ path: String) -> URL? {
        guard case .local = self, path.hasPrefix("/"), !path.utf8.contains(0) else { return nil }
        return URL(filePath: path, directoryHint: .inferFromPath)
    }
}

struct WorkspaceSheet: View {
    let model: WorkspaceModel
    let active: ActiveWorkspace
    let pane: ReadingPane
    var offer: WorktreeOffer?
    @Environment(\.dismiss) private var dismiss
    @State private var manager: WorkspaceControls?
    @State private var failure: String?
    @State var worktrees = false
    @State private var creating = false
    @State private var name = ""
    @FocusState private var editingName: Bool
    @AppStorage("preferredEditor") private var editor = "com.apple.TextEdit"

    private var readOnly: Bool {
        offer == nil && (pane.reader.discussionLocked || !(pane.reader.page?.session.active_implementation_id ?? "").isEmpty)
    }

    private var locked: Bool { readOnly || pane.reader.live.executing }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 12) {
                PanelTitle(title)
                Spacer()
                let source = [active.target.label, manager?.workspace ?? ""].filter { !$0.isEmpty }.joined(separator: " · ")
                Text(source).foregroundStyle(.secondary).lineLimit(1).truncationMode(.middle).help(source).textSelection(.enabled)
                if let manager, offer == nil && manager.preview == nil {
                    if readOnly { Text("Read only").fixedSize().foregroundStyle(.secondary) }
                    else if manager.slop { Text("Slop").bold().foregroundStyle(Color.slop) }
                    else {
                        Button("Use Slop") { manager.run { try await manager.setMode(slop: true) } }
                            .help("Use Slop only while this manager is open.").disabled(manager.busy || locked)
                    }
                }
            }
            if let manager {
                if let error = manager.error { PanelMessage(message: error, color: .slop) }
                if let plan = manager.preview, !readOnly {
                    RemovalView(manager: manager, plan: plan)
                } else {
                    Group {
                        if let offer { cleanup(offer) }
                        else if creating { creation(manager) }
                        else { browser(manager) }
                    }.disabled(manager.busy)
                    actions(manager)
                }
            } else {
                if let failure { PanelMessage(message: failure, color: .slop) } else { ProgressView("Connecting…") }
                Spacer()
                Button("Cancel", role: .cancel) { dismiss() }.keyboardShortcut(.cancelAction)
            }
        }
        .settingsPanel(width: 720)
        .task { await connect() }
        .onChange(of: manager?.finished) { _, done in if done == true { dismiss() } }
        .onDisappear { manager?.close() }
    }

    private var title: String {
        if let plan = manager?.preview { return plan.confirmingLoss ? "Confirm permanent deletion" : "Review worktree deletion" }
        if offer != nil { return "Conversation deleted" }
        if creating { return worktrees ? "New worktree" : "New folder" }
        return "Workspace"
    }

    @ViewBuilder private func cleanup(_ offer: WorktreeOffer) -> some View {
        Text("Review the worktrees created by the deleted conversation? Cancel keeps them and does not restore the conversation.")
        ScrollView {
            VStack(alignment: .leading, spacing: 12) {
                ForEach(offer.paths, id: \.self) { Text($0) }
            }.frame(maxWidth: .infinity, alignment: .leading).textSelection(.enabled)
        }
    }

    @ViewBuilder private func creation(_ manager: WorkspaceControls) -> some View {
        TextField(worktrees ? "Worktree name" : "Folder name", text: $name)
            .textFieldStyle(.roundedBorder).focused($editingName).onAppear { editingName = true }
        ScrollView {
            VStack(alignment: .leading, spacing: 8) {
                if worktrees {
                    Text("Create a branch from committed HEAD and switch to it. Local edits are not copied.")
                    if !name.isEmpty { Text("sos/\(name.trimmingCharacters(in: .whitespacesAndNewlines))").bold() }
                } else {
                    Text("Create a folder here, then use Select Folder to move the conversation.")
                    Text(manager.entries.string("path")).bold()
                }
            }.frame(maxWidth: .infinity, alignment: .leading).textSelection(.enabled)
        }
    }

    private func actions(_ manager: WorkspaceControls) -> some View {
        let directory = manager.entries.string("path")
        let validDirectory = !directory.isEmpty && directory == manager.path
        return HStack(spacing: 12) {
            Button(manager.busy ? "Close" : "Cancel", role: .cancel) {
                if creating && !manager.busy { creating = false; name = ""; manager.error = nil }
                else { dismiss() }
            }.keyboardShortcut(.cancelAction)
            Spacer()
            if manager.busy { ProgressView("Updating workspace…").controlSize(.small) }
            else if offer != nil {
                Button(manager.slop ? "Review Cleanup…" : "Switch to Slop and Review Cleanup…") {
                    manager.run {
                        if !manager.slop { try await manager.setMode(slop: true) }
                        try await manager.review()
                    }
                }
            } else if creating {
                let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
                Button(worktrees ? "Create and Switch" : "Create Folder") {
                    manager.run {
                        if worktrees { try await manager.move("worktree.create", to: trimmed) }
                        else { try await manager.browse(directory, creating: name) }
                        name = ""
                        creating = false
                    }
                }.keyboardShortcut(.defaultAction)
                    .disabled(trimmed.isEmpty || !manager.slop || locked || (!worktrees && !validDirectory))
            } else if !worktrees {
                if active.target.localItem(directory) != nil {
                    Button("Choose Editor…", action: chooseEditor).help(editor)
                }
                Button("Select Folder") { manager.run { try await manager.move("workspace.switch", to: directory) } }
                    .buttonStyle(.borderedProminent).disabled(locked || !validDirectory || directory == manager.workspace)
            } else if !manager.selected.isEmpty {
                Text("\(manager.selected.count) selected · \(manager.space(Array(manager.selected)))").monospacedDigit()
                Button("Clear Selection") { manager.selected.removeAll() }
                TrashButton(title: "Review deletion of selected worktrees") { manager.run { try await manager.review() } }
                    .disabled(readOnly || !manager.slop)
            } else {
                Text("Primary and external worktrees are protected.").foregroundStyle(.secondary)
            }
        }
    }

    private func connect() async {
        let epoch = pane.reader.generation
        let id = pane.selected
        let controls: WorkspaceControls
        do {
            if let offer {
                guard active.id == model.current?.id else { throw ConnectionIssue.disconnected }
                controls = try model.catalog.startCleanup(offer)
            } else if let peer = try pane.controlsPeer() {
                // The sidebar keeps the Discussion selected while the peer is attached to Implement.
                controls = WorkspaceControls(peer: peer, sessionID: pane.reader.page?.session.id, slop: pane.reader.attachedInSlop)
            } else {
                let peer = try await model.readerConnection(for: active)
                try Task.checkCancellation()
                controls = WorkspaceControls(peer: peer)
                let folder: URL? = if case .local(let url) = active.target { url } else { nil }
                let (ready, signal) = AsyncStream<String>.makeStream()
                let task = Task {
                    defer { signal.finish() }
                    do { try await peer.run(folder: folder) { signal.yield($0.path) } }
                    catch { if !Task.isCancelled { failure = error.localizedDescription } }
                }
                guard await ready.first(where: { @Sendable _ in true }) == active.workspace.path, !Task.isCancelled else {
                    task.cancel()
                    if failure == nil { failure = "The launch workspace changed. Reconnect and try again." }
                    return
                }
                controls.launchTask = task
            }
        } catch { failure = error.localizedDescription; return }
        controls.report = { message in
            if active.id == model.current?.id { pane.workspaceNotice = message }
        }
        controls.onMove = { session, workspace, configuration in
            guard active.id == model.current?.id, epoch == pane.reader.generation, pane.selected == id else { return }
            pane.workspaceNotice = "Workspace changed. Skills and MCPs still use \(configuration). Local edits were not copied."
            pane.moved(to: session, workspace: workspace, model: model)
        }
        controls.onRemoving = { removing in
            pane.removingWorktrees = removing
            if !removing, active.id == model.current?.id { model.catalog.refresh(); pane.bind(model) }
        }
        manager = controls
        if offer == nil {
            controls.run {
                try await controls.load()
                if worktrees {
                    guard controls.repositoryLabel != nil else {
                        worktrees = false
                        throw ConnectionIssue("Select a Git repository to manage worktrees.")
                    }
                    try await controls.list()
                }
            }
        }
    }

    @ViewBuilder private func browser(_ manager: WorkspaceControls) -> some View {
        if manager.repositoryLabel != nil {
            Picker("View", selection: $worktrees) {
                Text("Folders").tag(false)
                Label("Worktrees", systemImage: "arrow.triangle.branch").tag(true)
            }.pickerStyle(.segmented).labelsHidden()
                .onChange(of: worktrees) { _, showing in if showing { manager.run { try await manager.list() } } }
        }
        if locked { Text("Wait for execution or Implement to finish before switching.").font(.callout).foregroundStyle(.secondary) }
        if worktrees, let label = manager.repositoryLabel { managerRows(manager, label: label) }
        else { folders(manager) }
    }

    private func switchHint(_ manager: WorkspaceControls) -> some View {
        Text((manager.sessionID == nil ? "Switching starts an empty conversation. " : "") +
             "Skills and MCPs stay inherited. AGENTS follows the directory. Local edits are not copied.")
            .font(.callout).foregroundStyle(.secondary).padding(.vertical, 8)
    }

    @ViewBuilder private func folders(_ manager: WorkspaceControls) -> some View {
        @Bindable var manager = manager
        let directory = manager.entries.string("path")
        let parent = manager.entries.string("parent")
        let folders = manager.entries["folders"]?.strings ?? []
        let files = manager.entries["files"]?.strings ?? []
        HStack(spacing: 12) {
            Button("Parent Folder", systemImage: "arrow.up") { manager.run { try await manager.browse(parent) } }
                .labelStyle(.iconOnly).help("Parent folder")
                .disabled(parent.isEmpty || parent == directory)
            TextField("Absolute path on daemon host", text: $manager.path)
                .font(.system(.body, design: .monospaced)).textFieldStyle(.roundedBorder)
                .onSubmit { manager.run { try await manager.browse(manager.path) } }
            Button("Go") { manager.run { try await manager.browse(manager.path) } }.disabled(manager.path.isEmpty)
        }
        HStack(spacing: 12) {
            Text("\(folders.count) \(folders.count == 1 ? "folder" : "folders") · \(files.count) \(files.count == 1 ? "file" : "files")")
                .foregroundStyle(.secondary)
            Spacer()
            if !manager.slop { Text("Requires Slop").font(.callout).foregroundStyle(.secondary) }
            Button("New Folder…", systemImage: "folder.badge.plus") { creating = true }
                .disabled(!manager.slop || locked || directory.isEmpty || manager.path != directory)
        }
        List {
            if !directory.isEmpty && folders.isEmpty && files.isEmpty {
                Text("This folder is empty.").foregroundStyle(.secondary)
            }
            ForEach(folders, id: \.self) { name in
                Button { manager.run { try await manager.browse(child(name, of: directory)) } } label: {
                    HStack(spacing: 12) {
                        Label(name, systemImage: "folder").lineLimit(1).truncationMode(.middle)
                        Spacer()
                        Image(systemName: "chevron.right").foregroundStyle(.secondary).accessibilityHidden(true)
                    }.padding(.vertical, 8).contentShape(Rectangle())
                }.buttonStyle(.plain)
                    .accessibilityLabel(name).help(child(name, of: directory))
            }
            ForEach(files, id: \.self) { name in
                HStack(spacing: 12) {
                    Label(name, systemImage: "doc").foregroundStyle(.secondary).lineLimit(1).truncationMode(.middle)
                        .help(child(name, of: directory))
                    Spacer()
                    if let url = active.target.localItem(child(name, of: directory)) {
                        Button("Reveal in Finder", systemImage: "magnifyingglass") {
                            NSWorkspace.shared.activateFileViewerSelecting([url])
                        }.labelStyle(ActionIcon()).help("Reveal in Finder")
                        Button("Open in Editor", systemImage: "square.and.pencil") {
                            open(url, manager: manager)
                        }.labelStyle(ActionIcon()).help("Open in preferred editor")
                    }
                }.buttonStyle(.borderless).padding(.vertical, 4)
            }
            switchHint(manager)
        }
        .id(directory).frame(minHeight: 80)
        .accessibilityLabel("Folders and files")
    }

    private func child(_ name: String, of path: String) -> String { path == "/" ? "/" + name : path + "/" + name }

    private func chooseEditor() {
        let panel = NSOpenPanel()
        panel.allowedContentTypes = [.applicationBundle]
        panel.directoryURL = URL(filePath: "/Applications", directoryHint: .isDirectory)
        panel.begin { result in
            if result == .OK, let url = panel.url, let id = Bundle(url: url)?.bundleIdentifier { editor = id }
        }
    }

    private func open(_ file: URL, manager: WorkspaceControls) {
        guard active.id == model.current?.id, case .local = active.target,
              let app = NSWorkspace.shared.urlForApplication(withBundleIdentifier: editor),
              (try? file.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile) == true else {
            manager.error = "Choose an installed editor and a regular local file."
            return
        }
        Task {
            do { _ = try await NSWorkspace.shared.open([file], withApplicationAt: app, configuration: .init()) }
            catch { manager.error = error.localizedDescription }
        }
    }

    @ViewBuilder private func managerRows(_ manager: WorkspaceControls, label: String) -> some View {
        HStack(spacing: 12) {
            VStack(alignment: .leading, spacing: 8) {
                Label(label, systemImage: "arrow.triangle.branch").bold().lineLimit(1).truncationMode(.middle).help(label)
                Text("\(manager.trees.count) \(manager.trees.count == 1 ? "worktree" : "worktrees") · \(manager.space(manager.trees.map(\.id)))")
                    .monospacedDigit().foregroundStyle(.secondary)
            }
            Spacer()
            Button("New Worktree…", systemImage: "plus") { creating = true }.disabled(locked || !manager.slop)
        }
        if !locked {
            Text("Choosing a row switches directories immediately." + (manager.slop ? "" : " Worktree actions require Slop."))
                .font(.callout).foregroundStyle(.secondary)
        }
        List {
            HStack(spacing: 8) {
                Text("Branch").padding(.leading, 28)
                Spacer()
                Text("Last used ↓").frame(width: 112, alignment: .leading)
                Text("Size").frame(width: 96, alignment: .trailing)
            }.font(.callout).foregroundStyle(.secondary)
            ForEach(manager.trees) { tree in
                let selected = manager.selected.contains(tree.id)
                HStack(spacing: 12) {
                    if tree.selectable {
                        Toggle("Select \(tree.branch) for deletion", isOn: Binding(get: { manager.selected.contains(tree.id) }, set: { checked in
                            if checked { manager.selected.insert(tree.id) } else { manager.selected.remove(tree.id) }
                        })).toggleStyle(.checkbox).labelsHidden().disabled(readOnly || !manager.slop).frame(width: 16)
                    } else { Image(systemName: "lock").accessibilityLabel("Protected").frame(width: 16) }
                    Button { manager.run { try await manager.move("worktree.switch", to: tree.id) } } label: {
                        checkoutLabel(tree, manager: manager, listing: true).padding(.vertical, 8).contentShape(Rectangle())
                    }.buttonStyle(.plain).disabled(locked || !manager.slop || tree.id == manager.workspace)
                }.listRowBackground(selected ? Color(nsColor: .unemphasizedSelectedContentBackgroundColor) : Color.clear)
            }
            switchHint(manager)
        }.accessibilityLabel("Worktrees").frame(minHeight: 80)
    }
}

private extension Checkout {
    var lastUsed: String {
        if row.bool("current") { return "Now" }
        guard let timestamp = row["lastUsed"]?.integer, timestamp > 0 else { return "Never" }
        return Date(timeIntervalSince1970: Double(timestamp) / 1000).formatted(.relative(presentation: .named))
    }
}

@MainActor private func checkoutLabel(_ tree: Checkout, manager: WorkspaceControls, listing: Bool = false) -> some View {
    HStack(spacing: 8) {
        VStack(alignment: .leading, spacing: 8) {
            Text(tree.branch).bold().lineLimit(listing ? 1 : nil).truncationMode(.middle).help(tree.branch)
            Text(tree.id).font(.callout).foregroundStyle(.secondary).lineLimit(listing ? 1 : nil).truncationMode(.middle).help(tree.id)
            if !tree.status.isEmpty { Text(tree.status).font(.callout).foregroundStyle(.orange) }
        }
        Spacer()
        if listing { Text(tree.lastUsed).foregroundStyle(.secondary).frame(width: 112, alignment: .leading) }
        Text(manager.space([tree.id])).monospacedDigit().frame(width: 96, alignment: .trailing)
            .help(manager.sizes["errors"]?[tree.id]?.text ?? "Allocated disk space")
    }
}

private struct RemovalView: View {
    let manager: WorkspaceControls
    let plan: RemovalPreview
    @Environment(\.dismiss) private var dismiss
    @FocusState private var cancelFocused: Bool

    var body: some View {
        let ordinary = plan.conversations.filter { !$0.bool("remove") }
        let implementations = plan.conversations.filter { $0.bool("remove") }
        if plan.changed { Text("Risks changed. Nothing was deleted. Review the new impact.").foregroundStyle(Color.slop) }
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                if manager.offer != nil { Text("The conversation was deleted. Cancel to keep its worktrees.") }
                Text("\(plan.targets.count) \(plan.targets.count == 1 ? "worktree" : "worktrees") · \(manager.space(plan.targets.map(\.id))) on disk. Git branches will be kept.")
                ForEach(plan.targets) { tree in
                    checkoutLabel(tree, manager: manager)
                    Divider()
                }
                if plan.targets.contains(where: { $0.row.bool("dirty") }) {
                    Text("Staged, unstaged and untracked changes will be permanently lost.").bold().foregroundStyle(Color.slop)
                }
                if !ordinary.isEmpty {
                    Toggle("Delete sessions on those worktrees", isOn: Binding(get: { plan.deleteSessions }, set: { manager.preview?.deleteSessions = $0 }))
                        .toggleStyle(.checkbox).disabled(plan.confirmingLoss)
                    if plan.deleteSessions { Text("Permanently delete these conversations and their histories:").bold().foregroundStyle(Color.slop) }
                    else {
                        Text("Move these conversations to Primary and keep their history:").bold()
                        Text("\(plan.primary.branch) · \(plan.primary.id)").foregroundStyle(.secondary)
                    }
                    conversations(ordinary)
                } else { Text("No conversations will move.").foregroundStyle(.secondary) }
                if !implementations.isEmpty {
                    Text("Conversations with active Implement or review cannot move. These conversations and their histories will be permanently deleted:")
                        .bold().foregroundStyle(Color.slop)
                    conversations(implementations)
                }
                if plan.conversations.contains(where: { $0.bool("running") }) {
                    Text("Running tasks in affected conversations will stop.").foregroundStyle(Color.slop)
                }
            }.frame(maxWidth: .infinity, alignment: .leading).textSelection(.enabled)
        }.id(plan.confirmingLoss).disabled(manager.busy)
        HStack(spacing: 12) {
            Button("Cancel", role: .cancel) {
                if manager.offer != nil || manager.busy { dismiss() }
                else { manager.preview = nil }
            }.keyboardShortcut(.cancelAction).focused($cancelFocused)
            Spacer()
            let action = plan.confirmingLoss ? "Confirm Permanent Deletion" : plan.needsLossConsent ? "Review Permanent Loss…" : "Delete Worktrees"
            Text(action).foregroundStyle(Color.slop)
            TrashButton(title: action) {
                manager.run { try await manager.confirm() }
            }.disabled(manager.busy || !manager.slop)
        }.onChange(of: plan.confirmingLoss, initial: true) { cancelFocused = true }
    }

    private func conversations(_ rows: [WireValue]) -> some View {
        ForEach(rows.indices, id: \.self) { index in
            let row = rows[index]
            HStack(spacing: 12) {
                Text(row.string("title").isEmpty ? row.string("id") : row.string("title")).foregroundStyle(Color.seaGlass)
                if row.bool("current") { Text("Current").foregroundStyle(.orange) }
            }
        }
    }
}
