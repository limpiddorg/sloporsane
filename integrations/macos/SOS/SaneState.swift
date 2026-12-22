import Foundation

enum SanePace: String, CaseIterable {
    case everything, stepByStep = "step_by_step"
    var label: String { self == .everything ? "Everything" : "Step by step" }
}

struct SaneDefaults: Equatable {
    var reviewFirst: Bool
    var pace: SanePace

    init(_ store: UserDefaults = .standard) {
        reviewFirst = store.bool(forKey: "implementation.reviewFirst")
        pace = SanePace(rawValue: store.string(forKey: "implementation.pace") ?? "") ?? .everything
    }

    func save(to store: UserDefaults = .standard) {
        store.set(reviewFirst, forKey: "implementation.reviewFirst")
        store.set(pace.rawValue, forKey: "implementation.pace")
    }
}

struct SaneObjective {
    let versions: [WireValue]
    let index: Int
    let updated: Bool
    var id: String { versions[index].string("id") }
    var title: String { updated ? "Objective plan · updated" : "Objective plan" }

    init?(info: WireValue, message: String, browsing: String? = nil) {
        guard let turn = info["objective_plan_turns"]?.items.first(where: { $0.string("message_id") == message }),
              let plans = info["objective_plans"]?.items,
              let original = plans.firstIndex(where: { !$0.string("id").isEmpty && $0.string("id") == turn.string("objective_id") }) else { return nil }
        versions = plans
        index = plans.firstIndex { $0["id"]?.text == browsing && !$0.string("id").isEmpty } ?? original
        updated = turn.bool("updated")
    }

    static func branch(for objective: String, in info: WireValue) -> String? {
        info["implementation_branches"]?.items.first { $0.string("objective_id") == objective && !$0.string("id").isEmpty }?["id"]?.text
    }
}

extension SkillInput {
    var invocation: WireValue { .object(["name": .string(name), "input": .string(input)]) }
}

enum SaneCommand: Equatable {
    case auto(SanePace), plan, chat(String, [SkillInput] = []), accept(SanePace), resume, state

    var type: String {
        switch self {
        case .auto: "implementation.auto_plan"
        case .plan, .chat: "message.send"
        case .accept: "implementation.start"
        case .resume: "implementation.resume"
        case .state: "implementation.state"
        }
    }

    func fields(session: String) -> [String: WireValue] {
        switch self {
        case .plan:
            return ["mode": .string("sane"), "implementation_request": .boolean(true), "text": .string("Implementation plan request")]
        case .chat(let text, let skills):
            var fields: [String: WireValue] = ["mode": .string("sane"), "text": .string(text)]
            if !skills.isEmpty { fields["skills"] = .array(skills.map(\.invocation)) }
            return fields
        case .auto(let pace), .accept(let pace): return ["sessionId": .string(session), "pace": .string(pace.rawValue)]
        case .state, .resume: return ["sessionId": .string(session)]
        }
    }

    var sendsMessage: Bool {
        switch self {
        case .plan, .chat, .auto: true
        default: false
        }
    }
}

struct SaneOpening {
    let objective: String
    let branch: String?
    let defaults: SaneDefaults

    init?(objective: String, info: WireValue, defaults: SaneDefaults) {
        guard !objective.isEmpty, !info.bool("implementation_view"),
              info["objective_plans"]?.items.contains(where: { $0.string("id") == objective }) == true else { return nil }
        self.objective = objective
        branch = SaneObjective.branch(for: objective, in: info)
        guard branch != nil || info.string("active_implementation_id").isEmpty else { return nil }
        self.defaults = defaults
    }

    func request(parent: String) -> SessionRequest {
        SessionRequest(type: branch == nil ? "implementation.open" : "implementation.view", sessionId: parent, branchId: branch)
    }

