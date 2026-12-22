import Foundation
import Observation

struct ReaderLive {
    var activity = LiveActivity()
    var output = ProvisionalOutput()
    var executing = false
    var turn: String?
    var elapsedMS: Int?
    var queued: WireValue?
    var recoveredDraft: WireValue?
    var permission: WireValue?
    var question: WireValue?
    var implementation: WireValue?

    init(_ snapshot: WireValue? = nil) {
        executing = snapshot?["executing"]?.flag == true
        turn = snapshot?["turnRequestId"]?.text
        elapsedMS = snapshot?["elapsed_ms"]?.integer
        if executing { activity.started = .now - .milliseconds(max(0, elapsedMS ?? 0)) }
        queued = snapshot?["queued"]
        recoveredDraft = snapshot?["draft"]
        permission = snapshot?["permission"]
        question = snapshot?["question"]
        implementation = snapshot?["implementation"]
    }

    mutating func apply(_ event: WireValue) {
        switch event["type"]?.text {
        case "message.accepted", "session.created":
            output = ProvisionalOutput()
            activity = LiveActivity(started: .now)
            executing = true
            turn = event["turnRequestId"]?.text ?? event["requestId"]?.text
            elapsedMS = 0
        case "message.queue_changed":
            queued = event["queued"]
            if let continued = event["continued"]?.text { output = ProvisionalOutput(); turn = continued; executing = true }
        case "provider.text_delta":
            guard executing, let turn, !turn.isEmpty, event["turnRequestId"]?.text == turn else { return }
            output.append(event)
        case "execution.retry":
            if event["retry"]?["attempt"]?.integer != 0 { output.discard() }
        case "provider.message_arrived":
            if let id = event["turnRequestId"]?.text, id != turn { return }
            output.discard(through: event["attempt"]?.integer)
            activity.apply(event)
        case "harness.message_arrived", "execution.command_slow": activity.apply(event)
        case "permission.requested": permission = event
        case "question.requested", "bash_prompt.requested": question = event
        case "permission.dismissed", "permission.resolved":
            if let id = event["permissionId"]?.text, id == permission?["permissionId"]?.text { permission = nil }
        case "question.dismissed", "question.answered", "bash_prompt.answered":
            if let id = event["questionId"]?.text, id == question?["questionId"]?.text { question = nil }
        case "implementation.updated": implementation = event["implementation"]
        case "execution.completed", "execution.failed", "execution.cancelled", "message.retracted":
            output = ProvisionalOutput()
            turn = event["continued"]?.text
            executing = turn != nil
            activity = LiveActivity(started: executing ? .now : nil)
            elapsedMS = nil
            if event["queueError"] != nil { recoveredDraft = queued }
            queued = nil
            permission = nil
            question = nil
        default: break
        }
    }
}

@MainActor @Observable
final class ReadingPosition {
    var composition = MessageDraft()
    var draft: String {
        get { composition.text }
        set {
            composition.text = newValue
            if newValue.isEmpty { composition.literal = false }
        }
    }
    var selection = NSRange(location: 0, length: 0)
    var readingFiles = false
    var inspecting: DraftFile?
    var undone: [String: UndoneDraft] = [:]
    var asides: [String: String] = [:]
    var planningDrafts: [String: String] = [:]
    var unconfirmed: MessageDraft?
    var warning: String?
    var editRevision: String?
    var editText = ""
    var anchor: String?
    var offset: Int?
    var following = true
    var recovered: WireValue?
}

@MainActor @Observable
final class SessionReader {
    private(set) var branches = ConversationBranches()
    var sane = SaneState()
    var reviewState = SaneReviewState()
    var walkthroughs = WalkthroughState()
    var flowSession = false
    weak var model: WorkspaceModel?
    var preview: TurnPreview?
    var preparingPreview = false
    var forking = false
    var forkID: String?
    private(set) var page: HistoryPage?
    var live = ReaderLive()
    var answering: DecisionID?
    private(set) var turn = TurnControls()
    private(set) var composing = false
    private(set) var draftWorkspace: String?
    private(set) var temporary = false
    var onCreated: ((SessionSummary) -> Void)?
    private var newRequest: String?
    private(set) var ready = false
    private(set) var failure: String?
    private(set) var request: SessionRequest?
    private(set) var generation = UUID()
    private(set) var position = ReadingPosition()
    private(set) var hasUpdates = false
    private(set) var revision = 0
    private(set) var activityRevision = 0
    private(set) var settingsRevision = 0
    var controlPeer: DaemonConnection? { ready ? client : nil }
    var attachedInSlop = false
    var environmentSection: EnvironmentSection = .providers
    private(set) var opening = false
    private var discardedRequest: String?
    private var jumpToEnd = false
    private var client: DaemonConnection?
    private var catalog: SessionCatalog?
    private var decoder = HistoryDecoder()
    private var connection: Task<Void, Never>?
    private var deadline: Task<Void, Never>?
    private enum Refresh { case automatic, localSend }
    private var pendingRefresh: Refresh?
    private var attempts = 0
    private var cache = [String: [Int: ActivityItem]]()
    private var approvalStates: WireValue?
    private(set) var updatingApproval = false

