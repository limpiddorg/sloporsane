import Foundation

extension ComposerCommands {
    private static let settings: [String: EnvironmentSection] = [
        "connect": .providers, "model": .models, "permissions": .permissions, "mcps": .mcps
    ]
    private static let navigation: [String: ReaderCommand] = ["new": .newChat, "resume": .resume]

    static func implementation(info: WireValue, planning: Bool, actions: ReaderActions?) -> Self {
        var commands = Set<String>()
        if actions?.available.contains(.environment) == true { commands.formUnion(settings.keys) }
        if planning {
            commands.formUnion(["compact", "recap"])
            for (name, action) in navigation where actions?.available.contains(action) == true { commands.insert(name) }
        }
        return Self(info: info, available: commands)
    }

    @MainActor func performLocal(_ name: String, reader: SessionReader, actions: ReaderActions?) throws {
        let unavailable = ConnectionIssue("/\(name) is unavailable here.")
        guard available.contains(name) else { throw unavailable }
        if name == "compact" || name == "recap" {
            guard reader.planning, !reader.sane.readingDiscussion, reader.canSwitchImplementation,
                  reader.controlPeer != nil else { throw unavailable }
            reader.perform(SessionRequest(type: "session." + name))
            return
        }
        let action = Self.settings[name] != nil ? ReaderCommand.environment : Self.navigation[name]
        guard let action, let actions, actions.available.contains(action) else { throw unavailable }
        if let section = Self.settings[name] { reader.environmentSection = section }
        actions.perform(action)
    }
}

extension SessionRequest {
    var switchesImplementation: Bool {
        type == "implementation.open" || type == "implementation.view" || type == "implementation.close"
    }
}

extension SessionReader {
    var discussionID: String? {
        guard let session = page?.session else { return nil }
        if let parent = session.discussion_id, !parent.isEmpty { return parent }
        return session.id
    }

    var showImplementation: Bool { !(page?.session.discussion_id ?? "").isEmpty }
    var discussionLocked: Bool {
        showImplementation || request?.switchesImplementation == true || live.implementation != nil ||
            !turn.info.string("active_implementation_id").isEmpty
    }
    var implementationArchive: Bool { turn.info.bool("implementation_archive") }
    // Only the confirmed return from planning permits another Discussion send.
    // An attachment or a read-only preview is not evidence that construction is idle.
    var returnedFromPlanning: Bool {
        guard let branch = turn.unacceptedPlan, let session = page?.session else { return false }
        return !showImplementation && !implementationArchive && live.implementation == nil &&
            !turn.info.bool("implementation_execution") && session.active_implementation_id == branch &&
            turn.info.string("active_implementation_id") == branch
    }
    var canSwitchImplementation: Bool {
        canNavigate && !live.executing && !sane.busy && !reviewState.busy && !turn.busy && !branches.running && !forking &&
            !preparingPreview && !position.readingFiles && live.permission == nil && live.question == nil
    }
    var planning: Bool {
        showImplementation && !implementationArchive && live.implementation == nil && !turn.info.bool("implementation_execution")
    }

    func openObjective(_ objective: String, defaults: SaneDefaults) {
        guard canSwitchImplementation, !showImplementation, !flowSession, let parent = discussionID,
              let opening = SaneOpening(objective: objective, info: turn.info, defaults: defaults) else { return }
        sane.opening = opening
        submit(opening.request(parent: parent), objective: opening.branch == nil ? objective : nil)
    }

    func installSaneAttachment(_ snapshot: HistoryPage, previous: HistoryPage?, request pending: SessionRequest) {
        let opening = sane.opening
        let preview = sane.preview
        let pace = sane.pace
        sane = SaneState()
        if pending.type == "implementation.view" { sane.pace = pace }
        guard showImplementation else {
            if pending.type == "implementation.view", let previous, previous.session.discussion_id == snapshot.session.id,
               previous.session.id == snapshot.session.active_implementation_id {
                turn.unacceptedPlan = previous.session.id
            }
            return
        }
        if previous?.session.id == discussionID { sane.preview = previous }
        else if preview?.session.id == discussionID { sane.preview = preview }
        if let current = live.implementation {
            sane.update(SaneRun(value: current), previous: nil, archive: implementationArchive)
        }
        if pending.type == "implementation.open", let opening {
            sane.pace = opening.defaults.pace
            guard let command = opening.firstCommand(session: snapshot.session.id, info: turn.info) else {
                turn.failure = "The opened branch did not match this objective. Check its state before continuing."
                performSane(.state)
                return
            }
            performSane(command)
        } else {
            // Even a live attachment can omit the review conversation. This read
            // also restores execution on an ordinary (non-live) branch transfer.
            performSane(.state)
        }
    }

