import AppKit
import Observation

enum EnvironmentSection: String, CaseIterable {
    case providers = "Providers"
    case models = "Model & Context"
    case permissions = "Permissions"
    case agents = "Subsessions"
    case mcps = "MCP Servers"
}

struct ModelChoice: Identifiable, Hashable {
    struct ID: Hashable { let provider: String; let model: String }
    let id: ID
    let providerName: String
    let maximum: Int?
    let method: String

    init?(_ row: WireValue) {
        guard let provider = row["provider"]?.text, let model = row["model"]?.text, !model.isEmpty else { return nil }
        id = ID(provider: provider, model: model)
        providerName = row["provider_name"]?.text ?? provider
        maximum = row["max_context"]?.integer
        method = row.string("auth_method")
    }

    func valid(_ value: String) -> Bool {
        if value.isEmpty { return true }
        guard let requested = Int(value), requested >= 32768 else { return false }
        return requested <= (maximum ?? Int.max)
    }
}

struct AuthorizationPage {
    let url: URL
    let instructions: String

    init(_ event: WireValue) throws {
        guard let url = URL(string: event.string("url")), let host = url.host?.lowercased(), !host.isEmpty,
              url.user == nil, url.password == nil,
              url.scheme == "https" || (url.scheme == "http" && ["localhost", "127.0.0.1", "[::1]"].contains(host))
        else { throw ConnectionIssue("Invalid authorization address. Cancel and check the service configuration.") }
        self.url = url
        instructions = event.string("instructions")
    }
}

@MainActor @Observable
final class EnvironmentControls {
    let peer: DaemonConnection
    let local: Bool
    let sessionID: String?
    private weak var reader: SessionReader?
    var section: EnvironmentSection = .providers
    var info: WireValue = .null
    var error: String?
    var notice: String?
    private(set) var busy = false
    private(set) var operationRevision = 0
    private(set) var cancellation: String?
    var authorization: AuthorizationPage?
    private var operation: Task<Void, Never>?
    private var refreshPending = false
    private var closed = false
    private var selectingProvider = false
    private var selectionCancellation: Task<WireValue, Error>?
    private var depthDraft: String?
    var providers: [WireValue] = []
    var apiTypes = ["chat_completions"]
    var models: [ModelChoice] = []
    var catalogErrors: [String] = []
    var levels: [String] = []
    var policy: PermissionPolicy?
    var grants: [WireValue] = []
    var servers: [MCPServer] = []
    var challenge: MCPChallenge?

    init(peer: DaemonConnection, local: Bool, sessionID: String?, reader: SessionReader? = nil) {
        self.peer = peer
        self.local = local
        self.sessionID = sessionID
        self.reader = reader
    }

    func ask(_ type: String, _ fields: [String: WireValue] = [:]) async throws -> WireValue {
        guard !closed else { throw CancellationError() }
        let event = try await peer.control(type, fields)
        try Task.checkCancellation()
        guard !closed else { throw CancellationError() }
        if let snapshot = event["info"] {
            info = snapshot
            // control() consumes this reply. Only other viewers get session.updated.
            if let reader, reader.controlPeer === peer, reader.discussionID == sessionID, type != "provider.select" {
                reader.turn.update(snapshot)
            }
        }
        return event
    }

    func run(cancelWith: String? = nil, _ body: @escaping @MainActor () async throws -> Void) {
        guard !busy, !closed else { return }
        operationRevision += 1
        error = nil
        notice = nil
        busy = true
        cancellation = cancelWith
        operation = Task {
            do { try await body() }
            catch {
                guard !Task.isCancelled else { return }
                self.error = error.localizedDescription
                if authorization != nil, let command = cancellation { _ = try? await peer.control(command) }
            }
            if !Task.isCancelled { finish() }
        }
    }

    private func finish() {
        operation = nil
        busy = false
        authorization = nil
        cancellation = nil
        if refreshPending { refreshPending = false; refresh() }
    }

    func cancel() {
        guard let command = cancellation else { return }
        cancellation = nil
        if selectingProvider {
            // Discovery is cancellable, but a committed selection already detached the
            // conversation. Keep listening for provider.selected if it won the race.
            notice = "Cancelling provider selection…"
            selectionCancellation = Task { [peer] in try await peer.control(command) }
            return
        }
        operation?.cancel()
        authorization = nil
        operation = Task {
            do { _ = try await peer.control(command); refreshPending = true }
            catch { self.error = error.localizedDescription }
            finish()
        }
    }

    func close() {
        closed = true
        if cancellation != nil { cancel() } else { operation?.cancel() }
    }

    func refresh(force: Bool = false) {
        if busy { refreshPending = true; return }
        switch section {
        case .providers: run { try await self.loadProviders() }
        case .models: run(cancelWith: "model.cancel") { try await self.loadModels(force: force) }
        case .permissions: run { try await self.loadPermissions() }
        case .agents: run { _ = try await self.ask("permissions.get") }
        case .mcps: run { try await self.loadMCPs() }
        }
    }

    func loadProviders() async throws {
        let event = try await ask("provider.list")
        providers = event["providers"]?.items ?? []
        apiTypes = event["custom_provider_api_types"]?.strings ?? ["chat_completions"]
    }

