import SwiftUI

struct ConversationView: View {
    let reader: SessionReader
    let actions: ReaderActions
    let retry: () -> Void
    @State private var compactHeight = false
    @State private var draftingFor: DecisionID?

    private var compactDecision: DecisionID? {
        guard compactHeight, let id = reader.decision?.id, id.type != "bash_prompt.requested" else { return nil }
        return id
    }

    var body: some View {
        VStack(spacing: 0) {
            if let error = reader.failure {
                HStack(spacing: 12) {
                    PanelMessage(message: error, color: .slop)
                    Button("Retry", action: retry)
                }.padding(12)
            }
            if reader.showImplementation {
                SaneWorkspace(reader: reader)
            } else if let page = reader.page {
                navigation(page.bounds)
                Divider()
                MessageWindow(reader: reader, page: page)
                    .disabled(!reader.ready)
                Divider()
                if reader.ready && reader.live.executing {
                    if let decision = reader.decision {
                        if compactDecision == nil || draftingFor != decision.id {
                            DecisionCard(reader: reader, item: decision).id(decision.id)
                        }
                    } else {
                        ActivityStatus(activity: reader.live.activity)
                    }
                }
                if reader.live.question?.string("type") != "bash_prompt.requested", compactDecision == nil || draftingFor == compactDecision {
                    if reader.flowSession {
                        FlowComposer(reader: reader)
                    } else if reader.returnedFromPlanning {
                        HStack(spacing: 12) {
                            Text("Sending a message will archive the unaccepted plan.").foregroundStyle(.secondary)
                            Button("Back to plan") { reader.selectImplementation() }.disabled(!reader.canSwitchImplementation)
                        }.padding(.horizontal, 24).padding(.top, 12)
                        composer
                    } else if reader.discussionLocked || !(page.session.active_implementation_id ?? "").isEmpty {
                        Text("Finish the current implementation before writing in Discussion.").foregroundStyle(.secondary).padding()
                    } else {
                        composer
                    }
                }
            } else if reader.composing && reader.ready {
                WalkthroughButton(reader: reader).frame(maxWidth: .infinity, alignment: .trailing)
                    .padding(.horizontal, 16).padding(.top, 8)
                ViewThatFits(in: .vertical) {
                    VStack(spacing: 16) {
                        Wordmark(width: 96)
                        Text(reader.temporary ? "Temporary chat" : "New chat").heroTitle(24)
                        if reader.temporary { TemporaryNotice() }
                    }.multilineTextAlignment(.center).fixedSize(horizontal: false, vertical: true)
                    if reader.temporary { ScrollView { TemporaryNotice() } } else { Color.clear }
                }.frame(maxWidth: .infinity, maxHeight: .infinity)
                composer
            } else if reader.failure == nil {
                ProgressView("Restoring conversation…").frame(maxWidth: .infinity, maxHeight: .infinity)
            }
        }.frame(maxWidth: .infinity, maxHeight: .infinity)
            .onGeometryChange(for: Bool.self) { $0.size.height < 620 } action: { compactHeight = $0 }
            .onChange(of: compactDecision) { draftingFor = nil }
            .background {
                Color.readingSurface
                if reader.page == nil { SiteSky().opacity(0.46) }
            }
            .disabled(reader.branches.reading != nil)
            .accessibilityHidden(reader.branches.reading != nil)
            .overlay {
                if reader.branches.reading != nil { AgentTranscript(reader: reader) }
            }
            .sheet(item: Binding(get: { reader.preview }, set: { reader.preview = $0 })) { selection in
                NavigationReview(reader: reader, selection: selection)
            }
    }

    private var composer: some View {
        TurnComposer(reader: reader, position: reader.position, commands: actions, compactHeight: compactHeight)
    }

