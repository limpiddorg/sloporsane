import Foundation
import Observation

struct FlowDefinition: Decodable, Identifiable, Sendable {
    struct Node: Decodable, Identifiable, Sendable {
        let id: String
        let name: String
        let input: Bool?
        let notify: Bool?
    }

    let id: String
    let name: String
    let version: Int?
    let stages: [[Node]]
    var agents: [Node] { stages.flatMap { $0 }.filter { $0.input != true } }
    var title: String { name + (version.flatMap { $0 > 0 ? " v\($0)" : nil } ?? "") }
}

struct FlowTask: Decodable, Identifiable, Sendable {
    let id: String
    let flowId: String
    let request: String
    let version: Int?
    let status: String
    var label: String { status == "no runs" ? "No jobs" : status.capitalized }
}

struct FlowJob: Decodable, Identifiable, Sendable {
    let id: String
    let flowId: String
    let taskId: String
    let agentId: String
    let agentName: String
    let sessionId: String
    let anchor: String?
    let status: String
    let output: String
    let parents: [String]
    let runNumber: Int?
    let flowVersion: Int?
    let manual: Bool?
    private let notification: Bool?
    private let resumable: Bool?
    private let deletable: Bool?

    private enum CodingKeys: String, CodingKey {
        case id, flowId, taskId, agentId, agentName, sessionId, anchor, status, output, parents, runNumber, flowVersion, manual
        case notification = "unread", resumable = "canResume", deletable = "canDelete"
    }

    var title: String {
        let number = runNumber.flatMap { $0 > 0 ? String($0) : nil } ?? taskId
        let version = flowVersion.flatMap { $0 > 0 ? " · Flow v\($0)" : nil } ?? ""
        return "\(agentName) #\(number)" + version + (manual == true ? " · Manual" : "")
    }
    var running: Bool { status == "running" }
    var failed: Bool { status == "failure" || status == "error" }
    var unread: Bool { notification == true && (failed || status == "success") }
    var canResume: Bool { resumable == true && failed && !sessionId.isEmpty }
    var canDelete: Bool { deletable == true && (failed || status == "success") }
    var label: String { status == "error" ? "Execution error" : status.capitalized }

    // The initial request may be outside the visible history window after a resume.
    func matchesFork(_ job: FlowJob) -> Bool {
        guard let anchor, !anchor.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              !anchor.hasPrefix("steer_"), !sessionId.isEmpty else { return false }
        return id == job.id && flowId == job.flowId && sessionId == job.sessionId && anchor == job.anchor
    }
}

enum FlowCondition: Decodable, Sendable {
    struct Group: Decodable, Sendable {
        let op: String
        let children: [FlowCondition]
        let satisfied: Bool
    }

    struct Result: Decodable, Sendable {
        let name: String
        let event: String
        let received: Int
        let count: Int
        let satisfied: Bool
    }

    struct Timer: Decodable, Sendable {
        let durationSeconds: Int32
        let deadlineMs: Int64
        let serverNowMs: Int64
        let satisfied: Bool

        // The daemon, not a local clock reaching zero, decides whether the condition is satisfied.
        func remaining(after elapsed: Duration) -> Int {
            guard !satisfied else { return 0 }
            let parts = elapsed.components
            let seconds = Double(parts.seconds) + Double(parts.attoseconds) / 1e18
            let remaining = (Double(deadlineMs) - Double(serverNowMs)) / 1000 - max(0, seconds)
            return Int(max(0, min(Double(durationSeconds), ceil(remaining))))
        }
    }

    case group(Group), result(Result), timer(Timer)

    private enum Keys: CodingKey { case children, timerId, agentId }

    init(from decoder: Decoder) throws {
        let keys = try decoder.container(keyedBy: Keys.self)
        if keys.contains(.children) { self = .group(try Group(from: decoder)) }
        else if keys.contains(.timerId) { self = .timer(try Timer(from: decoder)) }
        else if keys.contains(.agentId) { self = .result(try Result(from: decoder)) }
        else { throw ConnectionIssue.invalidFrame }
    }
}

