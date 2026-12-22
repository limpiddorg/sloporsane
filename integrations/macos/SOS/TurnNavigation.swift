import SwiftUI

extension ReadingPosition {
    struct UndoneDraft {
        let files: Set<UUID>
        let previousLiteral: Bool
    }

    func restoreTurn(_ record: HistoryRecord) {
        var files: [DraftFile] = []
        do { files = try DraftFile.restored(record.images ?? []) }
        catch { warning = error.localizedDescription }
        // A cascade returns only its last undone request. Match redo by that ID,
        // without retaining a second copy of the captured image payloads.
        undone[record.id] = UndoneDraft(files: Set(files.map(\.id)), previousLiteral: composition.literal)
        composition.prepend(MessageDraft(text: record.text, files: files,
            literal: record.metadata?["invoked_skills"]?.items.isEmpty != false))
    }

    func redoTurn(_ record: HistoryRecord) {
        guard let restored = undone.removeValue(forKey: record.id) else { return }
        composition.files.removeAll { restored.files.contains($0.id) }
        let text = record.text
        guard !text.isEmpty else { return }
        // Never search for a matching passage inside the user's own edits.
        if draft == text { draft = "" }
        else if draft.hasPrefix(text + "\n\n") {
            draft.removeFirst(text.count + 2)
            composition.literal = restored.previousLiteral
        }
    }
}

struct TurnPreview: Identifiable {
    enum Action: String { case undo = "Undo Turns and Files", redo = "Redo Turn and Files", fork = "Fork Conversation" }
    let id = UUID()
    let action: Action
    let epoch: UUID
    let revision: Int
    let session: String
    let anchor: String?
    let message: String?
    let imageCount: Int
    let recent: String

    var explanation: String {
        switch action {
        case .fork:
            return "Copy the conversation through this turn and its reply. The fork uses the same workspace, without copying files, approvals, side conversations or undo snapshots."
        case .undo:
            return "Undo this turn and all newer turns, including recorded file changes. The request returns to the composer. If a conflict stops the operation, turns already undone stay undone."
        case .redo:
            return "Restore the next archived turn and its recorded file changes. The archived request is not included in this preview."
        }
    }
}

extension SessionReader {
    var canChangeHistory: Bool {
        idle && canNavigate && !preparingPreview && !branches.running && branches.reading == nil
    }

    func recap() {
        guard canChangeHistory, page != nil else { return }
        turn.withdrawal = nil
        perform(SessionRequest(type: "session.recap"))
    }

    func review(_ action: TurnPreview.Action, anchor: String? = nil) {
        guard canChangeHistory, let peer = controlPeer, let page else { return }
        let record = page.records.first { $0.id == anchor && $0.role == "user" && !$0.id.hasPrefix("steer_") }
        if action == .redo {
            guard anchor == nil, turn.info.bool("can_redo") else { return }
        } else if record == nil { return }
        let epoch = generation, version = revision, id = page.session.id
        preparingPreview = true
        Task {
            defer { if generation == epoch { preparingPreview = false } }
            do {
                let event = try await peer.control("session.preview", ["sessionId": .string(id)])
                guard generation == epoch, ready else { return }
                guard event.string("type") == "session.previewed", event.string("sessionId") == id,
                      revision == version, idle else { throw ConnectionIssue("Conversation changed. Review it again.") }
                preview = TurnPreview(action: action, epoch: epoch, revision: version, session: id, anchor: anchor,
                                      message: record?.text, imageCount: record?.images?.count ?? 0, recent: event.string("text"))
            } catch { if generation == epoch { turn.failure = error.localizedDescription } }
        }
    }

    func canConfirm(_ selection: TurnPreview) -> Bool {
        selection.id == preview?.id && canChangeHistory && selection.epoch == generation && selection.revision == revision
            && selection.session == page?.session.id && (selection.action != .redo || turn.info.bool("can_redo"))
    }

    func confirm(_ selection: TurnPreview) {
        guard selection.id == preview?.id else { return }
        guard canConfirm(selection) else {
            preview = nil
            turn.failure = "Conversation changed. Review it again."
            return
        }
        preview = nil
        if selection.action == .fork {
            guard let anchor = selection.anchor else { return }
            fork(session: selection.session, anchor: anchor)
        } else {
            turn.failure = nil
            turn.withdrawal = nil
            let type = selection.action == .undo ? "session.undo" : "session.redo"
            submit(SessionRequest(type: type, sessionId: selection.session, anchor: selection.anchor))
        }
    }

    func canForkFlow(_ job: FlowJob) -> Bool {
        canNavigate && !forking && validForkSource(job)
    }

    func forkFlow(_ job: FlowJob) {
        guard canForkFlow(job), let anchor = job.anchor else { return }
        fork(session: job.sessionId, anchor: anchor, job: job)
    }

    private func validForkSource(_ job: FlowJob?, peerExecuting: Bool = false) -> Bool {
        guard ready, !turn.busy, !branches.running, branches.reading == nil, !discussionLocked,
              (page?.session.active_implementation_id ?? "").isEmpty else { return false }
        let executing = live.executing || peerExecuting
        guard let job else { return !flowSession && !executing }
        guard model?.flows.ready == true, let current = flowJob, current.matchesFork(job) else { return false }
        return !executing || current.running
    }

