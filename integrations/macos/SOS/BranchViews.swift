import SwiftUI

struct AgentGroup: View {
    let reader: SessionReader
    let drawer: AgentDrawer
    private var keys: Set<AgentKey> {
        Set(drawer.roots.map { AgentKey(turn: drawer.summary.turn, child: $0.string("id")) })
    }

    var body: some View {
        let count = drawer.roots.count
        DisclosureGroup(isExpanded: Binding(get: { !reader.branches.expandedRoots.isDisjoint(with: keys) }, set: { open in
            if open { reader.branches.expandedRoots.formUnion(keys) }
            else { reader.branches.expandedRoots.subtract(keys) }
        })) {
            VStack(alignment: .leading, spacing: 8) {
                ForEach(drawer.roots.indices, id: \.self) { i in
                    AgentRow(reader: reader, drawer: drawer, row: drawer.roots[i])
                }
            }.padding(.top, 8)
        } label: {
            AgentLabel(name: "Subsessions", row: drawer.group, summary: drawer.summary,
                       prefix: "\(count) \(count == 1 ? "subsession" : "subsessions") · ")
        }
        .onChange(of: keys, initial: true) { _, roots in
            // A child joining an open drawer must stay expanded when that drawer splits.
            if !reader.branches.expandedRoots.isDisjoint(with: roots) {
                reader.branches.expandedRoots.formUnion(roots)
            }
        }
    }
}

private struct AgentLabel: View {
    let name: String
    let row: WireValue
    let summary: AgentSummary
    var prefix = ""

    var body: some View {
        let running = row.bool("running")
        let count = row["messages"]?.integer ?? 0
        TimelineView(.animation(minimumInterval: 1, paused: !running)) { _ in
            let title = HStack(spacing: 8) {
                Text(verbatim: name).lineLimit(1).help(name)
                if running { ProgressView().controlSize(.small).accessibilityLabel("Running") }
            }
            let metrics = Text(verbatim: "\(prefix)\(summary.seconds(row))s · \(count) \(count == 1 ? "message" : "messages")")
                .monospacedDigit().foregroundStyle(.secondary)
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 8) { title; metrics }
                VStack(alignment: .leading, spacing: 0) { title; metrics }
            }
        }.font(.custom("DM Sans", size: 13))
    }
}

private struct AgentRow: View {
    let reader: SessionReader
    let drawer: AgentDrawer
    let row: WireValue
    var ancestors = Set<String>()

    var body: some View {
        let id = row.string("id")
        let name = row.string("name")
        let key = AgentKey(turn: drawer.summary.turn, child: id)
        let children = drawer.items.filter { $0.string("parentId") == id && !ancestors.contains($0.string("id")) }
        let open = reader.branches.expandedParents.contains(key)
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 8) {
                if !children.isEmpty {
                    Button {
                        if open { reader.branches.expandedParents.remove(key) } else { reader.branches.expandedParents.insert(key) }
                    } label: {
                        HStack(spacing: 8) {
                            Image(systemName: open ? "chevron.down" : "chevron.right").frame(width: 16).foregroundStyle(.secondary)
                            AgentLabel(name: name, row: row, summary: drawer.summary)
                        }.frame(minHeight: 24).contentShape(Rectangle())
                    }.buttonStyle(.plain).help(open ? "Collapse children of \(name)" : "Expand children of \(name)")
                        .accessibilityValue(open ? "Expanded" : "Collapsed")
                } else {
                    AgentLabel(name: name, row: row, summary: drawer.summary).padding(.leading, 24)
                }
                Spacer(minLength: 0)
                Button("Read") { reader.readAgent(key) }.controlSize(.small).fixedSize()
                    .accessibilityLabel("Read \(name)").help("Read the subsession without leaving this conversation")
            }
            if open {
                ForEach(children.indices, id: \.self) { i in
                    AgentRow(reader: reader, drawer: drawer, row: children[i], ancestors: ancestors.union([id]))
                        .padding(.leading, ancestors.count < 5 ? 16 : 0)
                }
            }
        }
    }
}

// A child transfer contains raw message parts, not the principal's Activity IDs.
// Bundle adjacent evidence locally so opening it never requests a parent detail.
enum AgentEntry {
    case message(parent: Bool, text: String)
    case activity([HistoryRecord.Part])
    case compaction(String)

    static func transcript(_ records: [HistoryRecord]) -> [Self] {
        var entries: [Self] = []
        var pending: [HistoryRecord.Part] = []
        func flush() {
            if !pending.isEmpty { entries.append(.activity(pending)); pending = [] }
        }
        for record in records {
            if record.compaction != nil {
                flush()
                entries.append(.compaction(record.text))
                continue
            }
            guard record.role != "system" else { continue }
            for part in record.content {
                switch part.type {
                case "text":
                    guard let text = part.text, !text.isEmpty, record.role == "user" || record.role == "assistant" else { continue }
                    flush()
                    entries.append(.message(parent: record.role == "user", text: text))
                case "reasoning" where !(part.text ?? "").isEmpty, "tool_call", "tool_result": pending.append(part)
                default: break
                }
            }
        }
        flush()
        return entries
    }
}

