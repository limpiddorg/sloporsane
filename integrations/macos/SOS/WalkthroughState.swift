import Foundation
import Observation

struct WalkthroughRevision: Decodable, Hashable {
    let id, version: Int64
    let scope, base, head: String
    let created: Int64
    let compatible: Bool

    var fields: [String: WireValue] { ["id": .integer(id), "version": .integer(version)] }
    var range: String {
        let end = scope == "snapshot" ? "Local edits" : String(head.prefix(7)) + (scope == "range" ? "" : " + local snapshot")
        return "\(base.prefix(7)) → \(end)"
    }
    var label: String {
        let kind = scope == "snapshot" ? "Local snapshot" : scope == "range" ? "Commit range" : "Walkthrough"
        return "\(kind) · \(version > 1 ? "Update · " : "")#\(id) v\(version)"
    }

    static func date(_ seconds: Int64) -> String {
        seconds > 0 ? Date(timeIntervalSince1970: TimeInterval(seconds)).formatted(date: .abbreviated, time: .shortened) : "Date unavailable"
    }
}

struct WalkthroughCommit: Decodable, Equatable {
    let hash, subject, date: String
}

struct WalkthroughListing: Decodable {
    let repository, branch: String
    let tip, start: WalkthroughCommit?
    var entries: [WalkthroughRevision]
    var updates: [WalkthroughRevision] { entries.filter { $0.compatible && $0.scope == "range" } }
}

struct WalkthroughRange {
    enum Scope { case range, snapshot, update(WalkthroughRevision) }
    let start: WalkthroughCommit?
    let end: WalkthroughCommit
    let previous: WalkthroughRevision?
    var snapshot: Bool { previous == nil && start == nil }
    var base: String { previous?.base ?? start?.hash ?? end.hash }
    var fields: [String: WireValue] {
        if snapshot { return ["scope": .string("snapshot")] }
        var result = previous?.fields ?? ["base": .string(base)]
        result["scope"] = .string("range")
        result["end"] = .string(end.hash)
        return result
    }
}

// sosd samples a single ancestry path. A gap counts commits before its point,
// not extra commits to load or add to the daemon's preview totals.
struct WalkthroughGraph {
    struct Point: Equatable {
        let commit: WalkthroughCommit
        let gap: Int
        let canStart, canEnd: Bool
    }
    let target: String
    let points: [Point]
    let start, end: Int
    let previous: Int?

    init?(_ value: WireValue?, range: WalkthroughRange, head: String) {
        guard let target = value?["target"]?.text, let rows = value?["points"]?.items, (1...5).contains(rows.count) else { return nil }
        let hashes = rows.map { $0.string("hash") }
        guard hashes.last == head, !hashes.contains(""), Set(hashes).count == hashes.count,
              let start = hashes.firstIndex(of: range.base), let end = hashes.firstIndex(of: range.end.hash), start <= end else { return nil }
        let previous = range.previous.flatMap { hashes.firstIndex(of: $0.head) }
        if range.previous != nil {
            guard let previous, start < previous, previous < end else { return nil }
        }
        var points = [Point]()
        for (index, row) in rows.enumerated() {
            guard let gap = row["gap"]?.integer, gap >= 0, index > 0 || gap == 0,
                  let subject = row["subject"]?.text, let date = row["date"]?.text else { return nil }
            let commit = WalkthroughCommit(hash: hashes[index], subject: subject, date: date)
            points.append(Point(commit: commit, gap: gap,
                canStart: range.start != nil && previous == nil && index != start && commit.hash != head,
                canEnd: !range.snapshot && index > (previous ?? start) && index != end))
        }
        self.target = target
        self.points = points
        self.start = start
        self.end = end
        self.previous = previous
    }
}

struct WalkthroughPreview: Decodable {
    struct Conversation: Decodable {
        let title: String
        let date: Int64
        let activities: Int
    }
    let head, branch, base, end, confirmation: String
    let commits, files: Int
    let unchanged: Bool
    let conversations: [Conversation]
    var canGenerate: Bool { !confirmation.isEmpty && files > 0 && !unchanged }
}