    private func navigation(_ bounds: HistoryBounds) -> some View {
        HStack(spacing: 8) {
            Button("Older Messages", systemImage: "chevron.up") { actions.perform(.older) }
                .disabled(!actions.available.contains(.older)).help("Older messages (⌘[)")
            Button("Newer Messages", systemImage: "chevron.down") { actions.perform(.newer) }
                .disabled(!actions.available.contains(.newer)).help("Newer messages (⌘])")
            if let start = bounds.start, let end = bounds.end, let total = bounds.total, total > 0 {
                Text("\(start + 1)–\(end) of \(total)").foregroundStyle(.secondary).monospacedDigit().lineLimit(1)
                    .layoutPriority(-1).help("Messages \(start + 1) through \(end) of \(total)")
            }
            if reader.request != nil { ProgressView().controlSize(.small) }
            Spacer()
            if reader.ready {
                if let id = compactDecision {
                    let drafting = draftingFor == id
                    let label = reader.flowSession ? "Job" : "Draft"
                    Button(drafting ? "Decision" : label, systemImage: drafting ? "hand.raised" : reader.flowSession ? "list.bullet" : "square.and.pencil") {
                        draftingFor = drafting ? nil : id
                    }.labelStyle(.titleAndIcon).fixedSize()
                        .help(drafting ? "Return to the pending decision" : reader.flowSession ? "Show job controls" : "Edit your draft without answering the pending request")
                } else if !reader.flowSession { WalkthroughButton(reader: reader) }
                if compactDecision == nil && (reader.live.permission != nil || reader.live.question != nil) {
                    Signal(.waiting).foregroundStyle(Color.seaGlass)
                        .accessibilityElement().accessibilityLabel("Waiting for a decision").help("Waiting for a decision")
                }
                if reader.hasUpdates || !reader.position.following {
                    Button("Jump to Latest", systemImage: "arrow.down.to.line") { actions.perform(.latest) }
                        .disabled(!actions.available.contains(.latest)).help("Jump to latest (⌥⌘↓)")
                }
            }
        }
        .labelStyle(.iconOnly).padding(.horizontal, 16).padding(.vertical, 8)
    }

}

private struct MessageWindow: View {
    let reader: SessionReader
    let page: HistoryPage
    @State private var anchor: String?
    @State private var userScrolling = false
    @State private var bottom = true
    private let end = "end-of-page"

    var body: some View {
        ScrollViewReader { proxy in
            ScrollView {
                // The daemon bounds pages to 20 messages. Measure their actual heights
                // before jumping past a tall message to the last reply or a BTW.
                VStack(alignment: .leading, spacing: 16) {
                    if reader.temporary && !page.bounds.hasOlder { TemporaryNotice() }
                    ForEach(page.records, id: \.identity) { record in
                        row(record).padding(.top, record.role == "user" && record.identity != page.records.first?.identity ? 24 : 0)
                            .id(record.identity)
                        if page.records.last(where: { $0.id == record.id })?.identity == record.identity {
                            if record.role == "assistant", !reader.flowSession {
                                ObjectiveDrawer(reader: reader, record: record)
                                SlopExplanation(reader: reader, record: record)
                            }
                            ForEach(reader.branches.threads.filter { $0.header.string("anchor") == record.id }) { thread in
                                AsidePanel(reader: reader, thread: thread).id("aside:\(thread.id)")
                            }
                            ForEach(reader.branches.drawers(after: record.id, records: page.records)) { drawer in
                                AgentGroup(reader: reader, drawer: drawer)
                            }
                        }
                    }
                    if reader.ready && !page.bounds.hasNewer && reader.live.output.bytes > 0 {
                        VStack(alignment: .leading, spacing: 10) {
                            Text("Responding…").font(.caption).foregroundStyle(.secondary)
                            ForEach(reader.live.output.parts.keys.sorted(), id: \.self) { part in
                                Text(verbatim: reader.live.output.parts[part] ?? "")
                                    .font(.custom("DM Sans", size: 16)).lineSpacing(5).textSelection(.enabled)
                            }
                        }
                    }
                    Color.clear.frame(height: 1).id(end).accessibilityHidden(true)
                }
                .scrollTargetLayout()
                .frame(maxWidth: 800, alignment: .leading)
                .padding(.horizontal, 24).padding(.vertical, 20)
                .frame(maxWidth: .infinity)
            }
            .scrollPosition(id: $anchor, anchor: .top)
            .onScrollGeometryChange(for: Bool.self) { geometry in
                geometry.visibleRect.maxY >= geometry.contentSize.height - 24
            } action: { _, atBottom in
                bottom = atBottom
                if userScrolling { savePosition() }
            }
            .onScrollPhaseChange { _, phase in
                if phase == .interacting || phase == .decelerating { userScrolling = true }
                if phase == .idle && userScrolling { savePosition(); userScrolling = false }
            }
            .onChange(of: anchor) { _, _ in if userScrolling { savePosition() } }
            .onChange(of: reader.live.output.bytes) { _, _ in
                if reader.position.following && !userScrolling && !page.bounds.hasNewer { proxy.scrollTo(end, anchor: .bottom) }
            }
            .onChange(of: reader.revision, initial: true) { _, _ in
                if let thread = reader.branches.scrollThread {
                    reader.branches.scrollThread = nil
                    proxy.scrollTo("aside:\(thread)", anchor: .top)
                } else if reader.position.following { proxy.scrollTo(end, anchor: .bottom) }
                else if let id = reader.position.anchor { proxy.scrollTo(id, anchor: .top) }
            }
            .overlay {
                if page.records.isEmpty && reader.live.output.bytes == 0 {
                    VStack(spacing: 14) { Wordmark(); Text("No messages yet").foregroundStyle(.secondary) }
                }
            }
        }
    }

