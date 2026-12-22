import Foundation
import Observation

struct SessionAttention: Decodable, Equatable, Sendable {
    let agents: Int
    let elapsedMs: Int64?
    let reviewStep: Int?
    let eventId: String?
    var startedAt: Int64?

    private enum CodingKeys: CodingKey { case agents, elapsedMs, reviewStep, eventId }
}

struct SessionSummary: Decodable, Identifiable, Equatable, Sendable {
    let id: String
    let title: String
    var workspace: String
    let updatedAt: Int64
    let lastUserMessageAt: Int64?
    let lastOpenedAt: Int64?
    let pinned: Bool?
    let tags: [String]?
    let ephemeral: Bool?
    let unseenCompletion: Bool?
    let active_implementation_id: String?
    let discussion_id: String?
    let implementation_ids: [String]?
    let model: String?
    let mode: String?

    var label: String { title.isEmpty ? "Untitled conversation" : title }
    var lastSent: Int64 { lastUserMessageAt ?? updatedAt }

    // Match the web sidebar's ordered subsequence search, including accents.
    func matches(terms: [String], tags required: Set<String>) -> Bool {
        guard required.isEmpty || required.isSubset(of: tags ?? []) else { return false }
        guard !terms.isEmpty else { return true }
        let fields = [title, workspace].map(Self.normalized)
        return terms.allSatisfy { term in
            fields.contains { field in
                var rest = field[...]
                for letter in term {
                    guard let index = rest.firstIndex(of: letter) else { return false }
                    rest = rest[rest.index(after: index)...]
                }
                return true
            } || (tags ?? []).contains { $0.localizedStandardContains(term) }
        }
    }

    static func normalized(_ text: String) -> String {
        text.folding(options: [.diacriticInsensitive, .caseInsensitive], locale: nil)
    }
}

struct SessionActivity: Decodable, Equatable, Sendable {
    let openedBy: String?
    let working: Bool
    let waitingFor: String?
    let expiresInMs: Int?
}

struct WorktreeOffer: Decodable, Identifiable, Sendable {
    let cleanup: String
    let paths: [String]
    var id: String { cleanup }
}

struct CatalogEvent: Decodable, Sendable {
    let type: String
    let requestId: String?
    let sessionId: String?
    let sessions: [SessionSummary]?
    let activity: [String: SessionActivity]?
    let attention: [String: SessionAttention]?
    let catalogVersion: String?
    let unchanged: Bool?
    let catalogChanged: Bool?
    let flowRevision: UInt64?
    let error: String?
    let createdWorktrees: [WorktreeOffer]?
    let workspace: String?
}

struct CatalogSnapshot {
    private(set) var sessions: [SessionSummary] = []
    private(set) var version: String?
    private(set) var activity: [String: SessionActivity] = [:]
    private(set) var attention: [String: SessionAttention] = [:]
    private(set) var sampledAt = Date.now
    private(set) var flowRevision: UInt64?

    // A version is meaningful only alongside the precise list it describes.
    mutating func apply(_ event: CatalogEvent) -> Bool {
        if let activity = event.activity {
            self.activity = activity
            sampledAt = .now
        }
        if let revision = event.flowRevision { flowRevision = revision }
        if let sessions = event.sessions {
            self.sessions = sessions.sorted { $0.lastSent > $1.lastSent }
            version = event.catalogVersion
        }
        // Jobs have their own session IDs, but never appear in the discussion list.
        if let summaries = event.attention {
            let now = Int64(sampledAt.timeIntervalSince1970 * 1000)
            attention = summaries.mapValues { item in
                var row = item
                if let elapsed = row.elapsedMs, elapsed >= 0, elapsed <= now { row.startedAt = now - elapsed }
                return row
            }
        } else if event.type == "session.listed" || event.type == "sessions.changed" {
            attention = [:]
        }
        if event.sessions != nil { return true }
        if event.unchanged == true, let version, version == event.catalogVersion { return true }
        if event.type == "session.listed" || event.catalogChanged == true {
            version = nil
            return false
        }
        return true
    }
}

@MainActor @Observable
final class SessionCatalog {
    private(set) var snapshot = CatalogSnapshot()
    private(set) var ready = false
    private(set) var capabilities = Set<String>()
    private(set) var failure: String?
    private var offers: [WorktreeOffer] = []
    private var reviewingCleanup = false
    var nextOffer: WorktreeOffer? { reviewingCleanup ? nil : offers.first }
    var cleanupPeer: DaemonConnection? { client }