@MainActor @Observable
final class WalkthroughState {
    enum Endpoint { case start, end }
    private enum Operation {
        case explain(SlopTurn), list, history, preview, generate, open(WalkthroughRevision)
    }
    private var pending: (id: String, operation: Operation)?
    private var deadline: Task<Void, Never>?
    private(set) var explanations = [SlopTurn: SlopResult]()
    private(set) var listing: WalkthroughListing?
    private(set) var selection: WalkthroughRange?
    private(set) var preview: WalkthroughPreview?
    private(set) var graph: WalkthroughGraph?
    private(set) var document: WalkthroughDocument?
    private(set) var endpoint: Endpoint?
    private(set) var commits = [WalkthroughCommit]()
    private(set) var more = false
    private var search = ""
    var presented = false
    var error: String?
    var busy: Bool { pending != nil }
    var generating: Bool { if case .generate = pending?.operation { return true }; return false }

    func explain(_ turn: SlopTurn, in reader: SessionReader) {
        guard reader.page?.session.id == turn.session, reader.page?.records.contains(where: { $0.explainableTurn == turn.id }) == true else { return }
        if case .ready = explanations[turn] { return }
        send(reader, .explain(turn), ["sessionId": .string(turn.session), "turnId": .string(turn.id)])
    }

    func load(_ reader: SessionReader) {
        guard !busy else { return }
        listing = nil
        document = nil
        selection = nil
        preview = nil
        graph = nil
        endpoint = nil
        commits.removeAll()
        search = ""
        send(reader, .list, ["action": .string("list"), "scope": .string("range")])
    }

    func select(_ scope: WalkthroughRange.Scope, in reader: SessionReader) {
        guard !busy, document == nil, let listing, let tip = listing.tip else { return }
        switch scope {
        case .range:
            guard let start = listing.start else { return }
            selection = WalkthroughRange(start: start, end: tip, previous: nil)
        case .snapshot:
            selection = WalkthroughRange(start: nil, end: tip, previous: nil)
        case .update(let previous):
            guard listing.updates.contains(previous) else { return }
            selection = WalkthroughRange(start: nil, end: tip, previous: previous)
        }
        refresh(reader)
    }

    func history(_ field: Endpoint, in reader: SessionReader, query: String = "", older: Bool = false) {
        guard !busy, let tip = listing?.tip, let selection, !selection.snapshot,
              field != .start || selection.previous == nil else { return }
        if older {
            guard more, endpoint == field else { return }
        } else {
            search = query.trimmingCharacters(in: .whitespacesAndNewlines)
            commits.removeAll()
            more = false
        }
        endpoint = field
        var fields: [String: WireValue] = ["action": .string("history"), "query": .string(search),
            "base": .string(tip.hash), "offset": .integer(Int64(commits.count))]
        if field == .end { fields["after"] = .string(selection.previous?.head ?? selection.base) }
        send(reader, .history, fields)
    }

    func endSearch() {
        guard !busy else { return }
        endpoint = nil
        error = nil
    }

    func choose(_ commit: WalkthroughCommit, in reader: SessionReader) {
        guard let endpoint, commits.contains(commit) else { return }
        choose(commit, for: endpoint, in: reader)
    }

    func choose(_ point: WalkthroughGraph.Point, for field: Endpoint, in reader: SessionReader) {
        guard endpoint == nil, graph?.points.contains(point) == true,
              field == .start ? point.canStart : point.canEnd else { return }
        choose(point.commit, for: field, in: reader)
    }

    private func choose(_ commit: WalkthroughCommit, for endpoint: Endpoint, in reader: SessionReader) {
        guard !busy, reader.canChangeHistory, let tip = listing?.tip, let current = selection, !current.snapshot else { return }
        if endpoint == .start {
            guard commit.hash != tip.hash, current.previous == nil else { return }
            selection = WalkthroughRange(start: commit, end: tip, previous: nil)
        } else {
            selection = WalkthroughRange(start: current.start, end: commit, previous: current.previous)
        }
        endSearch()
        refresh(reader)
    }

    func refresh(_ reader: SessionReader) {
        guard !busy, let selection else { return }
        preview = nil
        graph = nil
        var fields = selection.fields
        fields["action"] = .string("preview")
        send(reader, .preview, fields)
    }

    func generate(_ reader: SessionReader) {
        guard !busy, let selection, endpoint == nil, let preview, preview.canGenerate else { return }
        var fields = selection.fields
        fields["action"] = .string(selection.previous == nil ? "generate" : "update")
        fields["confirmation"] = .string(preview.confirmation)
        self.preview = nil
        graph = nil
        send(reader, .generate, fields)
    }

    func open(_ revision: WalkthroughRevision, in reader: SessionReader) {
        guard !busy, listing?.entries.contains(revision) == true else { return }
        var fields = revision.fields
        fields["action"] = .string("open")
        send(reader, .open(revision), fields)
    }