    var canNavigate: Bool { ready && request == nil }

    func stop() {
        flowSession = false
        walkthroughs = WalkthroughState()
        branches = ConversationBranches()
        sane = SaneState()
        reviewState = SaneReviewState()
        preview = nil
        preparingPreview = false
        forking = false
        forkID = nil
        turn.interrupted(position)
        turn = TurnControls()
        composing = false
        temporary = false
        draftWorkspace = nil
        newRequest = nil
        onCreated = nil
        catalog?.unregister(generation)
        catalog = nil
        generation = UUID()
        connection?.cancel()
        deadline?.cancel()
        connection = nil
        client = nil
        request = nil
        opening = false
        discardedRequest = nil
        jumpToEnd = false
        decoder = HistoryDecoder()
        ready = false
        failure = nil
        page = nil
        live = ReaderLive()
        answering = nil
        cache.removeAll()
        approvalStates = nil
        updatingApproval = false
        pendingRefresh = nil
        hasUpdates = false
    }

    func interruptTurn() {
        live.output = ProvisionalOutput()
        turn.interrupted(position)
        turn = TurnControls()
        connection?.cancel()
        catalog?.unregister(generation)
        ready = false
        opening = false
        failure = "No confirmation. Reconnect and check the conversation before sending again."
    }

    func open(_ id: String?, position: ReadingPosition, in active: ActiveWorkspace, model: WorkspaceModel, temporary: Bool = false) {
        stop()
        composing = id == nil
        self.model = model
        self.temporary = temporary
        self.position = position
        let catalog = model.catalog
        self.catalog = catalog
        opening = true
        attempts = 0
        connection = Task { [weak self] in
            while let self, !Task.isCancelled, model.current?.id == active.id {
                let epoch = UUID()
                generation = epoch
                walkthroughs = WalkthroughState()
                sane = SaneState()
                reviewState = SaneReviewState()
                let parser = HistoryDecoder()
                self.decoder = parser
                do {
                    let peer = try await model.readerConnection(for: active)
                    try Task.checkCancellation()
                    let folder: URL? = if case .local(let url) = active.target { url } else { nil }
                    try await peer.run(folder: folder, textDeltas: true, events: { type, data in
                        switch type {
                        case "session.attach_started", "session.history_chunk", "session.attached":
                            if let snapshot = try await parser.receive(data) {
                                await self.publish(snapshot, generation: epoch, workspace: active.id)
                            }
                        case "session.renamed", "session.tagged", "session.pinned":
                            let reply = try JSONDecoder().decode(CatalogEvent.self, from: data)
                            await catalog.receive(reply, id: epoch)
                        case "session.created":
                            struct Created: Decodable { let session: SessionSummary }
                            let created = try JSONDecoder().decode(Created.self, from: data)
                            let event = try JSONDecoder().decode(WireValue.self, from: data)
                            try await self.created(created.session, event: event, generation: epoch, workspace: active.id)
                        default:
                            let event = try JSONDecoder().decode(WireValue.self, from: data)
                            if type == "request.failed", let key = event["requestId"]?.text {
                                await parser.reject(key)
                                let reply = try JSONDecoder().decode(CatalogEvent.self, from: data)
                                await catalog.receive(reply, id: epoch)
                            }
                            try await self.receive(event, generation: epoch)
                        }
                    }) { workspace in
                        guard workspace.path == active.workspace.path else { throw ConnectionIssue.invalidFrame }
                        try await self.attach(peer, session: id, generation: epoch)
                    }
                    return
                } catch {
                    guard generation == epoch, !Task.isCancelled else { return }
                    catalog.unregister(epoch)
                    live.output = ProvisionalOutput()
                    turn.interrupted(position)
                    turn = TurnControls()
                    branches = ConversationBranches()
                    preview = nil
                    preparingPreview = false
                    forking = false
                    deadline?.cancel()
                    client = nil
                    request = nil
                    discardedRequest = nil
                    ready = false
                    pendingRefresh = nil
                    failure = error.localizedDescription
                    guard attempts < 4, !(error is AttachmentRefused) else { opening = false; return }
                    attempts += 1
                    do { try await Task.sleep(for: .seconds(1 << (attempts - 1))) }
                    catch { return }
                }
            }
        }
    }