struct FlowQueue: Decodable, Sendable {
    let flowId: String
    let agentId: String
    let sourceId: String?
    var runIds: [String]
    let agentName: String?
    let version: Int?
    let provider: String?
    let hint: String?
    let trigger: FlowCondition.Group?
    let canTrigger: Bool?

    var triggerable: Bool {
        canTrigger == true && trigger?.satisfied == false && !flowId.isEmpty && !agentId.isEmpty &&
            agentName?.isEmpty == false && (version ?? 0) > 0 && provider?.isEmpty == false &&
            !runIds.isEmpty && !runIds.contains("") && Set(runIds).count == runIds.count
    }
}

struct FlowSnapshot: Decodable, Sendable {
    let flows: [FlowDefinition]
    let tasks: [FlowTask]
    let runs: [FlowJob]
    let queues: [FlowQueue]
    let batches: [FlowQueue]?

    // Explicit batches also appear in compatibility queues. A result can be
    // waiting at several receivers, so only deduplicate within one receiver.
    func waiting(in flowId: String) -> [FlowQueue] {
        let groups = (batches ?? []).filter { $0.flowId == flowId }
        var displayed: [String: Set<String>] = [:]
        for group in groups { displayed[group.agentId, default: []].formUnion(group.runIds) }
        return groups + queues.filter { $0.flowId == flowId }.compactMap { queue in
            var row = queue
            row.runIds.removeAll { displayed[row.agentId]?.contains($0) == true }
            return row.runIds.isEmpty ? nil : row
        }
    }

    // A resumed job retains its ID. Never delete a replacement verdict using an older confirmation.
    func canDelete(_ job: FlowJob) -> Bool {
        job.canDelete && runs.contains { current in
            current.id == job.id && current.canDelete && current.flowId == job.flowId && current.taskId == job.taskId &&
                current.agentId == job.agentId && current.sessionId == job.sessionId && current.flowVersion == job.flowVersion &&
                current.status == job.status && current.output == job.output
        }
    }

    func canTrigger(_ batch: FlowQueue) -> Bool {
        guard batch.triggerable, let batches else { return false }
        let matches = batches.filter { $0.flowId == batch.flowId && $0.agentId == batch.agentId && $0.runIds == batch.runIds }
        guard matches.count == 1, let current = matches.first, current.triggerable, current.version == batch.version,
              current.provider == batch.provider, current.agentName == batch.agentName else { return false }
        let ids = Set(batch.runIds)
        return runs.filter { ids.contains($0.id) && $0.flowId == batch.flowId && ($0.status == "success" || $0.status == "failure") }.count == ids.count
    }

    func confirmsTrigger(_ batch: FlowQueue) -> Bool {
        let consumed = Set(batch.runIds)
        guard !(batches ?? []).contains(where: { $0.flowId == batch.flowId && $0.agentId == batch.agentId &&
            !consumed.isDisjoint(with: $0.runIds) }) else { return false }
        return runs.contains { $0.flowId == batch.flowId && $0.agentId == batch.agentId && $0.manual == true &&
            $0.parents == batch.runIds && $0.flowVersion == batch.version }
    }

    func confirmsDeletion(_ job: FlowJob) -> Bool {
        !runs.contains { $0.id == job.id } && tasks.contains { $0.flowId == job.flowId && $0.id == job.taskId }
    }

    static func decode(_ bytes: Data) throws -> Self {
        let decoding = macPerformance.beginInterval("Flow catalog", id: macPerformance.makeSignpostID())
        defer { macPerformance.endInterval("Flow catalog", decoding) }
        let value = try JSONDecoder().decode(Self.self, from: bytes)
        func valid(_ ids: [String]) -> Bool { !ids.contains("") && Set(ids).count == ids.count }
        guard valid(value.flows.map(\.id)), valid(value.tasks.map(\.id)), valid(value.runs.map(\.id)),
              valid(value.runs.map(\.sessionId).filter { !$0.isEmpty }),
              value.flows.allSatisfy({ valid($0.agents.map(\.id)) }) else { throw ConnectionIssue.invalidFrame }
        return value
    }
}

