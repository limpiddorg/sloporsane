import Foundation
import Observation

struct AgentKey: Hashable {
    let turn: String
    let child: String
}

struct AgentSummary {
    let snapshot: WireValue
    let received = ContinuousClock.now
    var turn: String { snapshot.string("turn") }
    var items: [WireValue] { snapshot["items"]?.items ?? [] }
    func item(_ id: String) -> WireValue? { items.first { $0.string("id") == id } }
    func seconds(_ row: WireValue) -> Int {
        let elapsed = row.bool("running") ? received.duration(to: .now).components.seconds : 0
        return (row["duration_ms"]?.integer ?? 0) / 1000 + Int(elapsed)
    }
}

struct AgentDrawer: Identifiable {
    let summary: AgentSummary
    let group: WireValue
    let items: [WireValue]
    var id: String { summary.turn + ":" + group.string("after") }
    var roots: [WireValue] { items.filter { $0.string("parentId").isEmpty } }
}

struct SideThread: Identifiable {
    let transfer: String
    let header: WireValue
    let messages: [HistoryRecord]
    var id: String { header.string("id") }
    var running: Bool { header.string("status") == "running" }
    var anchor: String { header.string("anchor") }
    var pageAnchor: String { header.string("pageAnchor").isEmpty ? anchor : header.string("pageAnchor") }
}

// The control reply and the completed thread transfer can reach the main actor in either order.
struct AsideReveal {
    let previousTransfer: String?
    var accepted: String?
}

private struct SideTransfer {
    let id: String
    let header: WireValue
    let count: Int
    var messages: [HistoryRecord] = []
    var bytes = Data()
    var received = 0
    var part = 0

    mutating func append(_ chunk: WireValue) throws {
        guard messages.count < count, chunk["messageIndex"]?.integer == messages.count,
              chunk["partIndex"]?.integer == part, part < 4096, case let .boolean(last) = chunk["last"],
              let data = chunk["data"]?.text, !data.isEmpty, bytes.count + data.utf8.count <= JSONLines.limit,
              received + data.utf8.count <= 48 * 1024 * 1024 else { throw ConnectionIssue.invalidFrame }
        bytes.append(contentsOf: data.utf8)
        received += data.utf8.count
        part += 1
        if last {
            messages.append(try JSONDecoder().decode(HistoryRecord.self, from: bytes))
            part = 0
            bytes.removeAll(keepingCapacity: false)
        }
    }
}

@MainActor @Observable
final class ConversationBranches {
    var summaries: [String: AgentSummary] = [:]
    var expandedRoots = Set<AgentKey>()
    var expandedParents = Set<AgentKey>()
    var reading: AgentKey?
    var transcript: [HistoryRecord] = []
    var fetchedRevision: Int?
    var fetchingRevision: Int?
    var threads: [SideThread] = []
    var expandedThread: String?
    var revealing: AsideReveal?
    var threadHistory: String?
    var scrollThread: String?
    var composing = false
    var sending: String?
    var retries: [String: String] = [:]
    @ObservationIgnored private var transfer: SideTransfer?

    var active: WireValue? {
        guard let reading else { return nil }
        return summaries[reading.turn]?.item(reading.child)
    }
    var running: Bool { threads.contains(where: \.running) || sending != nil || revealing != nil }

    func cancelReveal() {
        revealing = nil
        scrollThread = nil
    }

    func update(_ snapshot: WireValue?) {
        guard let snapshot, !snapshot.string("turn").isEmpty else { return }
        let summary = AgentSummary(snapshot: snapshot)
        summaries[summary.turn] = summary
    }

    func install(_ records: [HistoryRecord]) {
        let turns = Set(records.compactMap { $0.subsessions?["turn"]?.text })
        summaries = summaries.filter { turns.contains($0.key) || $0.key == reading?.turn }
        for record in records { update(record.subsessions) }
    }

    func drawers(after id: String, records: [HistoryRecord]) -> [AgentDrawer] {
        var result: [AgentDrawer] = []
        for summary in summaries.values {
            if let drawers = summary.snapshot["drawers"]?.items {
                for group in drawers where group.string("after") == id {
                    let ids = Set(group["ids"]?.strings ?? [])
                    result.append(AgentDrawer(summary: summary, group: group, items: summary.items.filter { ids.contains($0.string("id")) }))
                }
            } else if let start = records.firstIndex(where: { $0.id == summary.turn }),
                      records.dropFirst(start + 1).prefix(while: { $0.role != "user" }).first(where: { $0.role == "activity" })?.id == id {
                result.append(AgentDrawer(summary: summary, group: summary.snapshot, items: summary.items))
            }
        }
        return result.filter { !$0.roots.isEmpty }
    }

    func back() {
        reading = nil
        transcript.removeAll()
        fetchedRevision = nil
        fetchingRevision = nil
    }