    private func send(_ reader: SessionReader, _ operation: Operation, _ fields: [String: WireValue]) {
        guard !busy, reader.canChangeHistory, let peer = reader.controlPeer else { return }
        let id = UUID().uuidString
        pending = (id, operation)
        let type: String
        if case .explain(let turn) = operation {
            explanations[turn] = .loading
            type = "changes.explain"
        } else {
            error = nil
            type = "walkthrough"
        }
        let epoch = reader.generation
        deadline = Task { [weak self, weak reader] in
            guard reader?.generation == epoch, !Task.isCancelled else { return }
            do {
                try await peer.sendCommand(type, fields, requestId: id)
                // The provider can take up to ten minutes, much longer than an ordinary control request.
                try await Task.sleep(for: .seconds(610))
                throw ConnectionIssue(type == "changes.explain" ? "No explanation received. Try again." :
                    "No reply. Check saved versions before generating again.")
            } catch {
                guard !Task.isCancelled, self?.pending?.id == id else { return }
                self?.receive(.object(["requestId": .string(id), "type": .string("request.failed"),
                                       "error": .string(error.localizedDescription)]))
            }
        }
    }

    func receive(_ event: WireValue) {
        guard let request = pending, request.id == event["requestId"]?.text else { return }
        deadline?.cancel()
        deadline = nil
        pending = nil
        let type = event.string("type")
        do {
            if type == "request.failed" { throw ConnectionIssue(event["error"]?.text ?? "The daemon refused this request.") }
            if case .explain(let turn) = request.operation {
                let text = event.string("text")
                guard type == "changes.explained", event.string("sessionId") == turn.session,
                      event.string("turnId") == turn.id, !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
                      text.utf8.count <= 8000 else { throw ConnectionIssue("No matching explanation received. Try again.") }
                explanations[turn] = .ready(MessageBlock.parse(text))
                return
            }
            guard type == "walkthrough.result" else { throw ConnectionIssue.invalidFrame }
            try apply(request.operation, event)
        } catch {
            if case .explain(let turn) = request.operation { explanations[turn] = .failed(error.localizedDescription) }
            else { self.error = error.localizedDescription }
        }
    }

    private func apply(_ operation: Operation, _ event: WireValue) throws {
        func decode<T: Decodable>(_ value: WireValue?) throws -> T {
            guard let value else { throw ConnectionIssue.invalidFrame }
            return try JSONDecoder().decode(T.self, from: JSONEncoder().encode(value))
        }
        let stale = ConnectionIssue("History changed. Reload the walkthrough list and review your selection.")
        switch operation {
        case .explain: break
        case .list: listing = try decode(event)
        case .history:
            guard event["head"]?.text == listing?.tip?.hash else { throw stale }
            let page: [WalkthroughCommit] = try decode(event["commits"])
            commits += page
            more = event.bool("more") && !page.isEmpty
        case .preview:
            guard let selection, let value = event["preview"], let head = listing?.tip?.hash, value["head"]?.text == head,
                  value["branch"]?.text == listing?.branch, value.string("base") == selection.base,
                  value.string("end") == selection.end.hash else { throw stale }
            // Oversized ranges still carry an editable graph, never a confirmation.
            graph = WalkthroughGraph(value["graph"], range: selection, head: head)
            if let message = value["error"]?.text { throw ConnectionIssue(message) }
            preview = try decode(value)
        case .open, .generate:
            let saved: WalkthroughDocument = try decode(event["document"])
            guard saved.id > 0, saved.version > 0 else { throw ConnectionIssue.invalidFrame }
            if case .open(let requested) = operation {
                guard saved.id == requested.id, saved.version == requested.version, saved.base == requested.base,
                      saved.head == requested.head, saved.revision.scope == requested.scope else { throw stale }
            } else {
                guard let selection, saved.base == selection.base, saved.branch == listing?.branch,
                      saved.head == selection.end.hash, saved.scope == (selection.snapshot ? "snapshot" : "range") else { throw stale }
                if let previous = selection.previous {
                    guard saved.id == previous.id, saved.version - 1 == previous.version else { throw stale }
                } else if saved.version != 1 { throw stale }
                // Allow Previous followed by Next before returning to the refreshed list.
                listing?.entries.insert(saved.revision, at: 0)
            }
            document = saved
            preview = nil
            selection = nil
        }
    }
}