    private func attach(_ peer: DaemonConnection, session: String?, generation epoch: UUID) throws {
        guard generation == epoch, !Task.isCancelled else { throw CancellationError() }
        client = peer
        failure = nil
        if let id = session ?? discussionID {
            submit(SessionRequest(type: "session.attach", sessionId: id))
        } else {
            let fresh = SessionRequest(type: "session.new", ephemeral: temporary ? true : nil)
            newRequest = fresh.requestId
            submit(fresh)
        }
    }

    private func created(_ session: SessionSummary, event: WireValue, generation epoch: UUID, workspace: UUID) throws {
        guard generation == epoch else { return }
        guard composing, turn.pending?.type == "message.send", turn.pending?.requestId == event["requestId"]?.text,
              !session.id.isEmpty, (session.ephemeral == true) == temporary, let client else { throw ConnectionIssue.invalidFrame }
        composing = false
        let empty = HistoryBounds(first: "", last: "", hasOlder: false, hasNewer: false, start: 0, end: 0, total: 0)
        page = HistoryPage(session: session, bounds: empty, records: [], live: nil, info: event["info"])
        catalog?.register(client, session: session.id, id: epoch, workspace: workspace)
        receiveTurn(event)
        live.apply(event)
        onCreated?(session)
        onCreated = nil
        catalog?.refresh()
        refreshIfFollowing()
    }

    func navigate(_ direction: String, offset: Int? = nil, automatic: Bool = false) {
        guard canNavigate, let page else { return }
        if showImplementation && sane.readingDiscussion && !automatic {
            navigateDiscussion(direction, offset: offset)
            return
        }
        let anchor: String?
        switch direction {
        case "before" where page.bounds.hasOlder: anchor = page.bounds.first
        case "after" where page.bounds.hasNewer: anchor = page.bounds.last
        case "latest": anchor = nil
        case "at" where offset != nil: anchor = offset.map(String.init)
        default: return
        }
        if !automatic { branches.cancelReveal() }
        jumpToEnd = direction == "latest" && !automatic
        submit(SessionRequest(type: "session.history", sessionId: page.session.id, direction: direction, anchor: anchor))
    }

    func revealAside(fetched: Bool = false) {
        guard let reveal = branches.revealing, let id = reveal.accepted,
              let thread = branches.threads.first(where: { $0.id == id }), thread.transfer != reveal.previousTransfer,
              canNavigate else { return }
        guard discussion, let page, branches.reading == nil, branches.expandedThread == id else {
            branches.cancelReveal()
            return
        }
        if let index = page.records.lastIndex(where: { $0.id == thread.anchor }) {
            branches.revealing = nil
            position.following = position.following && !page.bounds.hasNewer && index == page.records.count - 1
            position.anchor = page.records[index].identity
            position.offset = page.bounds.start.map { $0 + index }
            branches.scrollThread = id
            revision += 1
        } else if fetched || thread.pageAnchor.isEmpty {
            branches.revealing = nil
            turn.failure = "Could not locate this BTW in Discussion. Open it from the BTW picker."
        } else {
            // The display anchor can be an Activity; only pageAnchor is guaranteed navigable.
            let history = SessionRequest(type: "session.history", sessionId: page.session.id,
                                         direction: "before", anchor: thread.pageAnchor)
            branches.threadHistory = history.requestId
            jumpToEnd = false
            submit(history)
        }
    }

