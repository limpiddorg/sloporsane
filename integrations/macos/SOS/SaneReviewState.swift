import Foundation
import Observation

struct SaneReviewContext {
    let run: SaneRun
    let step: Int
    let session: String
    let archive: Bool
    var built: WireValue { run.steps[step] }
    var parts: [WireValue] { built["substeps"]?.items ?? [] }
    var titles: [WireValue] { run.definitions[step]["substeps"]?.items ?? [] }
    var revision: Int { run.value["revision"]?.integer ?? -1 }
    var planning: Bool { run.review == step && run.value.bool("revision_planning") }
    var proposed: Bool { !run.value.string("proposed_rework").isEmpty }
    var plan: String { run.value.string("proposed_plan_markdown") }
    var preparing: Bool { run.status == "revising" }
    var branch: String { planning ? run.value.string("revision_branch") : built.string("review_branch") }
    var draftKey: String { "\(session)/\(planning ? "plan" : "step")/\(built.string("identity"))/\(step)" }
    var eligible: Bool {
        !archive && revision >= 0 && run.review == step &&
            run.steps.firstIndex(where: { $0["whole"]?.bool("reviewed") != true }) == step &&
            (built["whole"]?.bool("complete") == true || (preparing && proposed))
    }
    var canValidate: Bool { eligible && !preparing && !proposed && !planning }
    var canImport: Bool { canValidate && !parts.isEmpty && parts.count == titles.count }
    var hasSavedReview: Bool {
        !branch.isEmpty && !planning && (built["whole"]?.bool("reviewed") == true || (archive && !built.string("review_end").isEmpty))
    }
    var files: [SnapshotChange] { SnapshotChange.files(built) }
    var positionKey: String {
        let version = run.status == "archived" ? "past-\(revision)" : "live-\(run.version)"
        return "\(session)/\(version)/\(step)"
    }

    init?(session: String, implementation: WireValue, step: Int, archive: Bool) {
        let run = SaneRun(value: implementation)
        guard !session.isEmpty, run.steps.indices.contains(step), run.definitions.indices.contains(step) else { return nil }
        self.session = session
        self.run = run
        self.step = step
        self.archive = archive || run.status == "archived"
    }

    enum Action {
        case mark(Int), validate, accept, decline, cancel
        case ask(String, [SkillInput], SnapshotChange?, Int)
    }

    func command(_ action: Action, responding: Bool, decisionPending: Bool = false) -> SaneReviewCommand? {
        guard eligible else { return nil }
        // A later step can be waiting for input while the read-only review continues.
        if decisionPending {
            switch action {
            case .ask, .cancel: break
            case .mark, .validate, .accept, .decline: return nil
            }
        }
        var fields: [String: WireValue] = ["sessionId": .string(session), "revision": .integer(Int64(revision))]
        let type: String
        switch action {
        case .mark(let index):
            guard canValidate, parts.indices.contains(index), !parts[index].bool("unnecessary"),
                  parts[index]["diffs"]?.items.isEmpty == false else { return nil }
            type = parts[index].bool("reviewed") ? "implementation.unvalidate" : "implementation.validate"
            fields["step"] = .integer(Int64(step))
            fields["substep"] = .integer(Int64(index))
        case .validate:
            guard canImport, !responding else { return nil }
            type = "implementation.validate"
            fields["step"] = .integer(Int64(step))
            fields["substep"] = .integer(Int64(parts.count))
        case .accept:
            guard proposed, !responding else { return nil }
            type = !plan.isEmpty && !planning && !preparing ? "implementation.revision.open" : "implementation.rework"
        case .decline:
            guard proposed, !responding, !preparing else { return nil }
            type = "implementation.rework.reject"
        case .cancel:
            guard responding else { return nil }
            type = "implementation.review.cancel"
        case .ask(let text, let skills, let file, let hunk):
            guard !responding, !preparing, !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
                  skills.count <= 6, !planning || skills.isEmpty else { return nil }
            type = planning ? "implementation.revision.review" : "implementation.review"
            fields["text"] = .string(text)
            if !planning {
                fields["step"] = .integer(Int64(step))
                fields["substep"] = .integer(Int64(file?.substep ?? parts.count))
                if let file {
                    guard SnapshotChange.files(built).contains(file), (0..<max(1, file.hunks)).contains(hunk) else { return nil }
                    fields["path"] = .string(file.path)
                    if file.hunks > 0 { fields["hunk"] = .integer(Int64(hunk)) }
                }
                if !skills.isEmpty { fields["skills"] = .array(skills.map(\.invocation)) }
            }
        }
        return SaneReviewCommand(type: type, fields: fields, draftKey: draftKey)
    }
}