    private func savePosition() {
        reader.position.following = bottom && !page.bounds.hasNewer
        guard let index = page.records.firstIndex(where: { $0.identity == anchor }) else { return }
        reader.position.anchor = anchor
        reader.position.offset = page.bounds.start.map { $0 + index }
    }

    @ViewBuilder private func row(_ record: HistoryRecord) -> some View {
        if record.recap == true {
            GroupBox("Conversation Recap") { Text(verbatim: record.text).textSelection(.enabled).padding(8) }
        } else if record.compaction != nil {
            DisclosureGroup { Text(verbatim: record.text).textSelection(.enabled) } label: {
                Text("Compaction").foregroundStyle(.red)
            }
        } else if let outcome = record.turn_outcome {
            Text(outcome["error"]?.text ?? outcome["status"]?.text ?? "Turn interrupted")
                .foregroundStyle(.secondary).textSelection(.enabled)
        } else if record.showsActivity {
            if reader.flowSession && page.records.last(where: \.showsActivity)?.identity == record.identity {
                FlowResumeAction(reader: reader)
            }
            ActivityGroup(reader: reader, record: record).id("\(record.identity):\(reader.activityRevision)")
        } else if record.role == "user" {
            VStack(alignment: .leading, spacing: 8) {
                HStack(spacing: 8) {
                    Text(record.metadata?["mode"]?.text.map { "You · \($0.capitalized)" } ?? "You")
                        .font(.custom("DM Sans", size: 13).bold()).foregroundStyle(.secondary)
                    Spacer(minLength: 4)
                    messageActions(record)
                    if !record.id.hasPrefix("steer_"), reader.discussion {
                        Button("Undo Through Here…", systemImage: "arrow.uturn.backward") { reader.review(.undo, anchor: record.id) }
                            .help("Undo this turn and all later turns…").disabled(!reader.canChangeHistory)
                        Button("Fork…", systemImage: "arrow.triangle.branch") { reader.review(.fork, anchor: record.id) }
                            .help("Fork through this turn…").disabled(!reader.canChangeHistory)
                    }
                }.labelStyle(ActionIcon()).buttonStyle(.borderless)
                Text(record.displayText).font(.custom("DM Sans", size: 16)).lineSpacing(5).textSelection(.enabled)
                ForEach(Array((record.images ?? []).enumerated()), id: \.offset) { _, image in
                    let name = image.string("name")
                    Label("\(name.isEmpty ? "Attached image" : name) · \(image.string("mime"))", systemImage: "photo")
                        .foregroundStyle(.secondary).lineLimit(2).truncationMode(.middle).help(name)
                }
            }
            .padding(16).frame(maxWidth: .infinity, alignment: .leading)
            .background(Color.seaGlass.opacity(0.075), in: RoundedRectangle(cornerRadius: 12))
        } else if record.role == "assistant" {
            VStack(alignment: .leading, spacing: 16) {
                ForEach(record.blocks.indices, id: \.self) { i in
                    switch record.blocks[i] {
                    case let .prose(text, level):
                        if level == 1 || level == 2 {
                            Text(text).heroTitle(level == 1 ? 22 : 20)
                        } else {
                            Text(text).font(.custom("DM Sans", size: level == 0 ? 16 : level == 3 ? 18 : 17))
                                .fontWeight(level > 0 ? .bold : .regular).lineSpacing(5)
                                .accessibilityAddTraits(level > 0 ? .isHeader : [])
                        }
                    case let .code(text, language):
                        CodeBlock(text: text, language: language)
                    case let .table(table):
                        MessageTableView(table: table)
                    }
                }
                HStack(spacing: 8) {
                    messageActions(record)
                    Spacer()
                    if !reader.flowSession {
                        Text(verbatim: record.footer).font(.caption).foregroundStyle(.secondary).monospacedDigit()
                            .lineLimit(2).truncationMode(.middle).help(record.footer)
                    }
                }.labelStyle(ActionIcon()).buttonStyle(.borderless)
            }.textSelection(.enabled)
        }
    }