    func expand(_ group: String, index: Int? = nil) {
        guard canNavigate, let page = sane.readingDiscussion ? sane.preview : page,
              let record = page.records.first(where: { $0.id == group && $0.role == "activity" }) else { return }
        if let index {
            guard cache[group]?[index] == nil, let row = record.activities?.first(where: { $0.id == index }),
                  row.toolName != "read" || row.refusal != nil else { return }
        } else if record.activities != nil { return }
        submit(SessionRequest(type: index == nil ? "session.activities" : "session.activity_detail",
                              sessionId: page.session.id, groupId: group, activityIndex: index))
    }

    func detail(_ group: String, index: Int) -> ActivityItem? { cache[group]?[index] }

    func isApproved(_ item: ActivityItem) -> Bool {
        guard let id = item.refusalID else { return false }
        return approvalStates?[id]?.flag ?? (item.result?["metadata"]?.bool("manually_approved") == true)
    }

    func setApproval(_ approved: Bool, group: String, item: ActivityItem) {
        guard discussion, branches.reading == nil, let client = controlPeer, let page,
              let id = item.refusalID, let saved = detail(group, index: item.id), saved.refusalID == id,
              saved.approvalTarget != nil, saved.formattedArguments != nil,
              page.records.first(where: { $0.id == group })?.activities?.first(where: { $0.id == item.id })?.refusalID == id,
              !updatingApproval, isApproved(saved) != approved else { return }
        let epoch = generation
        updatingApproval = true
        Task {
            defer { if generation == epoch { updatingApproval = false } }
            do {
                let reply = try await client.control("permission.manual", ["sessionId": .string(page.session.id),
                    "refusedMessageId": .string(id), "approved": .boolean(approved)])
                guard generation == epoch, self.page?.session.id == page.session.id else { return }
                guard reply.string("type") == "permission.manual_updated", reply.string("sessionId") == page.session.id,
                      case .boolean(approved) = reply["states"]?[id] else { throw ConnectionIssue.invalidFrame }
                turn.withdrawal = nil
                approvalStates = reply["states"]
            } catch { if generation == epoch { turn.failure = error.localizedDescription } }
        }
    }

    func submit(_ next: SessionRequest, objective: String? = nil) {
        guard let client, request == nil else { return }
        request = next
        failure = nil
        let epoch = generation
        deadline = Task { [weak self, decoder] in
            do {
                if next.type != "session.new" { try await decoder.begin(next) }
                if let objective, let parent = next.sessionId {
                    try await client.sendCommand(next.type, ["sessionId": .string(parent), "objectiveId": .string(objective)], requestId: next.requestId)
                } else { try await client.request(next) }
                try await Task.sleep(for: .seconds(60))
            } catch { if Task.isCancelled { return } }
            guard let self, generation == epoch, request?.requestId == next.requestId else { return }
            connection?.cancel()
            catalog?.unregister(epoch)
            ready = false
            opening = false
            request = nil
            failure = "History was interrupted. Retry to restore this conversation."
        }
    }