    func dismissOffer(_ offer: WorktreeOffer) {
        if nextOffer?.id == offer.id { offers.removeFirst() }
    }

    // All windows share one preview slot, including during mode restoration.
    func startCleanup(_ offer: WorktreeOffer) throws -> WorkspaceControls {
        guard let client, nextOffer?.id == offer.id, nextOffer?.paths == offer.paths else {
            throw ConnectionIssue("This cleanup is no longer available. Check the conversation list.")
        }
        offers.removeFirst()
        reviewingCleanup = true
        let controls = WorkspaceControls(peer: client, offer: offer)
        controls.onClosed = { [weak self] in
            if self?.client === client { self?.reviewingCleanup = false }
        }
        return controls
    }
    private var client: DaemonConnection?
    private var generation: UUID?
    private var listing: String?
    private var edits: [String: SessionRequest] = [:]
    private var batchEdits = Set<String>()
    private var readers: [UUID: (session: String, peer: DaemonConnection)] = [:]
    private var origins: [String: UUID] = [:]
    @ObservationIgnored private var timers: [String: Task<Void, Never>] = [:]

    func start(client: DaemonConnection, id: UUID, workspace: ConnectedWorkspace) {
        stop()
        self.client = client
        generation = id
        capabilities = workspace.capabilities
        refresh()
    }

    func stop() {
        generation = nil
        client = nil
        offers.removeAll()
        reviewingCleanup = false
        ready = false
        listing = nil
        if !edits.isEmpty || !batchEdits.isEmpty { failure = "Connection lost during an edit. Check the refreshed list before editing again." }
        edits.removeAll()
        batchEdits.removeAll()
        readers.removeAll()
        origins.removeAll()
        for timer in timers.values { timer.cancel() }
        timers.removeAll()
    }

    func refresh() {
        guard client != nil, listing == nil else { return }
        let request = SessionRequest(type: "session.list", watch: capabilities.contains("session_watch") ? true : nil,
                                     attention: capabilities.contains("session_attention") ? true : nil,
                                     catalogVersion: snapshot.version)
        listing = request.requestId
        submit(request)
    }

    func editable(_ id: String) -> Bool {
        ready && !batchEdits.contains(id) && snapshot.sessions.contains { $0.id == id } && !edits.values.contains { $0.sessionId == id } &&
            (snapshot.activity[id]?.openedBy == nil || readers.values.contains { $0.session == id })
    }

    func register(_ peer: DaemonConnection, session: String, id: UUID, workspace: UUID) {
        guard generation == workspace else { return }
        readers[id] = (session, peer)
    }

    func unregister(_ id: UUID) {
        guard readers.removeValue(forKey: id) != nil else { return }
        let interrupted = origins.filter { $0.value == id }
        guard !interrupted.isEmpty else { return }
        for key in interrupted.keys {
            timers.removeValue(forKey: key)?.cancel()
            edits[key] = nil
            origins[key] = nil
        }
        ready = false
        refresh()
        failure = "Connection lost during an edit. Check the refreshed list before editing again."
    }

    func canDelete(_ id: String) -> Bool {
        let status = snapshot.activity[id]
        return editable(id) && status?.openedBy == nil && status?.working != true && !readers.values.contains { $0.session == id }
    }

    func rename(_ id: String, title: String) {
        let value = title.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !value.isEmpty, editable(id) else { return }
        submit(SessionRequest(type: "session.rename", sessionId: id, title: value))
    }

    func setTags(_ id: String, text: String) {
        guard capabilities.contains("session_tags"), editable(id) else { return }
        submit(SessionRequest(type: "session.set_tags", sessionId: id, tags: Self.tags(text)))
    }

    static func tags(_ text: String) -> [String] {
        var seen = Set<String>()
        return text.lowercased().split(whereSeparator: \.isWhitespace).map(String.init).filter { seen.insert($0).inserted }
    }

    func preview(_ id: String) async throws -> String {
        guard ready, let client else { throw ConnectionIssue.disconnected }
        let reply = try await client.control("session.preview", ["sessionId": .string(id)])
        guard self.client === client, ready, reply.string("type") == "session.previewed",
              reply.string("sessionId") == id, let text = reply["text"]?.text else { throw ConnectionIssue.invalidFrame }
        return text
    }

    enum BatchEdit { case addTags([String]), delete }

