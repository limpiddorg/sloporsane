import SwiftUI

struct SaneReviewProposal: View {
    let reader: SessionReader
    let context: SaneReviewContext
    let locked: Bool
    @FocusState.Binding var accepting: Bool?
    @State private var confirming: (revision: Int, accept: Bool)?
    private var opensPlan: Bool { !context.plan.isEmpty && !context.planning && !context.preparing }
    private var title: String {
        if context.preparing { return "Retry accepting corrections" }
        if opensPlan { return "Discuss revised plan" }
        return context.planning ? "Accept revised plan" : "Accept corrections"
    }

    var body: some View {
        GroupBox("Proposed changes") {
            VStack(alignment: .leading, spacing: 12) {
                SaneDocument(text: context.run.value.string("proposed_rework"))
                if !context.plan.isEmpty { SaneDocument(text: context.plan) }
                ViewThatFits(in: .horizontal) {
                    HStack(spacing: 8) { actions }.fixedSize()
                    VStack(alignment: .leading, spacing: 8) { actions }
                }.disabled(locked)
                    .onChange(of: locked, initial: true) { _, value in if !value { accepting = true } }
                    .onMoveCommand { direction in
                        if direction == .left { accepting = true }
                        if direction == .right && !context.preparing { accepting = false }
                    }
            }.padding(8)
        }.alert(confirming?.accept == true ? "Accept these changes?" : "Decline this proposal?",
                isPresented: Binding(get: { confirming != nil }, set: { if !$0 { confirming = nil } }),
                presenting: confirming) { choice in
            Button("Cancel", role: .cancel) {}
            Button(choice.accept ? title : "Decline") {
                guard !locked, choice.revision == context.revision else { return }
                reader.reviewState.perform(choice.accept ? .accept : .decline, context: context, reader: reader)
            }
        } message: { choice in
            Text(choice.accept ? "Construction will resume in the isolated workspace with current permissions. This does not import changes."
                : "The current plan and results will be kept. Paused construction can resume without the proposed corrections.")
        }
    }

    @ViewBuilder private var actions: some View {
        Button(title) {
            if opensPlan { reader.reviewState.perform(.accept, context: context, reader: reader) }
            else { confirming = (context.revision, true) }
        }.focused($accepting, equals: true).buttonStyle(.borderedProminent).tint(Color.sane)
        Button("Decline") { confirming = (context.revision, false) }
            .focused($accepting, equals: false).disabled(context.preparing)
    }
}

struct SaneReviewChat: View {
    let reader: SessionReader
    let context: SaneReviewContext
    let file: SnapshotChange?
    let hunk: Int
    let chatLocked: Bool
    let navigate: (Int) -> Void
    let focusRequest: Int
    let focusProposal: (Bool) -> Void
    @FocusedValue(\.readerActions) private var commands
    @FocusState private var editing: Bool
    private var state: SaneReviewState { reader.reviewState }
    private var draft: Binding<String> {
        let key = context.draftKey
        return Binding(get: { state.drafts[key] ?? "" }, set: { state.drafts[key] = $0 })
    }
    private var catalog: ComposerCommands {
        .implementation(info: context.planning ? .null : reader.turn.info, planning: false, actions: commands)
    }