struct AgentTranscript: View {
    let reader: SessionReader
    @State private var following = true
    private var branches: ConversationBranches { reader.branches }

    var body: some View {
        let title = branches.active?.string("name") ?? "Subsession"
        let running = branches.active?.bool("running") == true
        let entries = AgentEntry.transcript(branches.transcript)
        VStack(spacing: 0) {
            HStack(spacing: 12) {
                Button("Back", systemImage: "chevron.left") { branches.back() }
                    .keyboardShortcut(.cancelAction).help("Return to the parent conversation (Esc)")
                Text(verbatim: title).font(.custom("DM Sans", size: 16).bold()).lineLimit(1).help(title)
                    .accessibilityAddTraits(.isHeader)
                Spacer(minLength: 0)
                Label("Read only", systemImage: "lock").foregroundStyle(.secondary).fixedSize()
            }.padding(16)
            Divider()
            ScrollViewReader { proxy in
                ScrollView {
                    LazyVStack(alignment: .leading, spacing: 16) {
                        ForEach(entries.indices, id: \.self) { i in entry(entries[i]) }
                        Color.clear.frame(height: 1).id("subsession-end").accessibilityHidden(true)
                    }.frame(maxWidth: 800, alignment: .leading).padding(24).frame(maxWidth: .infinity)
                }
                .onScrollGeometryChange(for: Bool.self) { geometry in
                    geometry.visibleRect.maxY >= geometry.contentSize.height - 24
                } action: { _, latest in following = latest }
                .onChange(of: branches.transcript.count) { _, _ in
                    if following { proxy.scrollTo("subsession-end", anchor: .bottom) }
                }
                .overlay(alignment: .bottomTrailing) {
                    if !following {
                        Button("Jump to Latest", systemImage: "arrow.down.to.line") { proxy.scrollTo("subsession-end", anchor: .bottom) }
                            .labelStyle(.iconOnly).help("Jump to the latest subsession message").padding(16)
                    }
                }
            }
            .overlay {
                if entries.isEmpty {
                    if let failure = reader.failure { Text(failure).foregroundStyle(Color.slop).textSelection(.enabled) }
                    else if branches.fetchedRevision == nil { ProgressView("Loading subsession…").controlSize(.small) }
                    else { Text("No messages yet.").foregroundStyle(.secondary) }
                }
            }
            if reader.live.permission != nil || reader.live.question != nil || running {
                HStack(spacing: 12) {
                    if reader.live.permission != nil || reader.live.question != nil {
                        Label("Return to the parent conversation to respond to a pending request.", systemImage: "hand.raised")
                            .foregroundStyle(Color.seaGlass)
                    }
                    Spacer(minLength: 0)
                    if running { ProgressView("Working").controlSize(.small).fixedSize() }
                }.padding(16)
            }
        }.font(.custom("DM Sans", size: 13)).background(Color.readingSurface)
    }

    @ViewBuilder private func entry(_ item: AgentEntry) -> some View {
        switch item {
        case .message(let parent, let text): BranchMessage(parent: parent ? "Parent" : nil, text: text)
        case .compaction(let text):
            DisclosureGroup("Compaction") { Text(verbatim: text).textSelection(.enabled) }.tint(Color.slop)
        case .activity(let parts):
            DisclosureGroup {
                LazyVStack(alignment: .leading, spacing: 8) {
                    ForEach(parts.indices, id: \.self) { i in childPart(parts[i]) }
                }.padding(.top, 8)
            } label: {
                Text("Activity · \(parts.count)").foregroundStyle(.secondary)
            }
        }
    }

    @ViewBuilder private func childPart(_ part: HistoryRecord.Part) -> some View {
        switch part.type {
        case "reasoning":
            DisclosureGroup("Reasoning") { Text(verbatim: part.text ?? "").textSelection(.enabled) }
        case "tool_call":
            let command = part.arguments?["mainCommand"]?.text ?? part.arguments?["pattern"]?.text ?? part.arguments?["filePath"]?.text
            let title = [part.toolName ?? "Tool call", command].compactMap { $0 }.joined(separator: " · ")
            DisclosureGroup {
                if let args = part.arguments, let data = try? JSONEncoder().encode(args) {
                    Text(verbatim: String(decoding: data, as: UTF8.self)).font(.body.monospaced()).textSelection(.enabled)
                }
            } label: { Text(verbatim: title).lineLimit(2).help(title) }
        case "tool_result":
            DisclosureGroup {
                Text(verbatim: part.output ?? "").font(.body.monospaced()).textSelection(.enabled)
            } label: {
                Text(part.isError == true ? "Failed" : "Tool result").foregroundStyle(part.isError == true ? Color.slop : .primary)
            }
        default: EmptyView()
        }
    }
}

