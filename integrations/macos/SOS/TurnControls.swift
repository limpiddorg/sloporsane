import Foundation
import Observation

struct Withdrawal {
    let send: SessionRequest
    let draft: MessageDraft
    let deadline: ContinuousClock.Instant
}

@MainActor @Observable
final class TurnControls {
    var info: WireValue = .null
    var unacceptedPlan: String?
    var reservedUntil: ContinuousClock.Instant = .now
    var pending: SessionRequest?
    var submitted: MessageDraft?
    var checking: Task<Void, Never>?
    var withdrawal: Withdrawal?
    var cancelling: String?
    var summary: String?
    var retry: String?
    var notice: String?
    var failure: String?
    var busy: Bool { pending != nil || checking != nil || summary != nil || cancelling != nil }

    func update(_ runtime: WireValue?) {
        guard let runtime else { return }
        info = runtime
        if let delay = runtime["send_wait_ms"]?.integer { reserve(delay) }
    }

    func reserve(_ milliseconds: Int) {
        reservedUntil = .now + .milliseconds(min(10_000, max(0, milliseconds)))
    }

    func secondsLeft(at now: ContinuousClock.Instant = .now) -> Int {
        let duration = now.duration(to: reservedUntil).components
        return max(0, Int(duration.seconds) + (duration.attoseconds > 0 ? 1 : 0))
    }

    func interrupted(_ position: ReadingPosition) {
        checking?.cancel()
        if let pending, let text = pending.text, pending.type != "message.queue" || pending.previousQueueId == "" {
            position.unconfirmed = submitted ?? MessageDraft(text: text)
        }
        if pending != nil || cancelling != nil || summary != nil {
            position.warning = "Connection interrupted. Check the conversation and Pending before trying again."
        }
    }
}

extension ReadingPosition {
    func restore(_ parts: String...) {
        draft = (parts + [draft]).filter { !$0.isEmpty }.joined(separator: "\n\n")
    }

    func restorePending(_ queued: WireValue) {
        do {
            let files = try DraftFile.restored(queued["images"]?.items ?? [])
            composition.prepend(MessageDraft(text: queued.string("text"), files: files, literal: !queued.bool("interpretCommands")))
        } catch { warning = error.localizedDescription; recovered = queued }
    }
}

extension SessionReader {
    var discussion: Bool {
        guard ready, request?.navigation != true, !forking, !discussionLocked, !flowSession else { return false }
        guard let session = page?.session else { return composing }
        return (session.discussion_id ?? "").isEmpty && (session.active_implementation_id ?? "").isEmpty && live.implementation == nil
    }

    var idle: Bool { discussion && !live.executing && !turn.busy && live.permission == nil && live.question == nil }
    private var canSendDiscussion: Bool {
        discussion || (returnedFromPlanning && !flowSession && canSwitchImplementation)
    }
    var canSubmit: Bool {
        guard canSendDiscussion, !turn.busy, !position.readingFiles, turn.secondsLeft() == 0 else { return false }
        if live.executing { return turn.info.bool("message_queue") && live.turn != nil && live.queued == nil }
        return idle || returnedFromPlanning
    }

    func sendDraft(local: ((String, String) -> Void)? = nil) {
        let draft = position.composition
        guard canSendDiscussion, !turn.busy, !draft.empty, !position.readingFiles else { return }
        do {
            let text = try draft.combinedText()
            let intent: ComposerCommands.Intent = draft.literal || !draft.text.drop(while: \.isWhitespace).hasPrefix("/")
                ? .message([]) : try composerCommands.parse(text)
            if case .local(let command, let input) = intent {
                guard let local, draft.files.isEmpty else { throw ConnectionIssue("Native commands cannot include attachments.") }
                position.composition = MessageDraft()
                local(command, input)
                return
            }
            guard case .message(let skills) = intent, canSubmit, let peer = controlPeer else { return }
            let images = draft.images
            var outgoing = live.executing
                ? SessionRequest(type: "message.queue", sessionId: page?.session.id, text: text,
                                 afterRequestId: live.turn, previousQueueId: "", interpretCommands: !skills.isEmpty)
                : SessionRequest(type: "message.send", workspace: composing ? draftWorkspace : nil,
                                 mode: attachedInSlop ? "slop" : "sane", text: text,
                                 retractable: turn.info.bool("message_retract") ? true : nil)
            outgoing.images = images.isEmpty ? nil : images
            outgoing.skills = skills.isEmpty ? nil : skills
            if images.isEmpty && !turn.info.bool("has_stored_images") { submitDraft(outgoing); return }
            let epoch = generation, origin = position, active = live.turn, slop = attachedInSlop
            turn.failure = nil
            turn.checking = Task {
                do {
                    let reply = try await peer.control("message.check", ["has_images": .boolean(!images.isEmpty)])
                    guard generation == epoch, !Task.isCancelled else { return }
                    turn.checking = nil
                    guard reply.string("type") == "message.checked", canSubmit, origin === position,
                          position.composition == draft, active == live.turn, slop == attachedInSlop else {
                        throw ConnectionIssue("Draft or conversation changed during image checks. Review before sending.")
                    }
                    submitDraft(outgoing)
                } catch {
                    guard generation == epoch, !Task.isCancelled else { return }
                    turn.checking = nil
                    turn.failure = error.localizedDescription
                }
            }
        } catch { turn.failure = error.localizedDescription }
    }

