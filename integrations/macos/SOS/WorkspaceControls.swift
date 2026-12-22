import Foundation
import Observation

struct Checkout: Identifiable {
    let row: WireValue
    var id: String { row.string("path") }
    var branch: String { row["branch"]?.text?.replacingOccurrences(of: "refs/heads/", with: "", options: .anchored) ?? "Detached HEAD" }
    var selectable: Bool {
        row.bool("selectable") && !row.bool("primary") && !row.bool("external") && !row.bool("locked")
    }
    var status: String {
        [("current", "Current"), ("primary", "Primary"), ("opened", "Open in another session"),
         ("external", "External"), ("locked", "Git locked"), ("dirty", "Uncommitted changes")]
            .compactMap { row.bool($0.0) ? $0.1 : nil }.joined(separator: " · ")
    }
}

struct RemovalPreview {
    let confirmation: String
    let targets: [Checkout]
    let primary: Checkout
    let conversations: [WireValue]
    let changed: Bool
    let requiresLoss: Bool
    var deleteSessions = false
    var confirmingLoss = false
    var needsLossConsent: Bool { requiresLoss || deleteSessions }

    init(_ event: WireValue, paths: [String]) throws {
        guard event.string("type") == "worktree.previewed", !event.string("confirmation").isEmpty,
              let primary = event["primary"], !primary.string("path").isEmpty,
              let targets = event["targets"]?.items.map(Checkout.init), targets.map(\.id) == paths,
              case .array(let sessions) = event["conversations"], case .boolean(let loss) = event["requiresLoss"]
        else { throw ConnectionIssue.invalidFrame }
        self.primary = Checkout(row: primary)
        self.targets = targets
        confirmation = event.string("confirmation")
        conversations = sessions
        requiresLoss = loss || targets.contains { $0.row.bool("dirty") } || sessions.contains { $0.bool("remove") }
        changed = event.bool("changed")
    }
}

@MainActor @Observable
final class WorkspaceControls {
    let peer: DaemonConnection
    let offer: WorktreeOffer?
    let sessionID: String?
    let initialSlop: Bool
    private(set) var slop: Bool
    private(set) var busy = false
    private(set) var workspace = ""
    private(set) var repositoryLabel: String?
    private(set) var entries: WireValue = .null
    private(set) var trees: [Checkout] = []
    private(set) var sizes: WireValue = .null
    private(set) var finished = false
    var error: String?
    var path = ""
    var selected = Set<String>()
    var preview: RemovalPreview?
    private var scan: Task<Void, Never>?
    private var closed = false
    private var restoreMode = false
    var launchTask: Task<Void, Never>?
    var onMove: ((String, String, String) -> Void)?
    var onRemoving: ((Bool) -> Void)?
    var onClosed: (() -> Void)?
    var report: ((String) -> Void)?

    init(peer: DaemonConnection, sessionID: String? = nil, slop: Bool = false, offer: WorktreeOffer? = nil) {
        self.peer = peer
        self.sessionID = sessionID
        self.slop = slop
        initialSlop = slop
        self.offer = offer
    }

    func run(_ operation: @escaping @MainActor () async throws -> Void) {
        guard !busy, !closed else { return }
        busy = true
        error = nil
        Task {
            do { try await operation() }
            catch {
                self.error = error.localizedDescription
                if closed { report?(error.localizedDescription) }
            }
            busy = false
            if closed { finish() }
        }
    }

    func close() {
        guard !closed else { return }
        closed = true
        scan?.cancel()
        if !busy { finish() }
    }

    private func finish() {
        // A dismissed sheet must not interrupt an accepted mutation or reopen on a late preview.
        let task = launchTask
        launchTask = nil
        Task {
            defer { task?.cancel(); onClosed?() }
            if restoreMode && task == nil {
                do { try await setMode(slop: false) }
                catch { report?("Could not restore Sane. Reconnect before using this session.") }
            }
        }
    }

    func setMode(slop: Bool) async throws {
        let mode = slop ? "slop" : "sane"
        let event = try await peer.control("mode.set", ["mode": .string(mode)])
        guard event.string("type") == "mode.updated", event.string("mode") == mode else { throw ConnectionIssue.invalidFrame }
        self.slop = slop
        restoreMode = slop && !initialSlop
    }

    static func repositoryLabel(_ event: WireValue, workspace: String) throws -> String? {
        guard event.string("type") == "workspace.info", event.string("workspace") == workspace else {
            throw ConnectionIssue("Workspace changed. Reopen the manager.")
        }
        let repository = event.string("repository")
        guard !repository.isEmpty, !event.string("branch").isEmpty else { return nil }
        return "\(repository) · \(Checkout(row: event).branch)"
    }

    func load() async throws {
        // Omitting the path asks this peer for its current canonical directory.
        let current = try await peer.control("workspace.browse")
        try show(current)
        workspace = path
        guard !closed else { return }
        let event = try await peer.control("workspace.info")
        repositoryLabel = try Self.repositoryLabel(event, workspace: workspace)
    }