    private func publish(_ snapshot: HistoryPage, generation epoch: UUID, workspace: UUID) {
        guard generation == epoch, let pending = request else { return }
        deadline?.cancel()
        request = nil
        turn.update(snapshot.info)
        let asideHistory = branches.threadHistory == pending.requestId
        if asideHistory {
            branches.threadHistory = nil
            if branches.revealing == nil { discardedRequest = pending.requestId }
        }
        if pending.type == "session.history", showImplementation, pending.sessionId == discussionID {
            installDiscussionPreview(snapshot, direction: pending.direction)
            if pendingRefresh != nil { refreshIfFollowing() }
            return
        }
        if pending.requestId == discardedRequest {
            discardedRequest = nil
            if asideHistory { loadAgent() }
            if pendingRefresh != nil { refreshIfFollowing() }
            return
        }
        if pending.type == "session.subsession" {
            if let key = branches.reading, key.turn == pending.anchor, key.child == pending.groupId,
               pending.offset == branches.transcript.count {
                branches.transcript += snapshot.records
                branches.fetchedRevision = branches.fetchingRevision
            }
        } else if let group = pending.groupId {
            guard let rows = snapshot.records.first?.activities else { return }
            if let index = pending.activityIndex, let detail = rows.first {
                cache[group, default: [:]][index] = detail
            } else if showImplementation, pending.sessionId == discussionID,
                      let i = sane.preview?.records.firstIndex(where: { $0.id == group }) {
                sane.preview?.records[i].activities = rows
            } else if let i = page?.records.firstIndex(where: { $0.id == group }) {
                page?.records[i].activities = rows
            }
        } else {
            var next = snapshot
            if pending.type == "session.attach" || pending.switchesImplementation {
                opening = false
                if pending.switchesImplementation {
                    turn = TurnControls()
                    turn.update(snapshot.info)
                    branches = ConversationBranches()
                    reviewState = SaneReviewState()
                    pendingRefresh = nil
                    catalog?.refresh()
                }
                approvalStates = nil
                updatingApproval = false
                if let client, let discussion = pending.sessionId {
                    catalog?.register(client, session: discussion, id: epoch, workspace: workspace)
                }
                attachedInSlop = snapshot.session.mode == "slop"
                temporary = snapshot.session.ephemeral == true
                live = ReaderLive(snapshot.live)
                answering = nil
                if let draft = live.recoveredDraft { recoverPending(draft, sessionId: snapshot.session.id); live.recoveredDraft = nil }
                cache.removeAll()
                attempts = 0
            } else if pending.navigation {
                position.following = true
                position.anchor = nil
                position.offset = nil
                if let draft = next.restored {
                    if pending.type == "session.undo" { position.restoreTurn(draft) }
                    else { position.redoTurn(draft) }
                }
                turn.notice = next.warning ?? (pending.type == "session.undo" ? "Turn undone. Check the restored draft." : "Turn redone.")
                attachedInSlop = next.session.mode == "slop"
                approvalStates = nil
                cache.removeAll()
                branches = ConversationBranches()
                catalog?.refresh()
            } else if let old = page {
                // Pages are overlapping replacements, not append operations.
                let retained = Set(next.records.map(\.id))
                cache = cache.filter { retained.contains($0.key) }
                next.retainActivities(from: old)
                // The bookmark belongs to Discussion, not to the planning transcript.
                if !showImplementation && jumpToEnd {
                    position.following = true
                    position.anchor = nil
                    position.offset = nil
                } else if !showImplementation && pending.direction != "latest" {
                    position.following = false
                    if !next.records.contains(where: { $0.identity == position.anchor }) {
                        position.anchor = next.records.first?.identity
                        position.offset = next.bounds.start
                    }
                }
            }
            let previous = page
            page = next
            ready = true
            branches.install(next.records)
            if pending.type == "session.attach" || pending.switchesImplementation {
                installSaneAttachment(next, previous: previous, request: pending)
            }
            if pending.type == "session.attach" || pending.switchesImplementation || pending.navigation { loadThreads() }
            revision += 1
            hasUpdates = next.bounds.hasNewer
            if (pending.type == "session.attach" || pending.switchesImplementation), !showImplementation,
               !position.following, let offset = position.offset,
               let start = next.bounds.start, offset < start, offset >= 0 {
                navigate("at", offset: offset)
            }
        }
        revealAside(fetched: asideHistory)
        loadAgent()
        if pendingRefresh != nil && canNavigate { refreshIfFollowing() }
    }

    func relocate(to next: ReadingPosition, workspace: String) {
        guard position !== next else { return }
        branches.cancelReveal()
        position = next
        page?.session.workspace = workspace
        if let offset = next.offset, !next.following { navigate("at", offset: offset) }
        else { refreshIfFollowing() }
    }

    private func refreshIfFollowing() {
        let refresh = pendingRefresh ?? .automatic
        pendingRefresh = nil
        if showImplementation && (live.implementation != nil || turn.info.bool("implementation_execution")) { return }
        // A send may be accepted during pagination. Keep its explicit jump ahead
        // of automatic updates, including replies arriving while latest loads.
        if request != nil {
            pendingRefresh = refresh
            return
        }
        let paused = !showImplementation && !position.following
        if refresh == .automatic, paused || page?.bounds.hasNewer != false {
            hasUpdates = true
            return
        }
        navigate("latest", automatic: refresh == .automatic)
    }

