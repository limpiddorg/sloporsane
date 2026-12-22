import SwiftUI
import UniformTypeIdentifiers

struct WalkthroughButton: View {
    let reader: SessionReader

    var body: some View {
        @Bindable var state = reader.walkthroughs
        Button("Walkthrough", systemImage: "book") { state.presented = true }
            .help("Create or open a walkthrough of this repository")
            .disabled(!reader.canChangeHistory || state.busy)
            .sheet(isPresented: $state.presented) {
                WalkthroughSheet(reader: reader, state: state)
                    .labelStyle(.titleAndIcon).controlSize(.regular)
                    .onAppear { state.load(reader) }
            }
    }
}

private struct WalkthroughSheet: View {
    let reader: SessionReader
    let state: WalkthroughState
    @State private var query = ""
    @State private var submittedQuery = ""
    @State private var saving = false
    @FocusState private var searching: Bool
    @Environment(\.dismiss) private var dismiss
    private var disabled: Bool { state.busy || !reader.canChangeHistory }

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            HStack(spacing: 8) {
                if let document = state.document { toolbar(document) }
                else {
                    PanelTitle("Walkthrough").fixedSize()
                    if let repo = state.listing {
                        let label = "\(repo.repository) · \(repo.branch.isEmpty ? "Detached HEAD" : repo.branch)"
                        Text(verbatim: label).lineLimit(1).truncationMode(.middle).foregroundStyle(.secondary).help(label)
                    }
                    Spacer(minLength: 0)
                    Button("Reload", systemImage: "arrow.clockwise") { state.load(reader) }.disabled(disabled)
                        .labelStyle(.iconOnly).help("Reload repository and saved versions")
                }
                Button("Close") { dismiss() }.keyboardShortcut(.cancelAction)
            }
            Divider()
            if let error = state.error {
                ScrollView { Text(verbatim: error).frame(maxWidth: .infinity, alignment: .leading).textSelection(.enabled) }
                    .frame(maxHeight: 72).foregroundStyle(Color.slop)
            }
            if let document = state.document {
                WalkthroughReader(document: document).id(document.revision)
            } else if let listing = state.listing {
                Group {
                    if let field = state.endpoint { history(field, listing) }
                    else if let selection = state.selection { preview(selection) }
                    else { choices(listing) }
                }.disabled(disabled)
            } else { Spacer(minLength: 0) }
            if saving { ProgressView("Saving HTML…").controlSize(.small) }
            else if state.busy { ProgressView(state.generating ? "Generating walkthrough…" : "Loading…").controlSize(.small) }
            else if !reader.canChangeHistory { Text("Open an idle discussion to use Walkthrough.").foregroundStyle(.secondary) }
        }
        .font(.custom("DM Sans", size: 14)).padding(24)
        .frame(minWidth: 560, idealWidth: 840, minHeight: 440, idealHeight: 608)
        .onChange(of: reader.generation) { dismiss() }
        .onChange(of: reader.page?.session.workspace) { dismiss() }
    }

    @ViewBuilder private func scopes(_ repo: WalkthroughListing) -> some View {
        if !repo.updates.isEmpty {
            Menu("Update walkthrough", systemImage: "arrow.clockwise") {
                ForEach(repo.updates, id: \.self) { entry in
                    Button("\(entry.label) · \(entry.range) · \(WalkthroughRevision.date(entry.created))") {
                        state.select(.update(entry), in: reader)
                    }
                }
            }.fixedSize().help("Extend a saved range on this branch")
        }
        Button("Commit range", systemImage: "arrow.triangle.branch") {
            state.select(.range, in: reader)
        }.disabled(repo.start == nil)
        Button("Uncommitted changes", systemImage: "pencil") { state.select(.snapshot, in: reader) }.disabled(repo.tip == nil)
    }

    @ViewBuilder private func choices(_ repo: WalkthroughListing) -> some View {
        ViewThatFits(in: .horizontal) {
            HStack(spacing: 8) { scopes(repo) }
            VStack(alignment: .leading, spacing: 8) { scopes(repo) }
        }
        if repo.tip == nil { Text("No commits yet.").foregroundStyle(.secondary) }
        else if repo.start == nil { Text("No earlier commit. Choose uncommitted changes or open a saved version.").foregroundStyle(.secondary) }
        HStack(spacing: 8) {
            Text("Saved walkthroughs").font(.custom("DM Sans", size: 16).bold()).accessibilityAddTraits(.isHeader)
            Spacer()
            if !repo.entries.isEmpty { Text("Newest first").foregroundStyle(.secondary) }
        }
        if repo.entries.isEmpty {
            Text("No saved walkthroughs yet.").foregroundStyle(.secondary)
            Spacer(minLength: 0)
        } else {
            List(repo.entries, id: \.self) { revision in
                Button { state.open(revision, in: reader) } label: {
                    HStack(spacing: 12) {
                        Image(systemName: revision.scope == "snapshot" ? "pencil" : revision.version > 1 ? "arrow.clockwise" : "arrow.triangle.branch")
                            .foregroundStyle(Color.seaGlass).frame(width: 16).accessibilityHidden(true)
                        VStack(alignment: .leading, spacing: 8) {
                            Text(revision.label).fontWeight(.medium)
                            Text(revision.range).font(.system(.callout, design: .monospaced)).foregroundStyle(.secondary)
                                .help("\(revision.base) → \(revision.scope == "snapshot" ? "Local edits" : revision.head)")
                        }
                        Spacer()
                        Text(WalkthroughRevision.date(revision.created)).font(.custom("DM Sans", size: 13)).foregroundStyle(.secondary)
                        Image(systemName: "chevron.right").foregroundStyle(.secondary).accessibilityHidden(true)
                    }.padding(.vertical, 8).contentShape(Rectangle())
                }.buttonStyle(.plain)
            }.listStyle(.inset)
        }
    }

    @ViewBuilder private func preview(_ selection: WalkthroughRange) -> some View {
        HStack(spacing: 12) {
            Button("Back", systemImage: "chevron.left") { state.load(reader) }
            Text(selection.snapshot ? "Uncommitted changes" : selection.previous == nil ? "Commit range" : "Update walkthrough")
                .font(.custom("DM Sans", size: 16).bold()).accessibilityAddTraits(.isHeader)
            Spacer()
            Button("Refresh preview", systemImage: "arrow.clockwise") { state.refresh(reader) }
        }
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                VStack(alignment: .leading, spacing: 12) {
                    if selection.snapshot {
                        Text("Local edits since this commit form an independent snapshot that cannot be updated.")
                        commitLabel(selection.end)
                    } else {
                        if let previous = selection.previous {
                            Text("\(previous.label) · \(previous.range)").fontWeight(.medium)
                            Text("Only the extension is counted below. The starting commit stays the same.").foregroundStyle(.secondary)
                        } else if let start = selection.start {
                            Text("Includes only committed changes after the starting commit, through the end commit.").foregroundStyle(.secondary)
                            endpoint(.start, start, "Start after")
                        }
                        endpoint(.end, selection.end, selection.previous == nil ? "End at" : "New end commit")
                    }
                    if let graph = state.graph, let branch = state.listing?.branch {
                        Divider()
                        WalkthroughTimeline(graph: graph, branch: branch, snapshot: selection.snapshot) { point, field in
                            state.choose(point, for: field, in: reader)
                        }
                    }
                }.padding(16).background(Color.readingSurface, in: RoundedRectangle(cornerRadius: 12))
                if let preview = state.preview { context(preview) }
            }.frame(maxWidth: .infinity, alignment: .leading)
        }
        if state.preview?.canGenerate == true {
            Divider()
            HStack(spacing: 16) {
                Text("The selected provider will receive changes and matching private context. No tools will run.")
                    .font(.custom("DM Sans", size: 13)).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
                Spacer(minLength: 0)
                Button(selection.previous == nil ? "Generate" : "Update") { state.generate(reader) }
                    .buttonStyle(.borderedProminent).tint(Color.sane).fixedSize()
            }
        }
    }

    @ViewBuilder private func context(_ preview: WalkthroughPreview) -> some View {
        let sources = preview.conversations.sorted { $0.date > $1.date }
        let activities = sources.reduce(0.0) { $0 + Double($1.activities) }
        Text("New commits: \(preview.commits) · Files: \(preview.files) · Matched activities: \(activities.formatted())")
            .fontWeight(.medium).monospacedDigit()
        if !preview.canGenerate { Text("No new changes.").foregroundStyle(.secondary) }
        if !sources.isEmpty {
            Text("Conversations used for this walkthrough").bold().accessibilityAddTraits(.isHeader)
            LazyVStack(alignment: .leading, spacing: 8) {
                ForEach(sources.indices, id: \.self) { i in
                    let source = sources[i]
                    HStack(spacing: 12) {
                        Text(verbatim: source.title.isEmpty ? "Untitled conversation" : source.title).lineLimit(1)
                            .help(source.title).foregroundStyle(Color.seaGlass)
                        Spacer(minLength: 0)
                        Text(WalkthroughRevision.date(source.date)).foregroundStyle(.secondary).fixedSize()
                        Text("Activities: \(source.activities)").monospacedDigit().fixedSize()
                    }
                    if i < sources.count - 1 { Divider() }
                }
            }.font(.custom("DM Sans", size: 13))
        }
    }

    private func endpoint(_ field: WalkthroughState.Endpoint, _ commit: WalkthroughCommit, _ label: String) -> some View {
        HStack(spacing: 12) {
            Text(label).frame(width: 112, alignment: .leading)
            Button {
                query = ""
                submittedQuery = ""
                state.history(field, in: reader)
            } label: {
                HStack(spacing: 8) { commitLabel(commit); Image(systemName: "chevron.down").accessibilityHidden(true) }
                    .padding(.vertical, 8)
            }
            .help("Choose commit: \(commit.subject)")
        }
    }

    private func commitLabel(_ commit: WalkthroughCommit) -> some View {
        HStack(spacing: 8) {
            Text(verbatim: String(commit.hash.prefix(7))).monospaced().fixedSize().help(commit.hash).foregroundStyle(Color.seaGlass)
            Text(verbatim: commit.subject).lineLimit(1).help(commit.subject)
            Spacer(minLength: 0)
            Text(verbatim: commit.date).foregroundStyle(.secondary).fixedSize()
        }.contentShape(Rectangle())
    }

    @ViewBuilder private func history(_ field: WalkthroughState.Endpoint, _ repo: WalkthroughListing) -> some View {
        HStack(spacing: 12) {
            Button("Back", systemImage: "chevron.left") { state.endSearch() }
            Text(field == .start ? "Start after" : "End at").bold()
        }
        HStack(spacing: 8) {
            TextField("Search messages or paste a commit hash", text: $query)
                .focused($searching).onSubmit { search(field) }
                .onChange(of: disabled, initial: true) { _, busy in if !busy { searching = true } }
            Button("Search", systemImage: "magnifyingglass") { search(field) }
        }
        let choices = state.commits.filter { field == .end || $0.hash != repo.tip?.hash }
        if choices.isEmpty && !state.busy && state.error == nil { Text("No matching commits.").foregroundStyle(.secondary) }
        List {
            ForEach(choices, id: \.hash) { commit in
                Button { state.choose(commit, in: reader) } label: { commitLabel(commit).padding(.vertical, 8) }
                    .buttonStyle(.plain)
            }
            if state.more {
                Button("Load older commits") { state.history(field, in: reader, older: true) }.disabled(query != submittedQuery)
            }
        }.listStyle(.inset).id(submittedQuery)
    }

    private func search(_ field: WalkthroughState.Endpoint) {
        guard !disabled else { return }
        submittedQuery = query
        state.history(field, in: reader, query: query)
    }

    @ViewBuilder private func toolbar(_ document: WalkthroughDocument) -> some View {
        Button("Versions", systemImage: "chevron.left") { state.load(reader) }.disabled(disabled || saving).fixedSize()
        VStack(alignment: .leading, spacing: 0) {
            let label = "#\(document.id) v\(document.version) · \(document.revision.range)"
            Text(verbatim: label).lineLimit(1).truncationMode(.middle).help(label)
            Text(WalkthroughRevision.date(document.revision.created)).font(.custom("DM Sans", size: 12)).foregroundStyle(.secondary)
        }
        Spacer(minLength: 0)
        ForEach([Int64(-1), 1], id: \.self) { distance in
            if let entry = state.listing?.entries.first(where: { $0.id == document.id && $0.version == document.version &+ distance }) {
                let label = distance < 0 ? "Previous version" : "Next version"
                Button(label, systemImage: distance < 0 ? "arrow.left" : "arrow.right") { state.open(entry, in: reader) }
                    .labelStyle(.iconOnly).help("\(label) · \(entry.range)").disabled(disabled || saving)
            }
        }
        Button("Download HTML", systemImage: "arrow.down.doc") { save(document) }.disabled(saving || state.busy).fixedSize()
            .help("Save this version and its full diff for offline reading")
    }

    private func save(_ document: WalkthroughDocument) {
        let panel = NSSavePanel()
        panel.allowedContentTypes = [.html]
        panel.nameFieldStringValue = document.filename
        guard panel.runModal() == .OK, let url = panel.url else { return }
        saving = true
        state.error = nil
        Task {
            defer { saving = false }
            do { try await Task.detached { try document.save(to: url) }.value }
            catch { state.error = error.localizedDescription }
        }
    }
}