    private func submitDraft(_ request: SessionRequest) {
        turn.submitted = position.composition
        position.composition = MessageDraft()
        position.selection = NSRange(location: 0, length: 0)
        perform(request)
    }

    func setSlop(_ value: Bool) {
        guard discussion, !turn.busy else { return }
        perform(SessionRequest(type: "mode.set", mode: value ? "slop" : "sane"))
    }

    func cancelExecution() {
        guard ready, turn.cancelling == nil, live.executing || turn.pending?.type == "message.send" || turn.summary != nil else { return }
        let cancel = SessionRequest(type: "execution.cancel")
        live.output.discard()
        turn.cancelling = cancel.requestId
        transmit(cancel)
    }

    func compact() {
        guard idle, page != nil else { return }
        turn.withdrawal = nil
        perform(SessionRequest(type: "session.compact"))
    }

    func withdraw() {
        guard discussion, !turn.busy, let withdrawal = turn.withdrawal,
              withdrawal.deadline > .now, let id = page?.session.id else { return }
        perform(SessionRequest(type: "message.retract", sessionId: id, afterRequestId: withdrawal.send.requestId))
    }

    func changePending(revision: String, replacement: String? = nil) {
        guard discussion || canQueueFlow, live.executing, !turn.busy, let id = page?.session.id, let after = live.turn,
              let queued = live.queued, !revision.isEmpty, queued.string("requestId") == revision else { return }
        if let replacement {
            guard queued["images"]?.items.isEmpty != false, turn.secondsLeft() == 0, !replacement.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
                  !queued.bool("interpretCommands") else { return }
            do { _ = try MessageDraft(text: replacement).combinedText() }
            catch { turn.failure = error.localizedDescription; return }
        }
        perform(SessionRequest(type: replacement == nil ? "message.unqueue" : "message.queue", sessionId: id,
                               text: replacement, afterRequestId: after, previousQueueId: revision,
                               interpretCommands: replacement == nil ? nil : false))
    }

    func perform(_ outgoing: SessionRequest) {
        turn.failure = nil
        turn.pending = outgoing
        transmit(outgoing)
    }

    // Keep multi-event commands on the ordered stream. A control continuation would
    // consume the first progress event, possibly after later messages had arrived.
    private func transmit(_ outgoing: SessionRequest) {
        guard let peer = controlPeer else { return }
        let epoch = generation
        Task { [weak self] in
            do {
                try await peer.request(outgoing)
                try await Task.sleep(for: .seconds(120))
            } catch { if Task.isCancelled { return } }
            guard let self, generation == epoch,
                  turn.pending?.requestId == outgoing.requestId || turn.cancelling == outgoing.requestId else { return }
            interruptTurn()
        }
    }