    func receive(_ event: WireValue, generation epoch: UUID) throws {
        guard generation == epoch, let type = event["type"]?.text else { return }
        reviewState.receive(event)
        walkthroughs.receive(event)
        if let newRequest, event["requestId"]?.text == newRequest {
            self.newRequest = nil
            deadline?.cancel()
            request = nil
            guard type == "session.reset", let workspace = event["workspace"]?.text, workspace.hasPrefix("/"),
                  (event["info"]?.bool("ephemeral") == true) == temporary else {
                throw AttachmentRefused(errorDescription: event["error"]?.text ?? "Cannot start this conversation.")
            }
            draftWorkspace = workspace
            attachedInSlop = false
            turn.update(event["info"])
            ready = true
            opening = false
            attempts = 0
            return
        }
        if ready {
            if let id = event["sessionId"]?.text ?? event["session"]?["id"]?.text, id != page?.session.id { return }
            if type == "provider.text_delta" {
                guard let page, event["sessionId"]?.text == page.session.id, turn.cancelling == nil else { return }
                live.apply(event)
                return
            }
            if type == "message.accepted" {
                if let id = event["requestId"]?.text {
                    let sent = turn.pending?.requestId == id ? turn.pending?.type : nil
                    guard sent == "message.send" || sent == "flow.resume" ||
                            (sane.pending?.id == id && sane.pending?.command.sendsMessage == true) else { return }
                    // Only a confirmed local Discussion send overrides a paused reading position.
                    if sent == "message.send" { pendingRefresh = .localSend }
                } else if event["turnRequestId"] == nil { return }
            }
            receiveTurn(event)
            if showImplementation { receiveSane(event) }
        }
        if type == "request.failed" {
            guard let pending = request, pending.requestId == event["requestId"]?.text else { return }
            deadline?.cancel()
            request = nil
            let description = event["error"]?.text ?? "The daemon could not load this history."
            if branches.threadHistory == pending.requestId {
                branches.threadHistory = nil
                if branches.revealing != nil { turn.failure = description }
                branches.cancelReveal()
                loadAgent()
                if pendingRefresh != nil { refreshIfFollowing() }
                return
            }
            revealAside()
            if pending.type == "session.attach" { throw AttachmentRefused(errorDescription: description) }
            if pending.switchesImplementation { sane.opening = nil }
            if pending.navigation || pending.type == "session.subsession" {
                turn.failure = description
                if pending.type == "session.subsession" { branches.back() }
                return
            }
            failure = description
            return
        }
        guard ready, let page else { return }
        if type.hasPrefix("btw.") {
            if showImplementation { return }
            guard event.string("sessionId") == page.session.id else { return }
            try branches.receive(event)
            if type == "btw.finished" { revealAside() }
            return
        }
        if type == "subsessions.updated" {
            branches.update(event["subsessions"])
            loadAgent()
            return
        }
        if type == "session.reset" {
            ready = false
            catalog?.refresh()
            return
        }
        if type == "mcp.restored" || type == "permission.resolved" { settingsRevision += 1 }
        if type == "session.updated" {
            settingsRevision += 1
            refreshIfFollowing()
            return
        }
        guard event["sessionId"]?.text == page.session.id || type == "message.accepted" ||
                type == "question.answered" || type == "bash_prompt.answered" else { return }
        live.apply(event)
        if showImplementation, !implementationArchive, let run = live.implementation, run.string("status") == "running" {
            // Construction starts with implementation.updated, not message.accepted.
            live.executing = true
        }
        if answering != decision?.id { answering = nil }
        if let draft = live.recoveredDraft { recoverPending(draft, sessionId: page.session.id); live.recoveredDraft = nil }
        switch type {
        case "message.accepted", "message.retracted":
            branches.expandedThread = nil
            branches.cancelReveal()
            preview = nil
            cache.removeAll()
            activityRevision += 1
            if type == "message.retracted" {
                branches.back()
                discardedRequest = request?.requestId
                position.following = true
                self.page?.records.removeAll()
                self.page?.bounds = HistoryBounds(first: "", last: "", hasOlder: false, hasNewer: false, start: 0, end: 0, total: 0)
            } else {
                if request?.groupId != nil && request?.type != "session.subsession" { discardedRequest = request?.requestId }
                for i in page.records.indices where page.records[i].role == "activity" {
                    self.page?.records[i].activities = nil
                }
            }
            refreshIfFollowing()
        case "execution.completed", "execution.failed", "execution.cancelled", "compaction.completed", "recap.completed",
             "provider.message_arrived", "harness.message_arrived": refreshIfFollowing()
        default: break
        }
    }
}

private struct AttachmentRefused: LocalizedError {
    let errorDescription: String?
}
