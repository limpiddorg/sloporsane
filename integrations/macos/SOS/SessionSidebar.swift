import SwiftUI

struct SessionSidebar: View {
    let catalog: SessionCatalog
    let flows: FlowCatalog
    let commands: ReaderActions
    @Binding var focusSearch: Bool
    @Binding var selection: String?
    let review: (WorktreeOffer) -> Void
    let openWindow: (String) -> Void
    @State private var search = ""
    @FocusState private var searching: Bool
    @State private var unread = false
    @State private var tags = Set<String>()
    @State private var selecting = false
    @State private var selected = Set<String>()
    @State private var batch: Task<Void, Never>?
    @State private var batchError: String?
    @State private var addTags = false
    @State private var deleteSelection = false
    @State private var editing: SessionSummary?
    @State private var editingTags = false
    @State private var value = ""
    @State private var removing: SessionSummary?
    @State private var preview: SessionSummary?

    private var filtered: Bool { unread || !tags.isEmpty || !search.isEmpty }
    private var tagChoices: [String] { Set(catalog.snapshot.sessions.flatMap { $0.tags ?? [] }).sorted() }

    var body: some View {
        let sessions = catalog.matching(search, unreadOnly: unread, tags: tags)
        VStack(spacing: 0) {
            VStack(spacing: 8) {
                HStack(spacing: 8) {
                    Wordmark(width: 52)
                    Spacer()
                    if !catalog.ready && catalog.failure == nil { ProgressView().controlSize(.small) }
                    Button("Commands", systemImage: "command") { commands.perform(.palette) }
                        .help("Commands (⌘K)")
                    Button("Refresh", systemImage: "arrow.clockwise", action: catalog.refresh)
                        .help("Refresh conversations (⌘R)")
                }.labelStyle(ActionIcon()).buttonStyle(.borderless)
                if selecting { selectionTools } else { shortcuts }
                filters
                if !tags.isEmpty {
                    Button { tags.removeAll() } label: {
                        HStack {
                            Text(tags.sorted().map { "#" + $0 }.joined(separator: " ")).lineLimit(1)
                            Spacer(minLength: 4)
                            Image(systemName: "xmark.circle.fill")
                        }
                    }.buttonStyle(.borderless).help("Clear tag filter").disabled(batch != nil)
                }
                if let error = batchError ?? catalog.failure {
                    HStack(alignment: .top) {
                        PanelMessage(message: error, color: .slop).font(.callout)
                        if batchError != nil {
                            Button("Dismiss", systemImage: "xmark") { batchError = nil }
                                .buttonStyle(.borderless).labelStyle(.iconOnly).help("Dismiss")
                        }
                    }
                }
                if let offer = catalog.nextOffer, batch == nil {
                    VStack(alignment: .leading, spacing: 8) {
                        Text("Conversation deleted. Review its \(offer.paths.count) worktree(s)?")
                        HStack {
                            Button("Keep") { catalog.dismissOffer(offer) }
                            Button("Review…") { review(offer) }
                        }
                    }.padding(12).background(.quaternary, in: RoundedRectangle(cornerRadius: 10))
                }
            }.padding(.horizontal, 12).padding(.vertical, 8)
            List(selection: Binding(get: { selecting ? nil : selection }, set: { if !selecting, let id = $0 { selection = id } })) {
                rows("Pinned", sessions.filter { $0.pinned == true })
                rows("Conversations", sessions.filter { $0.pinned != true })
            }
            .listStyle(.sidebar)
            .disabled(!catalog.ready || batch != nil)
            .searchable(text: $search, placement: .sidebar, prompt: "Search conversations")
            .searchFocused($searching)
            .onChange(of: focusSearch, initial: true) { _, requested in
                if requested { searching = true; focusSearch = false }
            }
            .overlay {
                if catalog.ready && sessions.isEmpty {
                    VStack(spacing: 12) {
                        Text("<o))><").font(.system(.title3, design: .monospaced)).accessibilityHidden(true)
                        Text(filtered ? "No matching conversations" : "No conversations yet")
                        if filtered { Button("Clear Filters", action: resetFilters) }
                    }.foregroundStyle(.secondary).multilineTextAlignment(.center).padding(12)
                }
            }
        }
        .background(alignment: .bottom) { ASCIIWater().frame(height: 64).opacity(0.14) }
        .onChange(of: sessions.map(\.id)) { _, visible in
            if selecting, batch == nil { selected.formIntersection(visible) }
        }
        .onChange(of: catalog.snapshot.version) { _, _ in
            guard catalog.ready, batch == nil else { return }
            if !tags.isEmpty { tags.formIntersection(tagChoices) }
        }
        .sheet(item: $preview) { session in
            SessionPreview(session: session, catalog: catalog) { selection = session.id }
        }
        .alert(editingTags ? "Edit tags" : "Rename conversation", isPresented: shown($editing), presenting: editing) { session in
            TextField(editingTags ? "Space-separated tags" : "Name", text: $value)
            Button("Save") {
                guard let current = catalog.snapshot.sessions.first(where: { $0.id == session.id }),
                      editingTags ? current.tags == session.tags : current.title == session.title else {
                    batchError = "This conversation changed elsewhere. Reopen the editor to review the latest values."
                    return
                }
                if editingTags { catalog.setTags(session.id, text: value) }
                else { catalog.rename(session.id, title: value) }
            }.disabled(!catalog.editable(session.id) || (!editingTags && value.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty))
            Button("Cancel", role: .cancel) {}
        }
        .alert("Delete conversation?", isPresented: shown($removing), presenting: removing) { session in
            Button("Cancel", role: .cancel) {}
            Button("Delete", role: .destructive) { catalog.deleteConfirmed(session.id) }
                .disabled(!catalog.canDelete(session.id))
        } message: { session in
            Text("Delete “\(session.label)” and linked implementation histories? Forks, worktrees and files will remain.")
        }
        .alert("Add tags to \(selected.count) selected", isPresented: $addTags) {
            TextField("Space-separated tags", text: $value)
            Button("Apply") { apply(.addTags(SessionCatalog.tags(value))) }
                .disabled(selected.isEmpty || SessionCatalog.tags(value).isEmpty)
            Button("Cancel", role: .cancel) {}
        } message: { Text("Existing tags will be kept.") }
        .alert("Delete \(selected.count) selected?", isPresented: $deleteSelection) {
            Button("Cancel", role: .cancel) {}
            Button("Delete", role: .destructive) { apply(.delete) }
                .disabled(selected.isEmpty || !selected.allSatisfy(catalog.canDelete))
        } message: {
            let names = sessions.filter { selected.contains($0.id) }.prefix(4).map(\.label).joined(separator: "\n")
            Text(verbatim: names + (selected.count > 4 ? "\nAnd \(selected.count - 4) more" : "") + "\n\nThis also deletes their implementation histories. Forks, worktrees and files will remain.")
        }
    }