struct FlowTransfer {
    let requestId: String
    let minimumRevision: UInt64
    private var data = Data()
    private var part = 0
    private var finished = false

    init(requestId: String, minimumRevision: UInt64 = 0) {
        self.requestId = requestId
        self.minimumRevision = minimumRevision
    }

    mutating func receive(_ event: WireValue) throws -> Data? {
        guard !finished, event.string("requestId") == requestId else { throw ConnectionIssue.invalidFrame }
        switch event.string("type") {
        case "flow.chunk":
            guard event["partIndex"]?.integer == part, part < 4096,
                  let fragment = event["data"]?.text, !fragment.isEmpty, fragment.utf8.count < 256 * 1024,
                  data.count + fragment.utf8.count <= 48 * 1024 * 1024 else { throw ConnectionIssue.invalidFrame }
            data.append(contentsOf: fragment.utf8)
            part += 1
            return nil
        case "flow.state":
            if let state = event["state"] {
                guard part == 0, event["parts"] == nil else { throw ConnectionIssue.invalidFrame }
                finished = true
                return try JSONEncoder().encode(state)
            }
            guard part > 0, event["parts"]?.integer == part else { throw ConnectionIssue.invalidFrame }
            finished = true
            return data
        default: throw ConnectionIssue.invalidFrame
        }
    }
}

@MainActor @Observable
final class FlowCatalog {
    private(set) var snapshot: FlowSnapshot?
    private(set) var scope = UUID()
    private(set) var receivedAt = ContinuousClock.now
    private(set) var supportsTriggers = false
    private(set) var supportsTimers = false
    var jobs: [FlowJob] { snapshot?.runs ?? [] }
    private(set) var failure: String?
    private(set) var busy = false
    private var peer: DaemonConnection?
    private var revision: UInt64?
    private var latest: UInt64 = 0
    @ObservationIgnored private var transfer: FlowTransfer?
    @ObservationIgnored private var task: Task<Void, Never>?
    @ObservationIgnored private var onSuccess: (() -> Void)?
    @ObservationIgnored private var confirmation: ((FlowSnapshot) -> Bool)?

    var ready: Bool { peer != nil && !busy && revision == latest }

    func start(_ peer: DaemonConnection) {
        stop()
        self.peer = peer
        refresh()
    }

    func stop() {
        finish()
        scope = UUID()
        supportsTriggers = false
        supportsTimers = false
        peer = nil
        snapshot = nil
        revision = nil
        latest = 0
    }

    func refresh() { request("flow.list", [:]) }

    func invalidate(_ revision: String) {
        guard peer != nil, let next = UInt64(revision), next > latest else { return }
        latest = next
        if !busy { refresh() }
    }

    func submit(_ flowId: String, request text: String, accepted: (() -> Void)? = nil) {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard ready, !trimmed.isEmpty, snapshot?.flows.contains(where: { $0.id == flowId }) == true else { return }
        request("flow.submit", ["flowId": .string(flowId), "request": .string(trimmed)], accepted: accepted)
    }

    func acknowledge(_ job: FlowJob) {
        guard ready, job.unread, jobs.contains(where: { $0.id == job.id && $0.unread && $0.sessionId == job.sessionId }) else { return }
        request("flow.read", ["runId": .string(job.id)])
    }

    func triggerConfirmed(_ batch: FlowQueue, scope: UUID, accepted: (() -> Void)? = nil) {
        guard ready, scope == self.scope, supportsTriggers, snapshot?.canTrigger(batch) == true else { return }
        request("flow.trigger", ["flowId": .string(batch.flowId), "agentId": .string(batch.agentId),
                                 "runIds": .array(batch.runIds.map(WireValue.string))],
                confirmation: { $0.confirmsTrigger(batch) }, accepted: accepted)
    }