    @ViewBuilder private func messageActions(_ record: HistoryRecord) -> some View {
        if !record.text.isEmpty { CopyText(text: record.text, label: "Copy message") }
        if reader.discussion && !record.text.isEmpty {
            Button("Quote", systemImage: "text.quote") { reader.position.quote(record.text) }
                .help("Quote in draft")
        }
    }
}

private extension HistoryRecord {
    var displayText: AttributedString {
        var result = AttributedString(text)
        var start = result.startIndex
        for name in metadata?["invoked_skills"]?.strings ?? [] {
            let rest = result.characters[start...].drop(while: \.isWhitespace)
            let token = rest.prefix { !$0.isWhitespace }
            guard String(token) == "/" + name else { break }
            result[token.startIndex..<token.endIndex].foregroundColor = .teal
            start = token.endIndex
        }
        return result
    }
}

private struct CopyText: View {
    let text: String
    let label: String
    @State private var copied = false

    var body: some View {
        Button(copied ? "Copied" : label, systemImage: copied ? "checkmark" : "doc.on.doc") {
            NSPasteboard.general.clearContents()
            copied = NSPasteboard.general.setString(text, forType: .string)
        }.help(copied ? "Copied" : label).labelStyle(ActionIcon()).buttonStyle(.borderless)
            .task(id: copied) {
                if copied { try? await Task.sleep(for: .seconds(1.5)); copied = false }
            }
    }
}

struct CodeBlock: View {
    let text: String
    var language = ""
    var body: some View {
        VStack(spacing: 8) {
            HStack {
                Text(verbatim: language).font(.caption).foregroundStyle(.secondary).lineLimit(1)
                Spacer()
                CopyText(text: text, label: "Copy code")
            }
            ScrollView(.horizontal) {
                Text(verbatim: text).font(.system(size: 13, design: .monospaced)).lineSpacing(4).textSelection(.enabled)
            }
        }.padding(12).background(Color.primary.opacity(0.045), in: RoundedRectangle(cornerRadius: 10))
    }
}

struct ActivityGroup: View {
    let reader: SessionReader
    let record: HistoryRecord
    @State private var expanded = false

    var body: some View {
        DisclosureGroup(isExpanded: $expanded) {
            if let items = record.activities {
                let refusals = items.filter { $0.refusal != nil }
                LazyVStack(alignment: .leading, spacing: 8) {
                    if !refusals.isEmpty {
                        Text("Refused tools").font(.headline).foregroundStyle(Color.slop)
                        VStack(alignment: .leading, spacing: 8) {
                            ForEach(refusals) { item in
                                ActivityDetail(reader: reader, group: record.id, item: item, refusal: true)
                            }
                        }
                        Divider().padding(.vertical, 4)
                        Text("History").font(.headline)
                    }
                    ForEach(items) { item in
                        if item.toolName == "read" {
                            Text(item.title).help(item.result?["output"]?.text ?? item.title)
                        } else {
                            ActivityDetail(reader: reader, group: record.id, item: item)
                        }
                    }
                }.padding(.leading, 16).padding(.top, 8)
            } else if reader.request?.groupId == record.id {
                ProgressView().controlSize(.small)
            } else {
                Button("Load Activity") { reader.expand(record.id) }.disabled(!reader.canNavigate)
            }
        } label: {
            HStack(spacing: 8) {
                let count = record.count ?? record.activities?.count
                Text(count.map { "Activity · \($0)" } ?? "Activity").font(.custom("DM Sans", size: 14).weight(.medium))
                if record.kinds?.contains("refused") == true {
                    Image(systemName: "exclamationmark.square.fill").foregroundStyle(Color.slop).accessibilityLabel("Refused tools")
                }
                if !reader.flowSession { Text(record.statistics).font(.caption).monospacedDigit() }
            }.foregroundStyle(.secondary)
        }.onChange(of: expanded) { _, open in if open { reader.expand(record.id) } }
    }
}

private struct ActivityDetail: View {
    let reader: SessionReader
    let group: String
    let item: ActivityItem
    var refusal = false
    @State private var expanded = false