    private var shortcuts: some View {
        HStack(spacing: 8) {
            Button { commands.perform(.newChat) } label: {
                Label("New Chat", systemImage: "square.and.pencil").frame(maxWidth: .infinity, alignment: .leading)
            }.disabled(!commands.available.contains(.newChat)).help("New chat (⇧⌘N)")
            if commands.available.contains(.temporary) {
                Button("New Temporary Chat", systemImage: "clock") { commands.perform(.temporary) }
                    .labelStyle(.iconOnly).help("New temporary chat")
            }
        }.controlSize(.large)
    }

    private var filters: some View {
        HStack(spacing: 8) {
            if !selecting && commands.available.contains(.flows) {
                Button { commands.perform(.flows) } label: {
                    HStack(spacing: 6) {
                        Label("Flows and Jobs", systemImage: "point.3.connected.trianglepath.dotted")
                        if flows.ready && flows.jobs.contains(where: \.unread) {
                            Signal(.unread).foregroundStyle(Color.seaGlass).accessibilityLabel("Unread jobs")
                        }
                    }
                }.help("Flows and Jobs (⇧⌘F)")
            }
            Spacer(minLength: 0)
            Toggle("Unread only", systemImage: unread ? "envelope.badge.fill" : "envelope.badge", isOn: $unread)
                .toggleStyle(.button).labelStyle(.iconOnly).help("Show unread only")
            Menu {
                if !selecting {
                    Button("Select", systemImage: "checklist") { selecting = true }
                        .disabled(!catalog.ready || catalog.snapshot.sessions.isEmpty)
                }
                if catalog.capabilities.contains("session_tags") {
                    Menu("Filter by tag", systemImage: "tag") {
                        ForEach(tagChoices, id: \.self) { tag in
                            Toggle(tag, isOn: membership(tag, in: $tags))
                        }
                    }.disabled(tagChoices.isEmpty)
                }
                Button("Clear Filters", action: resetFilters).disabled(!filtered)
            } label: {
                Label("Conversation actions", systemImage: "ellipsis.circle")
            }.menuIndicator(.hidden).fixedSize().labelStyle(.iconOnly).help("Conversation actions")
        }.buttonStyle(.borderless).lineLimit(1)
        .disabled(batch != nil)
    }