    func deleteConfirmed(_ jobs: [FlowJob], scope: UUID, accepted: (() -> Void)? = nil) {
        guard ready, scope == self.scope, let first = jobs.first, let snapshot,
              Set(jobs.map(\.id)).count == jobs.count,
              jobs.allSatisfy({ $0.flowId == first.flowId && $0.agentId == first.agentId && snapshot.canDelete($0) }) else { return }
        deleteNext(jobs[...], accepted: accepted)
    }

    // The protocol deletes one job at a time. Stop on the first refusal or changed result.
    private func deleteNext(_ remaining: ArraySlice<FlowJob>, accepted: (() -> Void)?) {
        guard let job = remaining.first else { accepted?(); return }
        if !ready {
            // A watch event overtook the previous confirmation. Recheck against the latest state.
            request("flow.list", [:], accepted: { [weak self] in self?.deleteNext(remaining, accepted: accepted) })
            return
        }
        guard snapshot?.canDelete(job) == true else {
            failure = "The selected jobs changed. Review the remaining selection."
            return
        }
        request("flow.delete", ["runId": .string(job.id)], confirmation: { $0.confirmsDeletion(job) }) { [weak self] in
            self?.deleteNext(remaining.dropFirst(), accepted: accepted)
        }
    }

    private func request(_ type: String, _ fields: [String: WireValue], confirmation: ((FlowSnapshot) -> Bool)? = nil,
                         accepted: (() -> Void)? = nil) {
        guard let peer, !busy else { return }
        let id = UUID().uuidString
        transfer = FlowTransfer(requestId: id, minimumRevision: latest)
        onSuccess = accepted
        self.confirmation = confirmation
        busy = true
        failure = nil
        task = Task { [weak self] in
            do {
                try await peer.sendCommand(type, fields, requestId: id)
                try await Task.sleep(for: .seconds(60))
                throw ConnectionIssue("No confirmation. Refresh Flows before trying again.")
            } catch {
                guard !Task.isCancelled, self?.transfer?.requestId == id else { return }
                self?.revision = nil
                self?.finish(error.localizedDescription)
            }
        }
    }

    func receive(_ event: WireValue) {
        guard let id = event["requestId"]?.text, transfer?.requestId == id,
              let minimumRevision = transfer?.minimumRevision else { return }
        if event.string("type") == "request.failed" {
            let message = event["error"]?.text ?? "The daemon refused this Flow request."
            finish(message)
            if latest > minimumRevision { refresh(); failure = message }
            return
        }
        do {
            guard let bytes = try transfer?.receive(event) else { return }
            guard let number = event["flowRevision"]?.integer, let next = UInt64(exactly: number),
                  next >= minimumRevision else { throw ConnectionIssue.invalidFrame }
            let receipt = ContinuousClock.now
            let triggers = event["info"]?.bool("flow_triggers") == true
            let timers = event["info"]?.bool("flow_timers") == true
            // Decode a potentially multipart workspace snapshot away from the UI.
            task?.cancel()
            task = Task { [weak self] in
                let decoded = await Task.detached { try FlowSnapshot.decode(bytes) }.result
                guard let self, !Task.isCancelled, transfer?.requestId == id else { return }
                guard case .success(let value) = decoded else { invalid(); return }
                guard confirmation?(value) != false else {
                    revision = nil
                    finish("The daemon did not confirm the requested change. Refresh Flows before trying again.")
                    return
                }
                // A watch event can overtake a large reply. Skip that obsolete
                // snapshot and issue just one read for all intervening changes.
                if next >= latest {
                    snapshot = value
                    receivedAt = receipt
                    supportsTriggers = triggers
                    supportsTimers = timers
                    revision = next
                    latest = next
                }
                let accepted = onSuccess
                finish(failure)
                accepted?()
                if latest > next && !busy { refresh() }
            }
        } catch { invalid() }
    }

    private func invalid() {
        revision = nil
        finish("Incomplete Flow state. Refresh before trying again.")
    }

    private func finish(_ message: String? = nil) {
        task?.cancel()
        task = nil
        transfer = nil
        onSuccess = nil
        confirmation = nil
        busy = false
        failure = message
    }
}