    func selectProvider(_ id: String, onSelected: @escaping () -> Void) {
        run(cancelWith: "auth.cancel") { [self] in
            guard providers.contains(where: { $0.selfID == id && $0.bool("connected") }) else {
                throw ConnectionIssue("Connect this provider before selecting it.")
            }
            selectingProvider = true
            defer { selectingProvider = false; selectionCancellation = nil }
            let result: WireValue
            do { result = try await ask("provider.select", ["provider": .string(id)]) }
            catch {
                guard let selectionCancellation else { throw error }
                let reply = try await selectionCancellation.value
                guard reply.string("type") == "auth.cancelled" else { throw error }
                notice = "Provider selection cancelled."
                return
            }
            guard result.string("type") == "provider.selected" else { throw ConnectionIssue.invalidFrame }
            onSelected()
        }
    }

    var savedDepth: Int? { info["max_subsession_depth"]?.integer }
    var subsessionDepth: String {
        get { depthDraft ?? savedDepth.map(String.init) ?? "" }
        set { depthDraft = newValue == savedDepth.map(String.init) ? nil : newValue }
    }

    func setSubsessions(_ enabled: Bool) {
        run { try await self.configureSubsessions(["enabled": .boolean(enabled)]) }
    }

    func saveSubsessionDepth() {
        guard info.bool("subsessions_enabled"), let value = Int64(subsessionDepth), value > 0 else { return }
        run { [self] in
            try await configureSubsessions(["max_depth": .integer(value)])
            depthDraft = nil
            notice = "Subsession depth saved."
        }
    }

    private func configureSubsessions(_ fields: [String: WireValue]) async throws {
        let result = try await ask("subsessions.configure", fields)
        guard result.string("type") == "subsessions.configured" else { throw ConnectionIssue.invalidFrame }
    }

    func authenticate(provider: String, method: String, key: String = "") {
        guard method == "api" || (provider == "openai" && (method == "device" || (local && method == "browser"))) else { return }
        run(cancelWith: "auth.cancel") { [self] in
            if method == "api" {
                _ = try await ask("auth.api", ["provider": .string(provider), "key": .string(key)])
            } else {
                let start = try await ask("auth.start", ["provider": .string(provider), "method": .string(method)])
                guard let id = start["authId"]?.text, !id.isEmpty else { throw ConnectionIssue.invalidFrame }
                do {
                    authorization = try AuthorizationPage(start)
                    let deadline = ContinuousClock.now + .seconds(600)
                    while true {
                        try await Task.sleep(for: .seconds(1))
                        guard ContinuousClock.now < deadline else { throw ConnectionIssue("Authorization expired.") }
                        let event = try await ask("auth.poll", ["authId": .string(id)])
                        if event.string("type") == "auth.saved" { break }
                        guard event.string("type") == "auth.pending" else { throw ConnectionIssue.invalidFrame }
                    }
                } catch {
                    if !Task.isCancelled { _ = try? await peer.control("auth.cancel", ["authId": .string(id)]) }
                    authorization = nil
                    throw error
                }
                authorization = nil
            }
            try await loadProviders()
            notice = "Credentials saved. Choose a model under Model & Context."
        }
    }

    func createProvider(name: String, address: String, apiType: String, key: String) {
        guard apiTypes.contains(apiType) else { return }
        run(cancelWith: "auth.cancel") { [self] in
            var fields: [String: WireValue] = ["name": .string(name), "base_url": .string(address), "api_type": .string(apiType)]
            if !key.isEmpty { fields["key"] = .string(key) }
            let event = try await ask("provider.create", fields)
            providers = event["providers"]?.items ?? []
            notice = "Provider added. Choose a model under Model & Context."
        }
    }

    func loadModels(force: Bool = false) async throws {
        let event = try await ask("model.list", ["refresh": .boolean(force)])
        models = event["models"]?.items.compactMap(ModelChoice.init) ?? []
        catalogErrors = event["errors"]?.items.map { "\($0.string("provider")): \($0.string("error"))" } ?? []
        try await loadLevels()
    }

    func loadLevels() async throws {
        levels = []
        guard models.contains(where: { $0.id.provider == info.string("provider") && $0.id.model == info.string("model") }) else { return }
        let event = try await ask("reasoning.list")
        guard event.string("provider") == info.string("provider"), event.string("model") == info.string("model") else { return }
        levels = event["levels"]?.strings ?? []
    }

    func select(_ choice: ModelChoice, context: String) async throws {
        guard models.contains(choice), choice.valid(context) else { throw ConnectionIssue("Check the selected model and context limit.") }
        var fields: [String: WireValue] = ["provider": .string(choice.id.provider), "model": .string(choice.id.model)]
        if let limit = Int64(context) { fields["context_limit"] = .integer(limit) }
        _ = try await ask("model.select", fields)
        try await loadLevels()
    }

    func setReasoning(_ level: String) {
        guard levels.contains(level) else { return }
        let fields: [String: WireValue] = ["provider": .string(info.string("provider")), "model": .string(info.string("model")), "reasoning": .string(level)]
        run { _ = try await self.ask("reasoning.set", fields) }
    }
}