    private var approved: Bool { reader.isApproved(reader.detail(group, index: item.id) ?? item) }

    var body: some View {
        DisclosureGroup(isExpanded: $expanded) {
            if let detail = reader.detail(group, index: item.id) {
                VStack(alignment: .leading, spacing: 8) {
                    if let text = detail.text { Text(verbatim: text).textSelection(.enabled) }
                    if let arguments = detail.formattedArguments {
                        CodeBlock(text: LiveDecision.preview(arguments, multiline: true), language: "Arguments")
                    }
                    if refusal {
                        approval(detail)
                    } else if let output = detail.result?["output"]?.text, !output.isEmpty {
                        CodeBlock(text: output, language: "Output")
                    }
                }.frame(maxWidth: .infinity, alignment: .leading).padding(.vertical, 8)
            } else if reader.request?.groupId == group && reader.request?.activityIndex == item.id {
                ProgressView().controlSize(.small)
            } else {
                Button("Load Details", action: load).disabled(!reader.canNavigate)
            }
        } label: {
            if refusal {
                Text(verbatim: item.refusalLabel + (approved ? " -> Manually approved" : ""))
                    .foregroundStyle(approved ? Color.sane : Color.slop)
            } else {
                HStack {
                    Text(item.title).lineLimit(2).truncationMode(.middle).help(item.title)
                    if item.kind == "tool" {
                        Text(item.status).font(.caption).foregroundStyle(item.result?.bool("isError") == true ? Color.slop : .secondary)
                    }
                }
            }
        }.onChange(of: expanded) { _, open in if open { load() } }
    }

    private func load() { reader.expand(group, index: item.id) }

    @ViewBuilder private func approval(_ detail: ActivityItem) -> some View {
        if let action = detail.approvalTarget,
           detail.refusalID == item.refusalID, detail.formattedArguments != nil {
            Text(verbatim: "Tool: \(LiveDecision.preview(action.string("tool")))\nWorking directory: \(LiveDecision.preview(action.string("working_directory")))\nPermission workspace: \(LiveDecision.preview(action.string("workspace")))")
                .textSelection(.enabled).font(.callout)
            if reader.discussion {
                Text("Approval allows this exact action on future messages until revoked. It does not run the tool now.")
                    .font(.callout).foregroundStyle(.secondary)
                Button(approved ? "Revoke approval" : "Approve") {
                    reader.setApproval(!approved, group: group, item: detail)
                }.disabled(reader.updatingApproval)
            }
        } else {
            Text("This refusal has no saved authorization target.").foregroundStyle(.secondary)
        }
    }
}

struct ConversationInspector: View {
    let reader: SessionReader

    var body: some View {
        if reader.ready, let page = reader.page {
            Form {
                Section("Conversation") {
                    Text(page.session.workspace).textSelection(.enabled)
                    if let model = reader.turn.info["model"]?.text ?? page.session.model { LabeledContent("Model", value: model) }
                    if let level = reader.turn.info["reasoning"]?.text, !level.isEmpty {
                        LabeledContent("Reasoning", value: level.capitalized)
                    }
                    if let mode = page.session.mode { LabeledContent("Mode", value: mode.capitalized) }
                    if let used = reader.turn.info["last_turn_used_context"]?.integer, used >= 0,
                       let total = reader.turn.info["total_context"]?.integer, total > 0 {
                        VStack(alignment: .leading, spacing: 4) {
                            ProgressView("Context", value: min(1, Double(used) / Double(total)))
                            Text("\(used) / \(total) tokens").foregroundStyle(.secondary).monospacedDigit().font(.caption)
                        }
                    }
                    if page.session.ephemeral == true { Text("Temporary conversation") }
                }
                Section("Current state") {
                    Text(reader.live.executing ? "Working" : "Idle")
                    if reader.live.permission != nil { Text("Permission requested") }
                    if reader.live.question != nil { Text("Answer requested") }
                    if let text = reader.live.queued?["text"]?.text {
                        LabeledContent("Pending", value: text).textSelection(.enabled)
                    }
                    if let implementation = reader.live.implementation {
                        LabeledContent("Implementation", value: implementation["status"]?.text ?? "Attached")
                    } else if let id = page.session.active_implementation_id ?? page.session.discussion_id {
                        LabeledContent("Linked history", value: id).textSelection(.enabled)
                    }
                }
            }.formStyle(.grouped)
        } else { Text("Restoring conversation…").foregroundStyle(.secondary) }
    }
}