    // Only a freshly opened, matching branch may consume the launch intent. A
    // restored attachment, archive or previous implementation never generates.
    func firstCommand(session: String, info: WireValue) -> SaneCommand? {
        guard branch == nil, !session.isEmpty, info.bool("implementation_view"), !info.bool("implementation_archive"),
              !info.bool("implementation_execution"), !info.bool("auto_plan_pending"),
              info.string("active_implementation_id") == session,
              SaneObjective.branch(for: objective, in: info) == session else { return nil }
        return defaults.reviewFirst ? .plan : .auto(defaults.pace)
    }
}

struct SaneRun {
    let value: WireValue
    var steps: [WireValue] { value["steps"]?.items ?? [] }
    var definitions: [WireValue] { value["plan"]?["steps"]?.items ?? [] }
    var status: String { value.string("status") }
    var work: Int? { value["work_step"]?.integer }
    var review: Int? { value["review_step"]?.integer }
    var version: Int { value["version_count"]?.integer ?? 1 }
    var running: Bool { status == "running" }
    var interrupted: Bool { status == "interrupted" || status == "failed" }
    var built: Bool {
        !steps.isEmpty && steps.count == definitions.count && steps.allSatisfy { $0["whole"]?.bool("complete") == true }
    }
    var finished: Bool {
        status == "completed" && built && review == steps.count && steps.allSatisfy { $0["whole"]?.bool("reviewed") == true }
    }

    static func progress(_ step: WireValue) -> Int {
        step["substeps"]?.items.count { $0.bool("finalized") || $0.bool("unnecessary") || $0.bool("complete") } ?? 0
    }
}

enum SaneSelection: Hashable {
    case plan, step(Int), substep(Int, Int), validation(Int), conclusion

    var stepIndex: Int? {
        switch self {
        case .step(let i), .substep(let i, _), .validation(let i): i
        case .plan, .conclusion: nil
        }
    }
}

struct SaneState {
    struct PastVersion {
        let index: Int
        let revision: Int
        var selection = SaneSelection.plan
        var run: SaneRun?
    }

    var opening: SaneOpening?
    var pending: (id: String, command: SaneCommand)?
    var pace = SaneDefaults().pace
    var retryAuto: SanePace?
    var preview: HistoryPage?
    var readingDiscussion = false
    var selection = SaneSelection.plan
    // Discussion preview unmounts construction. Keep the inspected version here,
    // independently of the live cursor, until the reader switches branches.
    var revisions: [Int] = []
    var past: PastVersion?
    var inspection: SaneSelection {
        get { past?.selection ?? selection }
        set {
            if past == nil { selection = newValue }
            else { past?.selection = newValue }
        }
    }
    var activeSince: ContinuousClock.Instant?
    var loading: Bool { pending?.command == .state }
    var busy: Bool { pending != nil || opening != nil }

    mutating func switchVersion(_ index: Int?) {
        guard let index else { past = nil; return }
        guard revisions.indices.contains(index) else { return }
        past = PastVersion(index: index, revision: revisions[index])
    }

    mutating func update(_ next: SaneRun, previous: SaneRun?, archive: Bool, now: ContinuousClock.Instant = .now) {
        activeSince = nil
        if !archive, next.running, let elapsed = next.value["active_duration_ms"]?.integer, elapsed >= 0 {
            activeSince = now - .milliseconds(elapsed)
        }
        if archive {
            if previous == nil { selection = .step(0) }
            return
        }
        if previous == nil {
            if next.finished { selection = .conclusion }
            else if next.running || next.interrupted { selection = .step(next.work ?? 0) }
            else { selection = .step(next.review ?? 0) }
        } else if previous?.version != next.version || (next.status == "revising" && previous?.status != "revising") {
            selection = .step(next.review ?? 0)
        } else if let old = previous?.review, let current = next.review, current > old {
            // Only the daemon's confirmed import advances the review cursor.
            if next.finished { selection = .conclusion }
            else if next.steps.indices.contains(current) { selection = .step(current) }
        } else if case .validation(let i) = selection, !next.value.string("proposed_rework").isEmpty {
            selection = .step(i)
        }
    }
}