    func browse(_ directory: String, creating name: String? = nil) async throws {
        guard directory.hasPrefix("/") else { throw ConnectionIssue("Enter an absolute directory path.") }
        var fields: [String: WireValue] = ["path": .string(directory)]
        if let name {
            guard slop else { throw ConnectionIssue("Creating folders requires Slop.") }
            fields["name"] = .string(name)
        }
        let event = try await peer.control(name == nil ? "workspace.browse" : "workspace.mkdir", fields)
        try show(event)
    }

    private func show(_ event: WireValue) throws {
        guard event.string("type") == "workspace.entries", event.string("path").hasPrefix("/") else { throw ConnectionIssue.invalidFrame }
        entries = event
        path = event.string("path")
    }

    func list() async throws {
        let event = try await peer.control("worktree.list")
        guard event.string("type") == "worktree.listed", event.string("workspace") == workspace,
              event["sessionId"]?.text == sessionID else { throw ConnectionIssue("Workspace changed. Reopen the manager.") }
        trees = event["worktrees"]?.items.map(Checkout.init) ?? []
        selected.removeAll()
        measure()
    }

    private func measure() {
        guard !closed else { return }
        scan?.cancel()
        sizes = .null
        scan = Task {
            var fields: [String: WireValue] = ["progressive": .boolean(true)]
            if let offer { fields["cleanup"] = .string(offer.cleanup) }
            do {
                repeat {
                    let reply = try await peer.control("worktree.sizes", fields)
                    try Task.checkCancellation()
                    sizes = reply
                    fields["scan"] = reply["scan"]
                } while fields["scan"] != nil
            } catch { if !Task.isCancelled { self.error = error.localizedDescription } }
        }
    }

    func space(_ paths: [String]) -> String {
        let values = paths.compactMap { sizes["sizes"]?[$0]?.integer }
        guard !values.isEmpty else { return sizes["scan"] != nil || sizes["sizes"] == nil ? "Measuring…" : "Unavailable" }
        let estimated = Set((sizes["cached"]?.strings ?? []) + (sizes["partial"]?.strings ?? []))
        let prefix = values.count != paths.count || !estimated.isDisjoint(with: paths) ? "≈" : ""
        let bytes = values.reduce(0.0) { $0 + Double($1) }
        return prefix + (bytes >= 1e9 ? String(format: "%.2f GB", bytes / 1e9) : String(format: "%.1f MB", bytes / 1e6))
    }

    func move(_ action: String, to value: String) async throws {
        guard action == "workspace.switch" || (slop && ["worktree.create", "worktree.switch"].contains(action))
        else { throw ConnectionIssue("Worktree actions require Slop.") }
        let event = try await peer.control(action, [action == "worktree.create" ? "name" : "path": .string(value)])
        let id = event.string("sessionId")
        guard event.string("type") == "worktree.switched", !id.isEmpty, sessionID == nil || sessionID == id,
              event.string("workspace").hasPrefix("/") else { throw ConnectionIssue.invalidFrame }
        workspace = event.string("workspace")
        // A newly named draft reattaches on a fresh peer; the original peer closes here.
        if sessionID == nil { restoreMode = false }
        onMove?(id, workspace, event.string("configuration_workspace"))
        finished = true
    }

    func review() async throws {
        let paths = offer?.paths ?? trees.filter { $0.selectable && selected.contains($0.id) }.map(\.id)
        guard slop, !paths.isEmpty, offer != nil || paths.count == selected.count else {
            throw ConnectionIssue("Select unprotected worktrees in Slop.")
        }
        var fields: [String: WireValue] = ["paths": .array(paths.map(WireValue.string))]
        if let offer {
            fields["cleanup"] = .string(offer.cleanup)
            measure()
        }
        let event = try await peer.control("worktree.preview", fields)
        if !closed { preview = try RemovalPreview(event, paths: paths) }
    }

    func confirm() async throws {
        guard slop, let plan = preview else { return }
        if plan.needsLossConsent && !plan.confirmingLoss {
            preview?.confirmingLoss = true
            return
        }
        let paths = plan.targets.map(\.id)
        var fields: [String: WireValue] = ["paths": .array(paths.map(WireValue.string)),
            "confirmation": .string(plan.confirmation), "deleteSessions": .boolean(plan.deleteSessions)]
        if plan.confirmingLoss { fields["acceptLoss"] = .boolean(true) }
        if let offer { fields["cleanup"] = .string(offer.cleanup) }
        preview = nil
        onRemoving?(true)
        defer { onRemoving?(false) }
        let event = try await peer.control("worktree.remove", fields)
        if event.string("type") == "worktree.previewed" {
            if !closed { preview = try RemovalPreview(event, paths: paths) }
            else { report?("Worktree risks changed. Review the selection again. Nothing was deleted.") }
            return
        }
        guard event.string("type") == "worktree.deleted", let count = event["deleted"]?.integer else { throw ConnectionIssue.invalidFrame }
        selected.removeAll()
        trees = event["worktrees"]?.items.map(Checkout.init) ?? []
        if !event.string("error").isEmpty { throw ConnectionIssue(event.string("error")) }
        report?("Deleted \(count) worktree(s). Git branches were retained.")
        finished = true
    }
}