    func receive(_ event: WireValue) throws {
        let key = event.string("requestId")
        switch event.string("type") {
        case "btw.started":
            guard transfer == nil, !key.isEmpty, let branch = event["branch"], !branch.string("id").isEmpty,
                  event["session"]?.string("id") == event.string("sessionId"),
                  let count = event["messageCount"]?.integer, (0...4096).contains(count) else { throw ConnectionIssue.invalidFrame }
            transfer = SideTransfer(id: key, header: branch, count: count)
        case "btw.chunk":
            guard transfer?.id == key else { throw ConnectionIssue.invalidFrame }
            try transfer?.append(event)
        case "btw.finished":
            guard let transfer, transfer.id == key, transfer.count == event["messageCount"]?.integer,
                  transfer.part == 0, transfer.messages.count == transfer.count else { throw ConnectionIssue.invalidFrame }
            self.transfer = nil
            guard !transfer.header.bool("review") else { return }
            let thread = SideThread(transfer: key, header: transfer.header, messages: transfer.messages)
            if let index = threads.firstIndex(where: { $0.id == thread.id }) { threads[index] = thread }
            else { threads.append(thread) }
            if !thread.running { retries[thread.id] = nil }
        case "btw.retry":
            let retry = event["retry"]
            let attempt = retry?["attempt"]?.integer ?? 0
            retries[event.string("branchId")] = attempt > 0 ? "Retry \(attempt) · \(retry?["seconds"]?.integer ?? 0)s" : nil
        default: break
        }
    }
}

extension SessionReader {
    func readAgent(_ key: AgentKey) {
        guard ready, branches.summaries[key.turn]?.item(key.child) != nil else { return }
        branches.cancelReveal()
        branches.back()
        branches.reading = key
        loadAgent()
    }

    func loadAgent() {
        guard canNavigate, let key = branches.reading, let revision = branches.active?["revision"]?.integer,
              branches.fetchedRevision != revision, let session = page?.session.id else { return }
        branches.fetchingRevision = revision
        submit(SessionRequest(type: "session.subsession", sessionId: session, anchor: key.turn, groupId: key.child,
                              offset: branches.transcript.count))
    }

    func loadThreads() {
        guard discussion, let peer = controlPeer, let id = page?.session.id else { return }
        let epoch = generation
        Task {
            do { _ = try await peer.control("btw.list", ["sessionId": .string(id)]) }
            catch { if generation == epoch { turn.failure = error.localizedDescription } }
        }
    }

    var canSendAside: Bool {
        discussion && page != nil && !turn.busy && turn.secondsLeft() == 0 && !preparingPreview && preview == nil &&
            branches.reading == nil && branches.sending == nil && branches.revealing == nil && branches.threadHistory == nil
    }

    func sendAsideCommand(_ input: String) {
        let draft = position.composition
        guard canSendAside, !position.readingFiles, !draft.literal else { return }
        do {
            guard draft.files.isEmpty else { throw ConnectionIssue("BTW accepts text only. Remove attachments before sending.") }
            _ = try draft.combinedText()
            let command = try AsideCommand(input)
            sendAside(command.branch, text: command.text, command: draft)
        } catch { turn.failure = error.localizedDescription }
    }

    func sendAside(_ branch: String = "") {
        guard let text = position.asides[branch], !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              branch.isEmpty || branches.threads.contains(where: { $0.id == branch && !$0.running }) else { return }
        sendAside(branch, text: text, command: nil)
    }

    private func sendAside(_ branch: String, text: String, command: MessageDraft?) {
        guard canSendAside, let id = page?.session.id, let peer = controlPeer else { return }
        branches.sending = branch
        branches.revealing = AsideReveal(previousTransfer: branches.threads.first { $0.id == branch }?.transfer)
        turn.failure = nil
        turn.withdrawal = nil
        let epoch = generation, origin = position, owner = branches
        func current() -> Bool { ready && generation == epoch && owner === branches && origin === position && page?.session.id == id }
        Task {
            defer { owner.sending = nil }
            guard current() else { return }
            do {
                var fields: [String: WireValue] = ["sessionId": .string(id), "text": .string(text)]
                if !branch.isEmpty { fields["branchId"] = .string(branch) }
                let result = try await peer.control("btw.send", fields)
                guard current() else { return }
                let allocated = result.string("branchId")
                guard result.string("type") == "btw.accepted", result.string("sessionId") == id,
                      !allocated.isEmpty, branch.isEmpty || allocated == branch else { throw ConnectionIssue.invalidFrame }
                if let command {
                    if position.composition == command { position.draft = ""; position.selection = NSRange(location: 0, length: 0) }
                } else {
                    if position.asides[branch] == text { position.asides[branch] = nil }
                    branches.composing = false
                }
                turn.update(result["info"])
                guard branches.revealing != nil else { return }
                branches.expandedThread = allocated
                branches.revealing?.accepted = allocated
                revealAside()
            } catch {
                guard current() else { return }
                branches.revealing = nil
                turn.failure = error.localizedDescription
            }
        }
    }
}