struct SaneReviewCommand {
    let id = UUID().uuidString
    let type: String
    let fields: [String: WireValue]
    let draftKey: String
}

struct SaneReviewThread {
    let session: String
    let branch: WireValue
    var records: [WireValue] = []
    var running: Bool { branch.string("status") == "running" }

    func frozen(for context: SaneReviewContext) -> SaneReviewThread? {
        guard context.archive, context.hasSavedReview, session == context.session,
              branch.string("id") == context.branch, branch.bool("review"), !branch.bool("revision_planning") else { return nil }
        var saved = records
        let boundary = context.built.string("review_end")
        if !boundary.isEmpty {
            guard let last = records.firstIndex(where: { $0.string("id") == boundary }) else { return nil }
            saved = Array(records[...last])
        }
        // Never project a later error or running status into an immutable version.
        return SaneReviewThread(session: session, branch: .object(["id": .string(context.branch), "status": .string("archived")]), records: saved)
    }
}

// Only review transfers enter this reader. Keep complete message objects, including
// compactions and tool evidence, in the same read-only format as archived Activity.
private struct ReviewTransfer {
    let id: String
    let count: Int
    var thread: SaneReviewThread
    var bytes = Data()
    var total = 0
    var part = 0

    mutating func append(_ event: WireValue) throws {
        guard thread.records.count < count, event["messageIndex"]?.integer == thread.records.count,
              event["partIndex"]?.integer == part, part < 4096, case let .boolean(last) = event["last"],
              let data = event["data"]?.text, !data.isEmpty, bytes.count + data.utf8.count <= JSONLines.limit,
              total + data.utf8.count <= 48 * 1024 * 1024 else { throw ConnectionIssue.invalidFrame }
        bytes.append(contentsOf: data.utf8)
        total += data.utf8.count
        part += 1
        if last {
            let record = try JSONDecoder().decode(WireValue.self, from: bytes)
            guard !record.string("id").isEmpty, !record.string("role").isEmpty else { throw ConnectionIssue.invalidFrame }
            thread.records.append(record)
            part = 0
            bytes.removeAll(keepingCapacity: false)
        }
    }
}

@MainActor @Observable
final class SaneReviewState {
    private var threads: [String: SaneReviewThread] = [:]
    @ObservationIgnored private var recentBranches: [String] = []
    private var awaitingBranch: String?
    private(set) var pending: SaneReviewCommand?
    @ObservationIgnored private var transfer: ReviewTransfer?
    @ObservationIgnored private var timeout: Task<Void, Never>?
    @ObservationIgnored var cache = SnapshotCache()
    var drafts: [String: String] = [:]
    private var positions: [String: SnapshotChange] = [:]
    private var hunks: [String: Int] = [:]
    var explain = false
    var error: String?
    var busy: Bool { pending != nil }

    func importing(_ context: SaneReviewContext) -> Bool {
        pending?.type == "implementation.validate" && pending?.draftKey == context.draftKey &&
            pending?.fields["substep"]?.integer == context.parts.count
    }

    func file(_ selection: SaneSelection, in context: SaneReviewContext) -> SnapshotChange? {
        guard case .substep(let step, let part) = selection, step == context.step else { return nil }
        let files = context.files
        if let file = positions["\(context.positionKey)/\(part)"], files.contains(file) { return file }
        return files.first { $0.substep == part }
    }

    func hunk(_ file: SnapshotChange, in context: SaneReviewContext) -> Int {
        min(hunks["\(context.positionKey)/\(file.substep)/\(file.path)"] ?? 0, max(0, file.hunks - 1))
    }