    private var selectionTools: some View {
        HStack(spacing: 8) {
            Text("\(selected.count) selected").monospacedDigit().font(.callout)
            Spacer(minLength: 0)
            if batch != nil {
                ProgressView().controlSize(.small)
            } else {
                if catalog.capabilities.contains("session_tags") {
                    Button("Add Tags", systemImage: "tag") { value = ""; addTags = true }
                        .disabled(selected.isEmpty || !selected.allSatisfy(catalog.editable)).help("Add tags to selection")
                }
                let deletable = !selected.isEmpty && selected.allSatisfy(catalog.canDelete)
                TrashButton(title: "Delete selected conversations") { deleteSelection = true }
                    .disabled(!deletable).help(deletable ? "Delete selected conversations" : "Select only closed, idle conversations to delete")
                Button("Cancel selection", systemImage: "xmark") {
                    selected.removeAll(); selecting = false; batchError = nil
                }.help("Cancel selection")
            }
        }.buttonStyle(.borderless).labelStyle(ActionIcon())
    }

    private func apply(_ edit: SessionCatalog.BatchEdit) {
        guard batch == nil, let connection = catalog.cleanupPeer else { return }
        let ids = catalog.matching(search, unreadOnly: unread, tags: tags).map(\.id).filter(selected.contains)
        guard !ids.isEmpty, ids.count == selected.count else { return }
        batchError = nil
        batch = Task {
            defer {
                batch = nil
                if catalog.cleanupPeer === connection {
                    selected.formIntersection(catalog.matching(search, unreadOnly: unread, tags: tags).map(\.id))
                    tags.formIntersection(tagChoices)
                }
            }
            do {
                for id in ids {
                    try Task.checkCancellation()
                    try await catalog.apply(edit, to: id, on: connection)
                    selected.remove(id)
                }
                selecting = false
            } catch {
                if !Task.isCancelled { batchError = "\(selected.count) unconfirmed. \(error.localizedDescription)" }
                if catalog.cleanupPeer === connection { catalog.refresh() }
            }
        }
    }

    private func resetFilters() { search = ""; unread = false; tags.removeAll() }

    private func membership(_ id: String, in values: Binding<Set<String>>) -> Binding<Bool> {
        Binding(get: { values.wrappedValue.contains(id) }, set: { enabled in
            if enabled { values.wrappedValue.insert(id) } else { values.wrappedValue.remove(id) }
        })
    }

    private func shown(_ item: Binding<SessionSummary?>) -> Binding<Bool> {
        Binding(get: { item.wrappedValue != nil }, set: { if !$0 { item.wrappedValue = nil } })
    }

    @ViewBuilder private func rows(_ title: String, _ items: [SessionSummary]) -> some View {
        if !items.isEmpty {
            Section(title) {
                ForEach(items) { item in
                    let activity = catalog.snapshot.activity[item.id]
                    let exclusive = activity?.openedBy != nil && selection != item.id && !catalog.capabilities.contains("shared_sessions")
                    if selecting {
                        Toggle(item.label, isOn: membership(item.id, in: $selected)).toggleStyle(.checkbox)
                            .disabled(!selected.contains(item.id) && !catalog.editable(item.id)).lineLimit(1).padding(.vertical, 6)
                    } else {
                        HStack(spacing: 4) {
                            SessionRow(item: item, activity: activity, attention: catalog.snapshot.attention[item.id],
                                       date: catalog.snapshot.sampledAt, current: selection == item.id)
                            Menu { actions(item) } label: {
                                Label("More actions: \(item.label)", systemImage: "ellipsis")
                            }.menuStyle(.borderlessButton).menuIndicator(.hidden).labelStyle(ActionIcon()).fixedSize()
                                .help("More actions")
                        }.tag(item.id).contextMenu { actions(item) }.disabled(exclusive)
                    }
                }
            }
        }
    }