    // Await each acknowledgement before advancing the selection. Never overwrite
    // tags read from an older catalog, or resend an unconfirmed deletion.
    func apply(_ edit: BatchEdit, to id: String, on connection: DaemonConnection) async throws {
        guard ready, client === connection else { throw ConnectionIssue.disconnected }
        let sender = readers.values.first { $0.session == id }?.peer ?? connection
        var fields: [String: WireValue] = ["sessionId": .string(id)]
        let command: String, response: String
        switch edit {
        case .addTags(let tags):
            guard editable(id), capabilities.contains("session_tags"), !tags.isEmpty else {
                throw ConnectionIssue("This conversation cannot be tagged right now.")
            }
            command = "session.add_tags"; response = "session.tagged"
            fields["tags"] = .array(tags.map(WireValue.string))
        case .delete:
            guard canDelete(id) else { throw ConnectionIssue("Close the conversation before deleting it.") }
            command = "session.delete"; response = "session.deleted"
        }
        batchEdits.insert(id)
        defer { if client === connection { batchEdits.remove(id) } }
        let reply = try await sender.control(command, fields)
        guard client === connection, reply.string("type") == response, reply.string("sessionId") == id else {
            throw ConnectionIssue.invalidFrame
        }
        if case .delete = edit {
            for item in reply["createdWorktrees"]?.items ?? [] {
                let key = item.string("cleanup"), paths = item["paths"]?.strings ?? []
                if !key.isEmpty && !paths.isEmpty { offers.append(WorktreeOffer(cleanup: key, paths: paths)) }
            }
        }
        if !capabilities.contains("session_watch") { refresh() }
    }

    func setPinned(_ id: String, pinned: Bool) {
        guard capabilities.contains("session_pins"), editable(id) else { return }
        submit(SessionRequest(type: "session.set_pinned", sessionId: id, pinned: pinned))
    }

    func deleteConfirmed(_ id: String) {
        guard canDelete(id) else { return }
        submit(SessionRequest(type: "session.delete", sessionId: id))
    }

    private func submit(_ request: SessionRequest) {
        guard let client, let generation else { return }
        let id = request.requestId
        // The daemon only accepts edits to an open discussion from a peer attached to it.
        let reader = readers.first { $0.value.session == request.sessionId }
        let sender = reader?.value.peer ?? client
        origins[id] = reader?.key ?? generation
        if request.sessionId != nil { edits[id] = request }
        failure = nil
        timers[id] = Task { [weak self] in
            do {
                try await sender.request(request)
                try await Task.sleep(for: .seconds(15))
            } catch { if Task.isCancelled { return } }
            guard let self, self.generation == generation, timers.removeValue(forKey: id) != nil else { return }
            if listing == id { listing = nil }
            origins[id] = nil
            if edits.removeValue(forKey: id) != nil { ready = false }
            failure = "No confirmation from the daemon. Refresh the list before trying again."
        }
    }

    func receive(_ event: CatalogEvent, id: UUID) {
        if event.type == "sessions.changed" {
            guard id == generation else { return }
        } else {
            guard let key = event.requestId, origins[key] == id, let timer = timers.removeValue(forKey: key) else { return }
            origins[key] = nil
            timer.cancel()
            let edit = edits.removeValue(forKey: key)
            if listing == key { listing = nil }
            if event.type == "request.failed" {
                failure = event.error ?? "The daemon refused this change. Refresh the list."
                return
            }
            if let edit {
                guard edit.sessionId == event.sessionId else { ready = false; refresh(); return }
                if edit.type == "session.delete", event.type == "session.deleted", id == generation {
                    offers += (event.createdWorktrees ?? []).filter { !$0.paths.isEmpty && !$0.cleanup.isEmpty }
                }
                if !capabilities.contains("session_watch") { refresh() }
                return
            }
            guard event.type == "session.listed" else { return }
        }
        let complete = snapshot.apply(event)
        if !complete {
            ready = false
            refresh()
        } else if event.sessions != nil || event.unchanged == true { ready = true }
    }

    func matching(_ query: String, unreadOnly: Bool, tags: Set<String> = []) -> [SessionSummary] {
        let terms = SessionSummary.normalized(query).split(whereSeparator: \.isWhitespace).map(String.init)
        return snapshot.sessions.filter { session in
            if unreadOnly && (session.unseenCompletion != true || snapshot.activity[session.id]?.openedBy != nil) { return false }
            return session.matches(terms: terms, tags: tags)
        }
    }
}