    var body: some View {
        let text = draft.wrappedValue
        VStack(alignment: .leading, spacing: 12) {
            if let thread = state.thread(context) { SaneReviewMessages(thread: thread) }
            if let file, !context.planning {
                let suffix = file.hunks > 0 ? " · Hunk \(hunk + 1)" : ""
                Text(verbatim: file.path + suffix).font(.callout).lineLimit(1).truncationMode(.middle).help(file.path + suffix)
            }
            SaneCommandSuggestions(catalog: catalog, draft: draft) { editing = true }
            HStack(alignment: .bottom, spacing: 8) {
                TextField(context.planning ? "Discuss the revised plan" : file == nil ? "Ask about this step" : "Ask about the selected change", text: draft, axis: .vertical)
                    .lineLimit(1...6).textFieldStyle(.roundedBorder).focused($editing)
                    .onAppear { editing = !context.proposed || focusRequest != 0 }
                    .onChange(of: focusRequest) { _, request in if request != 0 { editing = true } }
                    .onSubmit(send)
                    .onKeyPress(keys: [.leftArrow, .rightArrow]) { key in
                        guard text.isEmpty, key.modifiers.isDisjoint(with: [.command, .control, .option, .shift]) else { return .ignored }
                        if context.proposed {
                            guard !chatLocked, reader.decision == nil, !state.responding(context) else { return .ignored }
                            focusProposal(key.key == .leftArrow)
                            return .handled
                        }
                        guard file != nil else { return .ignored }
                        navigate(key.key == .leftArrow ? -1 : 1)
                        return .handled
                    }
                if state.responding(context) {
                    Button("Stop review", systemImage: "stop.fill") { state.perform(.cancel, context: context, reader: reader) }
                        .labelStyle(.iconOnly).disabled(chatLocked).help("Stop the review response, not construction")
                } else {
                    Button("Send", systemImage: "arrow.up", action: send).keyboardShortcut(.return, modifiers: .command)
                        .buttonStyle(.borderedProminent).tint(Color.sane).labelStyle(.iconOnly).help("Send review message (⌘Return)")
                        .disabled(chatLocked || text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                }
            }.controlSize(.large)
            if state.responding(context) {
                ProgressView(context.planning ? "Discussing revised plan…" : "Reviewing…").controlSize(.small)
            }
        }
    }

    private func send() {
        guard !chatLocked, !state.responding(context) else { return }
        let text = draft.wrappedValue
        do {
            switch try catalog.parse(text) {
            case .message(let skills):
                state.perform(.ask(text, skills, file, hunk), context: context, reader: reader)
            case .local(let command, _):
                try catalog.performLocal(command, reader: reader, actions: commands)
                draft.wrappedValue = ""
            }
        } catch { state.error = error.localizedDescription }
    }
}

struct SaneSavedReview: View {
    let reader: SessionReader
    let context: SaneReviewContext
    @State private var issue: String?
    @State private var expanded = false

    var body: some View {
        DisclosureGroup("Saved review", isExpanded: $expanded) {
            if let thread = reader.reviewState.thread(context) { SaneReviewMessages(thread: thread) }
            else if let issue { Text(verbatim: issue).foregroundStyle(.red) }
            else { ProgressView("Loading saved review…").controlSize(.small) }
        }.task(id: expanded) {
            guard expanded, reader.reviewState.thread(context) == nil, let peer = reader.controlPeer else { return }
            issue = nil
            do {
                _ = try await peer.control("btw.history", ["sessionId": .string(context.session), "branchId": .string(context.branch)])
                guard reader.reviewState.thread(context) != nil else { throw ConnectionIssue("Saved review unavailable.") }
            } catch { if !Task.isCancelled { issue = error.localizedDescription } }
        }
    }
}

private struct SaneReviewMessages: View {
    let thread: SaneReviewThread

    var body: some View {
        ScrollView {
            LazyVStack(alignment: .leading, spacing: 12) {
                ForEach(thread.records.indices, id: \.self) { i in
                    let record = thread.records[i]
                    if record["compaction"] != nil || record.string("id").hasPrefix("compaction-status-") {
                        DisclosureGroup("Compaction") { Text(verbatim: record.saneMessageText).textSelection(.enabled) }.tint(.red)
                    } else if record.string("role") == "user" {
                        Text(verbatim: record.saneMessageText).textSelection(.enabled).padding(12)
                            .frame(maxWidth: .infinity, alignment: .leading).background(.primary.opacity(0.06), in: RoundedRectangle(cornerRadius: 8))
                    } else if record.string("role") == "assistant" || record.string("role") == "tool" {
                        SaneActivity(item: .object(["activity": .array([record])]), activeSince: nil)
                    } else if record.string("id").hasPrefix("review-integrated-") {
                        Text("Review incorporated into construction").font(.caption).foregroundStyle(.secondary)
                    }
                }
                if !thread.branch.string("error").isEmpty { Text(verbatim: thread.branch.string("error")).foregroundStyle(Color.slop).textSelection(.enabled) }
                else if thread.branch.string("status") == "failed" { Text("Review failed. You can try again.").foregroundStyle(Color.slop) }
                else if thread.branch.string("status") == "interrupted" { Text("Review interrupted.").foregroundStyle(.secondary) }
            }.frame(maxWidth: .infinity, alignment: .leading)
        }.defaultScrollAnchor(.bottom).frame(height: min(340, CGFloat(thread.records.count + 1) * 76))
    }
}