    @ViewBuilder private func actions(_ item: SessionSummary) -> some View {
        Button("Preview Last Request", systemImage: "eye") { preview = item }
        Button("Open in New Window", systemImage: "macwindow.badge.plus") { openWindow(item.id) }
        if selection == item.id { Button("Close Conversation") { selection = nil } }
        Divider()
        if catalog.capabilities.contains("session_pins") {
            Button(item.pinned == true ? "Unpin" : "Pin", systemImage: item.pinned == true ? "pin.slash" : "pin") {
                catalog.setPinned(item.id, pinned: item.pinned != true)
            }.disabled(!catalog.editable(item.id))
        }
        Button("Rename…", systemImage: "pencil") {
            value = item.title; editingTags = false; editing = item
        }.disabled(!catalog.editable(item.id))
        if catalog.capabilities.contains("session_tags") {
            Button("Edit Tags…", systemImage: "tag") {
                value = (item.tags ?? []).joined(separator: " "); editingTags = true; editing = item
            }.disabled(!catalog.editable(item.id))
        }
        Divider()
        Button("Delete…", systemImage: "trash", role: .destructive) { removing = item }
            .disabled(!catalog.canDelete(item.id))
    }
}

private struct SessionRow: View {
    let item: SessionSummary
    let activity: SessionActivity?
    let attention: SessionAttention?
    let date: Date
    let current: Bool

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack(spacing: 6) {
                if item.ephemeral == true { Image(systemName: "clock").accessibilityLabel("Temporary chat") }
                Text(item.label).font(.custom("DM Sans", size: 14).weight(.medium))
                Spacer(minLength: 0)
                if item.pinned == true { Image(systemName: "pin.fill").font(.caption).foregroundStyle(.secondary) }
            }
            Text(item.workspace).truncationMode(.middle).foregroundStyle(.secondary).font(.caption)
            if let tags = item.tags, !tags.isEmpty { Text(tags.map { "#" + $0 }.joined(separator: " ")).font(.caption).foregroundStyle(.secondary) }
            HStack(spacing: 6) {
                if let status = MenuEvent.decision(activity?.waitingFor) {
                    Signal(.waiting).foregroundStyle(Color.seaGlass); Text(status)
                } else if let step = attention?.reviewStep, step >= 0, step < Int.max {
                    Text("Review step \(step + 1)").foregroundStyle(Color.sane)
                } else if activity?.working == true {
                    Buoy(size: 14); Text("Working")
                    if let agents = attention?.agents, agents > 0 { Text("· \(agents) agents") }
                } else if !current, let opened = activity?.openedBy { Text("Open in \(opened)") }
                else if item.unseenCompletion == true && !current {
                    Signal(.unread).foregroundStyle(Color.seaGlass); Text("Unread reply")
                } else if item.ephemeral == true, !current, let ms = activity?.expiresInMs, ms > 0 {
                    Text("Expires in")
                    Text(timerInterval: date...date.addingTimeInterval(Double(ms) / 1000), countsDown: true)
                        .monospacedDigit().frame(width: 46)
                }
            }.font(.caption).foregroundStyle(.secondary)
        }.lineLimit(1).padding(.vertical, 4).frame(maxWidth: .infinity, alignment: .leading)
            .contentShape(Rectangle()).help("\(item.label)\n\(item.workspace)")
    }
}

private struct SessionPreview: View {
    let session: SessionSummary
    let catalog: SessionCatalog
    let resume: () -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var request: String?
    @State private var error: String?

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            PanelTitle("Last user request")
            VStack(alignment: .leading, spacing: 4) {
                Text(session.label).font(.headline).lineLimit(2)
                Text(session.workspace).foregroundStyle(.secondary).lineLimit(1).truncationMode(.middle)
                Text(Date(timeIntervalSince1970: Double(session.lastSent) / 1000), format: .dateTime).font(.caption)
            }
            ScrollView {
                if let request { Text(verbatim: request.isEmpty ? "No user request yet" : request).textSelection(.enabled) }
                else if let error { Text(verbatim: error).foregroundStyle(Color.slop) }
                else { ProgressView() }
            }.frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading).padding(12)
                .background(Color.readingSurface, in: RoundedRectangle(cornerRadius: 12))
            HStack {
                Spacer()
                Button("Cancel", role: .cancel) { dismiss() }.keyboardShortcut(.cancelAction)
                Button("Resume") { dismiss(); resume() }.keyboardShortcut(.defaultAction)
                    .disabled(!catalog.ready || !catalog.snapshot.sessions.contains { $0.id == session.id })
            }
        }.padding(24).frame(width: 520, height: 360)
            .task(id: session.id) {
                do { request = try await catalog.preview(session.id) }
                catch { if !Task.isCancelled { self.error = error.localizedDescription } }
            }
    }
}