    private func fork(session: String, anchor: String, job: FlowJob? = nil) {
        guard let model, let active = model.current else { return }
        let epoch = generation, scope = model.flows.scope, version = revision
        let current: @MainActor @Sendable () -> Bool = { [self] in
            generation == epoch && ready && page?.session.id == session && model.current?.id == active.id &&
                (job == nil || model.flows.scope == scope)
        }
        turn.failure = nil
        forking = true
        Task {
            defer { if generation == epoch { forking = false } }
            do {
                let peer = try await model.readerConnection(for: active)
                guard current() else { return }
                let id = try await peer.fork(session: session, anchor: anchor, in: active) { [self] executing in
                    // A job can keep streaming during attachment. Recheck its binding, not the page revision.
                    current() && (job != nil || revision == version) && validForkSource(job, peerExecuting: executing)
                }
                guard model.current?.id == active.id else { return }
                model.catalog.refresh()
                guard current() else { return }
                forkID = id
                turn.notice = "Fork created. The original conversation is unchanged."
            } catch { if current() { turn.failure = error.localizedDescription } }
        }
    }
}

extension DaemonConnection {
    // session.fork retargets the requesting integration. Never issue it on the principal reader.
    fileprivate func fork(session: String, anchor: String, in active: ActiveWorkspace,
                          validate: @escaping @MainActor @Sendable (Bool) -> Bool) async throws -> String {
        let attach = SessionRequest(type: "session.attach", sessionId: session)
        let fork = SessionRequest(type: "session.fork", sessionId: session, anchor: anchor)
        let decoder = HistoryDecoder()
        let folder: URL? = if case .local(let url) = active.target { url } else { nil }
        let (result, signal) = AsyncThrowingStream<String, Error>.makeStream()
        let timeout = Task {
            try await Task.sleep(for: .seconds(60))
            signal.finish(throwing: ConnectionIssue("Fork unconfirmed. Check the conversation list before retrying."))
        }
        let connection = Task {
            do {
                try await run(folder: folder, events: { type, data in
                    switch type {
                    case "session.attach_started", "session.history_chunk", "session.attached":
                        guard let page = try await decoder.receive(data) else { return }
                        // session.attach can redirect to an Implement branch. That is not a fork result.
                        guard (page.session.discussion_id ?? "").isEmpty, (page.session.active_implementation_id ?? "").isEmpty,
                              page.live?["implementation"] == nil else { throw ConnectionIssue.invalidFrame }
                        if page.session.id == session {
                            guard await validate(page.live?.bool("executing") == true) else {
                                throw ConnectionIssue("Conversation changed. Review it again before forking.")
                            }
                            try await decoder.begin(fork)
                            try await self.request(fork)
                        } else { signal.yield(page.session.id) }
                    case "request.failed":
                        let failure = try JSONDecoder().decode(WireValue.self, from: data)
                        throw ConnectionIssue(failure.string("error"))
                    default: break
                    }
                }) { workspace in
                    guard workspace.path == active.workspace.path else { throw ConnectionIssue.invalidFrame }
                    try await decoder.begin(attach)
                    try await self.request(attach)
                }
                signal.finish()
            } catch { signal.finish(throwing: error) }
        }
        defer { connection.cancel(); timeout.cancel() }
        for try await id in result { return id }
        throw ConnectionIssue.disconnected
    }
}

struct NavigationReview: View {
    let reader: SessionReader
    let selection: TurnPreview

    var body: some View {
        let fork = selection.action == .fork
        let valid = reader.canConfirm(selection)
        VStack(alignment: .leading, spacing: 16) {
            PanelTitle(selection.action.rawValue)
            Text(selection.explanation).fixedSize(horizontal: false, vertical: true)
            ScrollView {
                VStack(alignment: .leading, spacing: 12) {
                    if let message = selection.message {
                        Text("Selected request").bold().foregroundStyle(Color.seaGlass)
                        if !message.isEmpty { Text(verbatim: message) }
                        if selection.imageCount > 0 {
                            Label("Attached images: \(selection.imageCount)", systemImage: "photo").foregroundStyle(.secondary)
                        }
                    }
                    // session.preview is the latest active user text, never an archived turn or a file diff.
                    if selection.message != selection.recent && !selection.recent.isEmpty {
                        if selection.message != nil { Divider() }
                        Text("Latest active request").bold().foregroundStyle(.secondary)
                        Text(verbatim: selection.recent)
                    } else if selection.message == nil {
                        Text("No active request text to preview.").foregroundStyle(.secondary)
                    }
                }.textSelection(.enabled).frame(maxWidth: .infinity, alignment: .leading).padding(16)
            }
            .background(Color.readingSurface, in: RoundedRectangle(cornerRadius: 12))
            if !valid {
                Text("Conversation changed. Cancel and review it again.").foregroundStyle(Color.slop)
            } else if !fork {
                Label("Files may change. This preview shows text only. No tools will be rerun.", systemImage: "exclamationmark.triangle")
                    .foregroundStyle(Color.slop).fixedSize(horizontal: false, vertical: true)
            }
            HStack(spacing: 8) {
                Spacer(minLength: 0)
                Button("Cancel", role: .cancel) { reader.preview = nil }.keyboardShortcut(.cancelAction)
                Button(selection.action.rawValue, role: fork ? nil : .destructive) { reader.confirm(selection) }
                    .buttonStyle(.borderedProminent).tint(fork ? Color.sane : Color.slop).disabled(!valid)
            }
        }.font(.custom("DM Sans", size: 14)).padding(24)
            .frame(minWidth: 420, idealWidth: 560, minHeight: 360, idealHeight: 440)
    }
}
