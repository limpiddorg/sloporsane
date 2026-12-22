import SwiftUI

struct SaneWorkspace: View {
    let reader: SessionReader
    private var info: WireValue { reader.turn.info }
    private var discussion: Bool { reader.sane.readingDiscussion }

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: 12) {
                Buoy(size: 19)
                Picker("Conversation view", selection: Binding(get: { discussion }, set: { preview in
                    if preview { reader.selectDiscussion() } else { reader.selectImplementation() }
                })) {
                    Text("Discussion").tag(true)
                    Text("Implement").tag(false)
                }.pickerStyle(.segmented).labelsHidden().fixedSize()
                    .disabled(!reader.canNavigate || reader.sane.loading)
                Spacer()
                if reader.request?.switchesImplementation == true {
                    ProgressView("Switching views…").controlSize(.small)
                } else if reader.implementationArchive {
                    status("Read-only archive", icon: "lock").foregroundStyle(.secondary)
                } else if discussion && reader.decision != nil {
                    status("Decision needed in Implement", icon: "hand.raised").foregroundStyle(Color.seaGlass)
                }
            }.padding(.horizontal, 16).padding(.vertical, 12).background(.bar)
            Divider()
            if discussion {
                preview
            } else {
                if let failure = reader.turn.failure {
                    Text(verbatim: failure).foregroundStyle(Color.slop).textSelection(.enabled).padding(12)
                }
                if let retry = reader.turn.retry { Text(retry).foregroundStyle(.secondary).padding(8) }
                workspace
                if let item = reader.decision { DecisionCard(reader: reader, item: item).id(item.id) }
            }
        }.frame(maxWidth: .infinity, maxHeight: .infinity).disabled(!reader.ready)
    }

    private func status(_ text: String, icon: String) -> some View {
        ViewThatFits(in: .horizontal) {
            Label(text, systemImage: icon).fixedSize()
            Label(text, systemImage: icon).labelStyle(.iconOnly).help(text)
        }
    }

    @ViewBuilder private var workspace: some View {
        if let current = reader.live.implementation {
            SaneConstruction(reader: reader, run: SaneRun(value: current))
        } else if reader.sane.loading {
            ProgressView("Loading implementation…").frame(maxWidth: .infinity, maxHeight: .infinity)
        } else if info.bool("implementation_execution") {
            Button("Reload implementation") { reader.performSane(.state) }.frame(maxWidth: .infinity, maxHeight: .infinity)
        } else if info.bool("auto_plan_pending") || reader.sane.retryAuto != nil {
            ScrollView { automaticPlan }
        } else if let page = reader.page {
            SanePlanning(reader: reader, page: page)
        }
    }

    private var automaticPlan: some View {
        VStack(alignment: .leading, spacing: 16) {
            let generating = reader.live.executing || info.bool("auto_plan_running") || reader.sane.busy
            HStack(spacing: 8) {
                Text("Implementation plan").heroTitle()
                if generating { ProgressView().controlSize(.small) }
            }
            if generating {
                Text("Preparing the implementation plan. Construction starts when the plan is finalized.")
                if reader.live.executing { ActivityStatus(activity: reader.live.activity) }
                if !reader.implementationArchive {
                    Button("Cancel") { reader.cancelExecution() }
                        .disabled(reader.turn.cancelling != nil || !reader.live.executing)
                }
            } else {
                if !info.string("auto_plan_error").isEmpty {
                    Text(verbatim: info.string("auto_plan_error")).foregroundStyle(Color.slop).textSelection(.enabled)
                }
                if !reader.implementationArchive {
                    let pace = SanePace(rawValue: info.string("auto_plan_pace")) ?? reader.sane.retryAuto ?? reader.sane.pace
                    HStack(spacing: 12) {
                        Button("Retry auto plan", systemImage: "arrow.clockwise") { reader.performSane(.auto(pace)) }
                            .buttonStyle(.borderedProminent).tint(Color.sane).disabled(!reader.canSwitchImplementation)
                        Text(pace.label).foregroundStyle(.secondary)
                    }
                }
            }
        }.padding(24).frame(maxWidth: .infinity, alignment: .topLeading)
    }

    @ViewBuilder private var preview: some View {
        if let snapshot = reader.sane.preview {
            SaneTranscript(reader: reader, page: snapshot, preview: true)
        } else if reader.request != nil {
            ProgressView("Loading Discussion…").frame(maxWidth: .infinity, maxHeight: .infinity)
        } else {
            Button("Reload Discussion") { reader.navigateDiscussion("latest") }.frame(maxWidth: .infinity, maxHeight: .infinity)
        }
        Divider()
        if reader.planning {
            Button("Return to Discussion") { reader.selectDiscussion() }
                .disabled(!reader.canSwitchImplementation || reader.turn.info.bool("auto_plan_running"))
                .help("Return to editable Discussion when planning stops").padding(16)
        } else {
            Label("Finish the current implementation before writing in Discussion.", systemImage: "lock")
                .foregroundStyle(.secondary).padding(16).frame(maxWidth: .infinity, alignment: .leading)
        }
    }
}