    func inspect(_ file: SnapshotChange, in context: SaneReviewContext, at index: Int? = nil) {
        guard context.files.contains(file) else { return }
        let key = "\(context.positionKey)/\(file.substep)"
        positions[key] = file
        if let index, (0..<max(1, file.hunks)).contains(index) { hunks["\(key)/\(file.path)"] = index }
    }

    func thread(_ context: SaneReviewContext) -> SaneReviewThread? {
        guard let thread = threads[context.branch], thread.session == context.session,
              thread.branch.bool("revision_planning") == context.planning,
              context.planning || thread.branch["review_step"]?.integer == context.step else { return nil }
        return context.archive ? thread.frozen(for: context) : thread
    }

    func responding(_ context: SaneReviewContext) -> Bool {
        awaitingBranch != nil || thread(context)?.running == true
    }

    func perform(_ action: SaneReviewContext.Action, context: SaneReviewContext, reader: SessionReader) {
        guard self === reader.reviewState, reader.page?.session.id == context.session, !reader.implementationArchive,
              reader.turn.info.string("active_implementation_id") == context.session, reader.showImplementation,
              !reader.sane.busy, !reader.sane.readingDiscussion, reader.request?.switchesImplementation != true,
              reader.live.implementation?["revision"]?.integer == context.revision,
              reader.live.implementation?["review_step"]?.integer == context.step,
              let peer = reader.controlPeer, let command = context.command(action, responding: responding(context), decisionPending: reader.decision != nil),
              begin(command) else { return }
        timeout = Task { [weak self, weak reader] in
            guard self === reader?.reviewState, self?.pending?.id == command.id else { return }
            do {
                try await peer.sendCommand(command.type, command.fields, requestId: command.id)
                try await Task.sleep(for: .seconds(120))
                guard self?.pending?.id == command.id else { return }
                self?.error = "No review confirmation. Check the implementation state before retrying."
            } catch {
                guard !Task.isCancelled, self?.pending?.id == command.id else { return }
                self?.error = error.localizedDescription
            }
            self?.pending = nil
        }
    }

    func begin(_ command: SaneReviewCommand) -> Bool {
        guard pending == nil else { return false }
        error = nil
        pending = command
        return true
    }

    func receive(_ event: WireValue) {
        let type = event.string("type"), request = event.string("requestId"), session = event.string("sessionId")
        if let command = pending, request == command.id, session.isEmpty || session == command.fields["sessionId"]?.text {
            if type == "request.failed" {
                error = event["error"]?.text ?? "The daemon refused this review action."
            } else if !session.isEmpty, type == command.type + ".accepted", let text = command.fields["text"]?.text,
                      let branch = event["branchId"]?.text, !branch.isEmpty {
                if drafts[command.draftKey] == text { drafts[command.draftKey] = nil }
                awaitingBranch = branch
            } else if type != "implementation.updated" || session.isEmpty || event["implementation"] == nil { return }
            timeout?.cancel()
            pending = nil
            return
        }
        if type == "btw.started", let branch = event["branch"], branch.bool("review"), !request.isEmpty,
           !session.isEmpty, event["session"]?.string("id") == session, !branch.string("id").isEmpty,
           let count = event["messageCount"]?.integer, (0...4096).contains(count) {
            transfer = ReviewTransfer(id: request, count: count, thread: SaneReviewThread(session: session, branch: branch))
        } else if request == transfer?.id, session == transfer?.thread.session {
            do {
                if type == "btw.chunk" { try transfer?.append(event) }
                if type == "btw.finished", let current = transfer {
                    guard current.part == 0, current.count == current.thread.records.count,
                          event["messageCount"]?.integer == current.count else { throw ConnectionIssue.invalidFrame }
                    let id = current.thread.branch.string("id")
                    if awaitingBranch == id { awaitingBranch = nil }
                    threads[id] = current.thread
                    recentBranches.removeAll { $0 == id }
                    recentBranches.append(id)
                    if recentBranches.count > 4, let oldest = recentBranches.firstIndex(where: { threads[$0]?.running != true }) {
                        threads[recentBranches.remove(at: oldest)] = nil
                    }
                    transfer = nil
                }
            } catch {
                transfer = nil
                self.error = "Incomplete review history. Reload the implementation to check its status."
            }
        }
    }
}