    func selectDiscussion() {
        guard showImplementation, !sane.loading, let parent = discussionID, canNavigate else { return }
        let run = live.implementation.map(SaneRun.init)
        if !implementationArchive, run?.finished == true {
            guard canSwitchImplementation else { return }
            submit(SessionRequest(type: "implementation.close", sessionId: parent))
        } else if canSwitchImplementation && (implementationArchive ? turn.info.string("active_implementation_id").isEmpty :
            planning && !turn.info.bool("auto_plan_running")) {
            submit(SessionRequest(type: "implementation.view", sessionId: parent))
        } else {
            sane.readingDiscussion = true
            if sane.preview == nil {
                if let offset = position.offset, !position.following { navigateDiscussion("at", offset: offset) }
                else { navigateDiscussion("latest") }
            }
        }
    }

    func selectImplementation() {
        guard canNavigate, let parent = discussionID else { return }
        let active = turn.info.string("active_implementation_id")
        if returnedFromPlanning || (implementationArchive && !active.isEmpty && active != page?.session.id) {
            guard canSwitchImplementation else { return }
            submit(SessionRequest(type: "implementation.view", sessionId: parent, branchId: active))
        } else { sane.readingDiscussion = false }
    }

    func navigateDiscussion(_ direction: String, offset: Int? = nil) {
        guard canNavigate, sane.readingDiscussion, let parent = discussionID else { return }
        let anchor: String?
        switch direction {
        case "latest": anchor = nil
        case "at" where offset != nil: anchor = offset.map(String.init)
        case "before" where sane.preview?.bounds.hasOlder == true: anchor = sane.preview?.bounds.first
        case "after" where sane.preview?.bounds.hasNewer == true: anchor = sane.preview?.bounds.last
        default: return
        }
        submit(SessionRequest(type: "session.history", sessionId: parent, direction: direction, anchor: anchor))
    }

    func installDiscussionPreview(_ snapshot: HistoryPage, direction: String?) {
        guard snapshot.session.id == discussionID else { return }
        sane.preview = snapshot
        position.following = direction == "latest"
        if direction != "at" || !snapshot.records.contains(where: { $0.identity == position.anchor }) {
            position.anchor = snapshot.records.first?.identity
            position.offset = snapshot.bounds.start
        }
    }

    func performSane(_ command: SaneCommand) {
        guard showImplementation, let peer = controlPeer, let session = page?.session.id, !sane.busy else { return }
        if command != .state {
            guard !implementationArchive, !sane.readingDiscussion, !live.executing, !turn.busy,
                  request?.switchesImplementation != true, turn.info.string("active_implementation_id") == session else { return }
            switch command {
            case .resume:
                guard let run = live.implementation, SaneRun(value: run).interrupted else { return }
            case .accept:
                guard live.implementation == nil, turn.info.bool("implementation_plan_ready"),
                      !turn.info.bool("auto_plan_pending") else { return }
            case .plan, .chat:
                guard live.implementation == nil, !turn.info.bool("implementation_execution"), !turn.info.bool("auto_plan_pending") else { return }
            case .auto:
                guard live.implementation == nil, !turn.info.bool("implementation_execution") else { return }
            case .state: break
            }
            turn.failure = nil
            turn.notice = nil
        }
        if case .auto(let pace) = command { sane.retryAuto = pace }
        let key = UUID().uuidString
        sane.pending = (key, command)
        let epoch = generation
        Task { [weak self] in
            guard self?.generation == epoch, self?.sane.pending?.id == key else { return }
            do {
                try await peer.sendCommand(command.type, command.fields(session: session), requestId: key)
                try await Task.sleep(for: .seconds(120))
            } catch { if Task.isCancelled { return } }
            guard let self, generation == epoch, sane.pending?.id == key else { return }
            sane.pending = nil
            interruptTurn()
        }
    }

    func receiveSane(_ event: WireValue) {
        let type = event.string("type")
        if let pending = sane.pending, pending.id == event.string("requestId") {
            switch type {
            case "request.failed", "execution.cancelled":
                turn.failure = event["error"]?.text ?? "Implementation request interrupted."
            case "message.accepted" where pending.command.sendsMessage:
                if case .chat(let sent, _) = pending.command, let session = page?.session.id, position.planningDrafts[session] == sent {
                    position.planningDrafts[session] = nil
                }
            case "implementation.updated" where event["sessionId"]?.text == page?.session.id:
                if event["implementation"] == nil && turn.info.bool("implementation_execution") {
                    turn.failure = "The daemon did not return the saved implementation."
                }
            default: return
            }
            sane.pending = nil
        }
        guard type == "implementation.updated", event["sessionId"]?.text == page?.session.id,
              let implementation = event["implementation"] else { return }
        let next = SaneRun(value: implementation)
        sane.retryAuto = nil
        sane.update(next, previous: live.implementation.map(SaneRun.init), archive: implementationArchive)
        live.executing = next.running && !implementationArchive
        if !next.running { turn.cancelling = nil }
    }
}