struct SaneCommandSuggestions: View {
    let catalog: ComposerCommands
    @Binding var draft: String
    let focus: () -> Void

    var body: some View {
        let text = draft
        if let options = catalog.completion(text, selection: NSRange(location: text.utf16.count, length: 0)) {
            ScrollView(.horizontal) {
                HStack {
                    ForEach(options.options) { command in
                        Button {
                            guard draft == text else { return }
                            draft = (text as NSString).replacingCharacters(in: options.range, with: "/" + command.name + " ")
                            focus()
                        } label: {
                            HStack(spacing: 4) {
                                Text(verbatim: "/" + command.name)
                                if !command.hint.isEmpty { Text(verbatim: command.hint).foregroundStyle(.secondary) }
                                if command.skill != nil { Text("Skill").bold().foregroundStyle(.teal) }
                            }
                        }.help(command.help)
                    }
                }
            }.fixedSize(horizontal: false, vertical: true)
        }
    }
}

private struct SanePlanning: View {
    let reader: SessionReader
    let page: HistoryPage
    @State private var showPlan = true
    @FocusedValue(\.readerActions) private var commands
    @FocusState private var editing: Bool
    private var catalog: ComposerCommands { .implementation(info: reader.turn.info, planning: true, actions: commands) }
    private var plan: WireValue? { reader.turn.info["implementation_plan"] }
    private var draft: Binding<String> {
        let position = reader.position, key = page.session.id
        return Binding(get: { position.planningDrafts[key] ?? "" }, set: { position.planningDrafts[key] = $0 })
    }
    private var idle: Bool { !reader.sane.busy && !reader.turn.busy && !reader.live.executing && reader.request?.switchesImplementation != true }

    var body: some View {
        GeometryReader { area in
            if area.size.width >= 600 {
                HSplitView {
                    chat.frame(minWidth: 280, idealWidth: area.size.width * 0.48)
                    planPane(compact: false).frame(minWidth: 280)
                        .overlay(alignment: .leading) { Rectangle().fill(Color.sane).frame(width: 2) }
                }
            } else {
                VStack(spacing: 0) {
                    Picker("Planning view", selection: $showPlan) {
                        Text("Plan chat").tag(false)
                        Text("Implementation plan").tag(true)
                    }.pickerStyle(.segmented).labelsHidden().padding(12)
                    if showPlan { planPane(compact: true) } else { chat }
                }
            }
        }
    }

    private var chat: some View {
        VStack(alignment: .leading, spacing: 0) {
            SaneTranscript(reader: reader, page: page, preview: false)
            if reader.live.executing { ActivityStatus(activity: reader.live.activity) }
            else if let summary = reader.turn.summary { ProgressView(summary).controlSize(.small).padding(12) }
            if !reader.implementationArchive {
                Divider()
                SaneCommandSuggestions(catalog: catalog, draft: draft) { editing = true }.padding(.horizontal, 12)
                HStack(alignment: .bottom, spacing: 8) {
                    TextField("Discuss the implementation plan", text: draft, axis: .vertical)
                        .lineLimit(1...5).textFieldStyle(.roundedBorder).focused($editing).onSubmit(send)
                    if reader.live.executing || reader.turn.summary != nil {
                        cancel
                    } else {
                        Button("Sane", systemImage: "arrow.up", action: send)
                            .buttonStyle(.borderedProminent).tint(Color.sane).keyboardShortcut(.return, modifiers: .command)
                            .disabled(!idle || draft.wrappedValue.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                            .help("Send a message about this plan (⌘Return)")
                    }
                }.controlSize(.large).padding(12)
            }
        }
    }

    private var cancel: some View {
        Button("Cancel", systemImage: "stop.fill") { reader.cancelExecution() }.disabled(reader.turn.cancelling != nil)
    }

    private func planPane(compact: Bool) -> some View {
        VStack(spacing: 0) {
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    Text("Implementation plan").heroTitle()
                    if let plan { SaneDocument(text: plan.saneMessageText) }
                    else if idle { Text("No finalized plan yet.").foregroundStyle(.secondary) }
                }.padding(16).frame(maxWidth: .infinity, alignment: .leading)
            }
            if !reader.implementationArchive {
                Divider()
                VStack(spacing: 8) {
                    if reader.live.executing {
                        HStack(spacing: 12) {
                            ProgressView("Planning…").controlSize(.small)
                            if compact { cancel }
                        }
                    } else if reader.turn.info.bool("implementation_plan_ready"), plan != nil {
                        Button("Implement", systemImage: "play.fill") { reader.performSane(.accept(reader.sane.pace)) }
                            .buttonStyle(.borderedProminent).tint(Color.sane).controlSize(.large).disabled(!idle)
                        Text(reader.sane.pace.label).foregroundStyle(.secondary)
                    } else {
                        Button("Request implementation plan") { reader.performSane(.plan) }.disabled(!idle)
                    }
                }.padding(12)
            }
        }
    }

    private func send() {
        let draft = self.draft, text = draft.wrappedValue
        guard idle, reader.planning, !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return }
        do {
            switch try catalog.parse(text) {
            case .message(let skills): reader.performSane(.chat(text, skills))
            case .local(let command, _):
                try catalog.performLocal(command, reader: reader, actions: commands)
                draft.wrappedValue = ""
            }
        } catch { reader.turn.failure = error.localizedDescription }
    }
}