private struct WalkthroughTimeline: View {
    let graph: WalkthroughGraph
    let branch: String
    let snapshot: Bool
    let choose: (WalkthroughGraph.Point, WalkthroughState.Endpoint) -> Void

    var body: some View {
        VStack(spacing: 12) {
            HStack(spacing: 12) {
                Label(branch.isEmpty ? "Detached HEAD" : branch, systemImage: "arrow.triangle.branch")
                    .fontWeight(.semibold).foregroundStyle(Color.seaGlass).help(branch)
                if !graph.target.isEmpty, let first = graph.points.first {
                    let split = "Split from \(graph.target) at \(first.commit.hash.prefix(7))"
                    Text(verbatim: split).foregroundStyle(.secondary).help(split)
                }
            }.lineLimit(1).truncationMode(.middle)
            HStack(alignment: .top, spacing: 0) {
                ForEach(graph.points.indices, id: \.self) { i in
                    let point = graph.points[i]
                    let commit = point.commit
                    let label = caption(i)
                    VStack(spacing: 8) {
                        Text(label).foregroundStyle(i == graph.start ? Color.primary : ink(i)).lineLimit(1)
                        marker(i, gap: point.gap)
                        if point.canStart || point.canEnd {
                            Menu {
                                if point.canStart {
                                    Button("Start after this commit, end at HEAD") { choose(point, .start) }
                                }
                                if point.canEnd { Button("End at this commit") { choose(point, .end) } }
                            } label: { hash(commit) }
                            .menuStyle(.borderlessButton).fixedSize()
                            .accessibilityLabel("Choose endpoint: \(label), \(String(commit.hash.prefix(7)))")
                        } else { hash(commit) }
                    }.frame(maxWidth: .infinity)
                        .help("\(commit.hash) · \(commit.date)\n\(commit.subject)")
                }
                if snapshot {
                    VStack(spacing: 8) {
                        Text("Local edits").lineLimit(1)
                        marker(graph.points.count, gap: 0)
                    }.frame(maxWidth: .infinity).foregroundStyle(Color.seaGlass)
                }
            }
        }.font(.custom("DM Sans", size: 12)).controlSize(.small)
    }