    func receiveTurn(_ event: WireValue) {
        let type = event.string("type")
        let key = event["requestId"]?.text
        turn.update(event["info"])
        if let key, turn.cancelling == key {
            if type == "request.failed" || type == "execution.cancel_ignored" { turn.cancelling = nil }
            if type == "request.failed" { turn.failure = event.string("error") }
            return
        }
        if let sent = turn.pending, key == sent.requestId {
            switch type {
            case "request.failed", "execution.cancelled":
                if let text = sent.text, sent.previousQueueId == nil || sent.previousQueueId == "" {
                    position.composition.prepend(turn.submitted ?? MessageDraft(text: text))
                }
                if sent.type == "message.retract" { turn.withdrawal = nil }
                if sent.type == "message.send" { turn.cancelling = nil }
                if let delay = event["retryAfterMs"]?.integer { turn.reserve(delay) }
                turn.failure = type == "request.failed" ? event.string("error") : "Message cancelled before creation."
            case "mode.updated" where sent.type == "mode.set":
                attachedInSlop = event.string("mode") == "slop"
            case "session.created", "message.accepted":
                guard sent.type == "message.send" || sent.type == "flow.resume" else { return }
                turn.withdrawal = nil
                if let ms = event["retractMs"]?.integer, ms > 0 {
                    let deadline = ContinuousClock.now + .milliseconds(min(5000, ms))
                    turn.withdrawal = Withdrawal(send: sent, draft: turn.submitted ?? MessageDraft(text: sent.text ?? ""), deadline: deadline)
                    Task { [weak turn] in
                        try await Task.sleep(until: deadline, clock: .continuous)
                        if turn?.withdrawal?.deadline == deadline && turn?.pending?.type != "message.retract" { turn?.withdrawal = nil }
                    }
                }
            case "message.queued" where sent.type == "message.queue":
                position.editRevision = nil
                position.editText = ""
                if let error = event["queueError"]?.text {
                    position.composition.prepend(turn.submitted ?? MessageDraft(text: sent.text ?? ""))
                    turn.failure = error
                } else if let continued = event["continued"]?.text {
                    live.output = ProvisionalOutput()
                    live.executing = true
                    live.turn = continued
                    turn.withdrawal = nil
                } else {
                    let images = (sent.images ?? []).map { image in
                        WireValue.object(["name": .string(image.name), "origin": .string(image.origin),
                                          "mime": .string(image.mime), "data": .string(image.data.base64EncodedString())])
                    }
                    live.queued = .object(["requestId": .string(sent.requestId), "text": .string(sent.text ?? ""),
                                           "images": .array(images), "interpretCommands": .boolean(sent.interpretCommands == true)])
                }
            case "message.unqueued" where sent.type == "message.unqueue":
                if let queued = live.queued, queued["requestId"]?.text == sent.previousQueueId {
                    position.restorePending(queued)
                    live.queued = nil
                }
            case "message.retracted" where sent.type == "message.retract":
                if let queued = live.queued { position.restorePending(queued) }
                if let draft = turn.withdrawal?.draft { position.composition.prepend(draft) }
            case "compaction.started": turn.summary = "Compaction"; return
            case "recap.started": turn.summary = "Conversation Recap"; return
            case "compaction.progress":
                let attempt = event["attempt"]?.integer ?? 1
                turn.summary = attempt > 1 ? "Compaction \(attempt) / \(event["limit"]?.integer ?? 3)" : "Compaction"
                return
            case "recap.completed", "recap.cancelled", "compaction.completed", "compaction.cancelled": break
            default: return
            }
            turn.pending = nil
            turn.submitted = nil
        }
        switch type {
        case "recap.started": turn.summary = "Conversation Recap"
        case "recap.completed", "recap.cancelled": turn.summary = nil; turn.cancelling = nil
        case "request.failed" where turn.summary != nil && turn.pending == nil:
            turn.summary = nil
            turn.cancelling = nil
        case "message.accepted", "session.created":
            if !showImplementation { position.undone.removeAll() }
            if key == nil { turn.withdrawal = nil }
            turn.notice = nil
            turn.retry = nil
        case "execution.retry":
            guard let retry = event["retry"], let attempt = retry["attempt"]?.integer, attempt > 0 else { turn.retry = nil; return }
            let delay = retry["seconds"]?.integer ?? 0
            let when = delay > 0 ? "in \(delay)s" : "now"
            turn.retry = "\(retry.string("reason")) · Retry \(attempt) / \(retry["limit"]?.integer ?? 10) \(when)"
        case "execution.completed", "execution.cancelled", "execution.failed", "message.retracted":
            turn.cancelling = nil
            turn.retry = nil
            if type == "message.retracted" || event["continued"] != nil { turn.withdrawal = nil }
            if let error = event["queueError"]?.text { turn.failure = error }
            if type == "execution.failed" { turn.failure = event.string("error") }
            if type == "execution.cancelled" { turn.notice = "Execution cancelled. Completed changes may remain." }
        case "compaction.started", "compaction.progress":
            let attempt = event["attempt"]?.integer ?? 1
            turn.summary = attempt > 1 ? "Compaction \(attempt) / \(event["limit"]?.integer ?? 3)" : "Compaction"
        case "compaction.completed", "compaction.failed", "compaction.cancelled":
            turn.summary = nil
            if !event.bool("automatic") { turn.cancelling = nil }
            if type == "compaction.failed" { turn.failure = event.string("error") }
        default: break
        }
    }
}