private struct SaneTranscript: View {
    let reader: SessionReader
    let page: HistoryPage
    let preview: Bool
    @State private var anchor: String?
    @State private var scrolling = false
    @State private var bottom = false

    var body: some View {
        VStack(spacing: 0) {
            if page.bounds.hasOlder || page.bounds.hasNewer {
                HStack(spacing: 8) {
                    Button("Older messages", systemImage: "chevron.up") { reader.navigate("before") }.disabled(!page.bounds.hasOlder).help("Older messages")
                    Button("Newer messages", systemImage: "chevron.down") { reader.navigate("after") }.disabled(!page.bounds.hasNewer).help("Newer messages")
                    Spacer()
                    Button("Latest", systemImage: "arrow.down.to.line") { reader.navigate("latest") }.labelStyle(.titleAndIcon)
                }.labelStyle(.iconOnly).padding(12).disabled(!reader.canNavigate)
            }
            ScrollViewReader { proxy in
                ScrollView {
                    VStack(alignment: .leading, spacing: 16) {
                        ForEach(page.records, id: \.identity) { record in
                            row(record).id(record.identity)
                            if preview, page.records.last(where: { $0.id == record.id })?.identity == record.identity {
                                ObjectiveDrawer(reader: reader, record: record)
                            }
                        }
                        Color.clear.frame(height: 1).id("end")
                    }.scrollTargetLayout().frame(maxWidth: 800, alignment: .leading).padding(16).frame(maxWidth: .infinity)
                }
                .scrollPosition(id: $anchor, anchor: .top)
                .onScrollGeometryChange(for: Bool.self) { $0.visibleRect.maxY >= $0.contentSize.height - 4 } action: { _, value in bottom = value }
                .onScrollPhaseChange { _, phase in
                    if phase == .interacting || phase == .decelerating { scrolling = true }
                    if scrolling && phase == .idle {
                        scrolling = false
                        if preview, let index = page.records.firstIndex(where: { $0.identity == anchor }) {
                            reader.position.anchor = anchor
                            reader.position.offset = page.bounds.start.map { $0 + index }
                            reader.position.following = bottom && !page.bounds.hasNewer
                        }
                    }
                }
                .onChange(of: page.bounds.last, initial: true) { _, _ in
                    if preview, !reader.position.following, let id = reader.position.anchor { proxy.scrollTo(id, anchor: .top) }
                    else if !page.bounds.hasNewer { proxy.scrollTo("end", anchor: .bottom) }
                    else if let first = page.records.first { proxy.scrollTo(first.identity, anchor: .top) }
                }
            }
        }
    }

    @ViewBuilder private func row(_ record: HistoryRecord) -> some View {
        if record.showsActivity {
            ActivityGroup(reader: reader, record: record).id("\(record.identity):\(reader.activityRevision)")
        } else if let outcome = record.turn_outcome {
            Text(outcome["error"]?.text ?? outcome.string("status")).foregroundStyle(.secondary)
        } else if record.compaction != nil {
            DisclosureGroup("Compaction") { Text(verbatim: record.text).textSelection(.enabled) }.tint(.red)
        } else if record.role == "user" {
            Text(verbatim: record.text).textSelection(.enabled).padding(12).frame(maxWidth: .infinity, alignment: .leading)
                .background(.primary.opacity(0.055), in: RoundedRectangle(cornerRadius: 12))
        } else if record.role == "assistant", record.implementation_plan == nil {
            SaneDocument(text: record.text)
        }
    }
}