    private func hash(_ commit: WalkthroughCommit) -> some View {
        Text(verbatim: String(commit.hash.prefix(7))).font(.system(size: 12, design: .monospaced)).fixedSize()
    }

    private func caption(_ i: Int) -> String {
        let head = i == graph.points.count - 1
        if i == graph.start {
            if snapshot { return "HEAD" }
            if i == graph.end { return head ? "Start / HEAD" : "Start / end" }
            return "Start after"
        }
        if i == graph.previous { return "Last saved" }
        if i == graph.end { return head ? "End · HEAD" : "End" }
        if head { return "HEAD" }
        if i == 0 && !graph.target.isEmpty { return "Split" }
        if i < graph.start || i > graph.end { return "Excluded" }
        return i < (graph.previous ?? graph.start) ? "Covered" : "Included"
    }

    private func ink(_ index: Int) -> Color {
        if snapshot && index == graph.points.count { return .seaGlass }
        if index <= graph.start || index > graph.end { return .secondary }
        return index <= (graph.previous ?? graph.start) ? .sane : .seaGlass
    }

    private func marker(_ i: Int, gap: Int) -> some View {
        let local = i == graph.points.count
        let last = i == graph.points.count - (snapshot ? 0 : 1)
        let symbol = local ? "square" : i == graph.previous ? "diamond.fill" : i == graph.start ? "circle" : "circle.fill"
        return HStack(spacing: 0) {
            Rectangle().fill(i == 0 ? Color.clear : ink(i)).frame(height: 2)
            Image(systemName: symbol).foregroundStyle(i == graph.start ? Color.primary : ink(i)).accessibilityHidden(true)
            Rectangle().fill(last ? Color.clear : ink(i + 1)).frame(height: 2)
        }.frame(height: 16)
            .overlay(alignment: .leading) {
                if gap > 0 {
                    Text("+\(gap)").monospacedDigit().lineLimit(1).minimumScaleFactor(0.7)
                        .foregroundStyle(ink(i)).background(Color.readingSurface)
                        .alignmentGuide(.leading) { $0.width / 2 }
                        .accessibilityLabel("\(gap) hidden commits").help("\(gap) commits between these points")
                }
            }
    }
}