private struct BranchMessage: View {
    let parent: String?
    let text: String

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(parent ?? "Assistant").font(.custom("DM Sans", size: 12).bold()).foregroundStyle(.secondary)
            if parent != nil {
                Text(verbatim: text).font(.custom("DM Sans", size: 15)).textSelection(.enabled)
            } else { SaneDocument(text: text) }
        }
        .padding(parent != nil ? 12 : 0).frame(maxWidth: .infinity, alignment: .leading)
        .background(Color.seaGlass.opacity(parent != nil ? 0.075 : 0), in: RoundedRectangle(cornerRadius: 12))
    }
}

struct AsidePanel: View {
    let reader: SessionReader
    let thread: SideThread

    var body: some View {
        DisclosureGroup(isExpanded: Binding(get: { reader.branches.expandedThread == thread.id }, set: { open in
            reader.branches.cancelReveal()
            reader.branches.expandedThread = open ? thread.id : nil
        })) {
            VStack(alignment: .leading, spacing: 12) {
                AsideMessages(reader: reader, thread: thread)
                AsideInput(reader: reader, branch: thread.id)
            }.padding(12)
        } label: {
            HStack(spacing: 8) {
                Text(verbatim: thread.id).fontWeight(.semibold).foregroundStyle(Color.seaGlass).fixedSize()
                if let question = thread.messages.first(where: { $0.role == "user" })?.text {
                    Text(verbatim: question).foregroundStyle(.secondary).lineLimit(1)
                }
                if thread.running { ProgressView().controlSize(.small).accessibilityLabel("Working on your side conversation") }
            }.font(.custom("DM Sans", size: 13))
        }.padding(.leading, thread.header.bool("standalone") ? 0 : 16)
    }
}

private struct AsideMessages: View {
    let reader: SessionReader
    let thread: SideThread

    var body: some View {
        ForEach(thread.messages.indices, id: \.self) { i in
            let record = thread.messages[i]
            if record.role == "user" || record.role == "assistant" {
                BranchMessage(parent: record.role == "user" ? "You" : nil, text: record.text)
            }
        }
        if !thread.header.string("error").isEmpty {
            Text(verbatim: thread.header.string("error")).foregroundStyle(Color.slop).textSelection(.enabled)
        } else if let retry = reader.branches.retries[thread.id] {
            Text(retry).foregroundStyle(Color.slop)
        } else if thread.running {
            ProgressView("Working on your side conversation…").controlSize(.small)
        } else if thread.header.string("status") == "interrupted" {
            Text("Side conversation interrupted.").foregroundStyle(.secondary)
        }
    }
}

struct AsideInput: View {
    let reader: SessionReader
    let branch: String
    @State private var selected = ""
    @FocusState private var focused: Bool

    var body: some View {
        let target = branch.isEmpty ? selected : branch
        let thread = reader.branches.threads.first { $0.id == target }
        let position = reader.position
        let input = Binding(get: { position.asides[target] ?? "" }, set: { position.asides[target] = $0 })
        let available = target.isEmpty ? reader.page?.records.isEmpty == false : thread?.running == false
        let sending = reader.branches.sending == target
        let blank = input.wrappedValue.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        VStack(alignment: .leading, spacing: 8) {
            if branch.isEmpty {
                HStack(spacing: 12) {
                    Picker("BTW", selection: $selected) {
                        Text("New side conversation").tag("")
                        ForEach(reader.branches.threads) { item in
                            Text(verbatim: "\(item.id) · \(item.header.string("status"))").tag(item.id)
                        }
                    }.frame(maxWidth: 280).disabled(reader.branches.sending != nil)
                    Spacer(minLength: 0)
                    Button("Cancel") { reader.branches.composing = false }.disabled(sending)
                }
                if let thread {
                    ScrollView {
                        LazyVStack(alignment: .leading, spacing: 12) { AsideMessages(reader: reader, thread: thread) }
                    }.defaultScrollAnchor(.bottom).frame(maxHeight: 160).id(thread.id)
                } else {
                    Text(available ? "Read-only side discussion. Replies stay out of the main conversation."
                         : "Send a message in Discussion before starting a side conversation.").foregroundStyle(.secondary)
                }
            }
            HStack(spacing: 8) {
                TextField("Ask a side question", text: input, axis: .vertical).lineLimit(1...4)
                    .focused($focused).disabled(sending || !reader.discussion)
                    .onAppear { if branch.isEmpty { focused = true } }
                    .onChange(of: selected) { focused = true }
                TimelineView(.animation(minimumInterval: 0.25, paused: reader.turn.secondsLeft() == 0)) { _ in
                    let wait = reader.turn.secondsLeft()
                    Button(sending ? "Sending…" : wait > 0 ? "Send in \(wait)s" : "Send BTW") { reader.sendAside(target) }
                        .buttonStyle(.borderedProminent).tint(Color.seaGlass)
                        .keyboardShortcut(focused ? KeyboardShortcut(.return, modifiers: .command) : nil)
                        .disabled(!available || !reader.canSendAside || blank)
                }
            }
        }.font(.custom("DM Sans", size: 13))
    }
}
