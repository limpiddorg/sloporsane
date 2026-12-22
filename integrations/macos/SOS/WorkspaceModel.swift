import AppKit
import Observation

enum Destination: Equatable, Sendable {
    case local(URL)
    case remote(RemoteProfile)

    var label: String {
        switch self {
        case .local: "Local"
        case .remote(let profile): profile.name
        }
    }
}

struct ActiveWorkspace {
    let id: UUID
    let target: Destination
    let workspace: ConnectedWorkspace
}

@MainActor @Observable
final class WorkspaceModel {
    let browser: BrowserLinks
    let flows = FlowCatalog()
    let quota: QuotaStore
    private(set) var catalog = SessionCatalog()
    private var catalogs: [String: SessionCatalog] = [:]
    private let localDaemon: LocalDaemon?
    private(set) var current: ActiveWorkspace?
    private(set) var progress: String?
    private(set) var failure: String?
    private(set) var retryTarget: Destination?
    private(set) var profiles: [RemoteProfile]
    private(set) var unpairing = false
    private(set) var notice: String?

    private let defaults: UserDefaults
    private let secrets: any AccessStore
    private let session: URLSession
    private let portal: PortalClient
    private var unusedPairing: Pairing?
    private var activeTask: Task<Void, Never>?
    private var candidate: Task<Void, Never>?
    private var pending: (id: UUID, owner: UUID?)?
    private var recovery: Task<Void, Never>?
    private var retryCount = 0

    init(defaults: UserDefaults = .standard, secrets: any AccessStore = KeychainAccess(),
         session: URLSession = privateSession(), portal: PortalClient? = nil, localDaemon: LocalDaemon? = nil) {
        self.localDaemon = localDaemon
        self.defaults = defaults
        quota = QuotaStore(defaults: defaults)
        browser = BrowserLinks(defaults: defaults, socket: localDaemon?.socketPath ?? (try? LocalDaemon().socketPath))
        self.secrets = secrets
        self.session = session
        self.portal = portal ?? PortalClient(session: session)
        let data = defaults.data(forKey: "connections") ?? Data()
        profiles = (try? JSONDecoder().decode([RemoteProfile].self, from: data))?.filter(\.isValid) ?? []
    }

    func daemonID(for target: Destination) -> String {
        switch target {
        case .local: "local:\(localDaemon?.socketPath ?? (try? LocalDaemon().socketPath) ?? "")"
        case .remote(let profile): profile.id
        }
    }

    func readerConnection(for active: ActiveWorkspace) async throws -> DaemonConnection {
        guard current?.id == active.id else { throw CancellationError() }
        switch active.target {
        case .local: return try DaemonConnection(socket: await (localDaemon ?? LocalDaemon()).connect())
        case .remote(let profile):
            guard let access = try secrets.load(profile) else { throw ConnectionIssue("Reconnect to restore access.") }
            return try DaemonConnection(profile: profile, access: access, session: session)
        }
    }

    func chooseFolder() { chooseFolder(owner: nil) }

    func chooseFolder(owner: UUID?) {
        let panel = NSOpenPanel()
        panel.canChooseDirectories = true
        panel.canChooseFiles = false
        panel.canCreateDirectories = false
        panel.begin { if $0 == .OK, let url = panel.url { self.open(url, owner: owner) } }
    }

    func open(_ url: URL) { open(url, owner: nil) }

    private func open(_ url: URL, owner: UUID?) {
        cancelAttempt()
        guard url.isFileURL, url.host().map({ $0.isEmpty || $0 == "localhost" }) ?? true,
              (try? url.resourceValues(forKeys: [.isDirectoryKey]).isDirectory) == true,
              let path = realpath(url.path, nil) else {
            failure = "Select an accessible folder on this Mac."
            return
        }
        defer { free(path) }
        connect(.local(URL(filePath: String(cString: path), directoryHint: .isDirectory)), owner: owner)
    }

    func addRemote(name: String, address: String, token: String, owner: UUID? = nil) {
        cancelAttempt()
        do {
            let profile = try RemoteProfile(name: name, address: address)
            let access = try DaemonAccess(token: token.trimmingCharacters(in: .whitespacesAndNewlines))
            begin(retry: nil, owner: owner) { id in
                try await self.runRemote(profile, access: access, save: true, id: id)
            }
        } catch { failure = error.localizedDescription }
    }

    func connect(_ target: Destination, restoring: Bool = false, owner: UUID? = nil) {
        if !restoring { retryCount = 0 }
        begin(retry: target, restoring: restoring, owner: owner) { id in
            switch target {
            case .local(let folder):
                let client = try DaemonConnection(socket: await (self.localDaemon ?? LocalDaemon()).connect())
                try Task.checkCancellation()
                try await self.watch(client, target: target, folder: folder, id: id)
            case .remote(let profile):
                guard let access = try self.secrets.load(profile) else {
                    throw ConnectionIssue("No saved key. Add the connection again.")
                }
                do { try await self.runRemote(profile, access: access, save: false, id: id) }
                catch let error as WorkerError {
                    // A dropped active session is not an invitation to switch or retry.
                    guard self.pending?.id == id, error != .unsafe, profile.portal != nil else { throw error }
                    guard access.deviceKey != nil else {
                        if error == .rejected { throw ConnectionIssue("This fixed-duration key expired or was revoked. Sign in again.") }
                        throw error
                    }
                    let renewed = try await self.portal.renew(Pairing(profile: profile, access: access)) { status in
                        await self.report(status, id: id)
                    }
                    try await self.runIssued(Pairing(profile: profile, access: renewed), id: id)
                }
            }
        }
    }

    func signIn(address: String, username: String, password: String, owner: UUID? = nil) {
        begin(retry: nil, owner: owner) { id in
            self.report("Signing in…", id: id)
            let pairing = try await self.portal.pair(address: address, username: username, password: password) { status in
                await self.report(status, id: id)
            }
            guard self.pending?.id == id, !Task.isCancelled else {
                self.discard(pairing)
                return
            }
            // End the login task here: the long-lived connection must not retain its password.
            self.begin(retry: nil, owner: owner) { workerID in try await self.runIssued(pairing, id: workerID) }
            self.unusedPairing = pairing
        }
    }

    private func report(_ status: String, id: UUID) {
        if pending?.id == id { progress = status }
    }

    private func runIssued(_ pairing: Pairing, id: UUID) async throws {
        // A new digest can take time to reach the worker. Only retry the upgrade.
        for attempt in 1...24 {
            report("Connecting to the worker…", id: id)
            do { return try await runRemote(pairing.profile, access: pairing.access, save: true, id: id) }
            catch let error as WorkerError {
                guard pending?.id == id, error != .unsafe, attempt < 24 else { throw error }
                try await Task.sleep(for: .seconds(min(5, attempt)))
            }
        }
    }

    private func discard(_ pairing: Pairing) {
        guard pairing.access.deviceKey != nil else {
            notice = "Remove the unused fixed-duration key in the portal."
            return
        }
        Task {
            do { try await portal.revoke(pairing) }
            catch { notice = "Could not revoke the unused Mac key. Check Connection Keys in the portal." }
        }
    }

    private func runRemote(_ profile: RemoteProfile, access: DaemonAccess, save: Bool, id: UUID) async throws {
        try Task.checkCancellation()
        let client = try DaemonConnection(profile: profile, access: access, session: session)
        try await watch(client, target: .remote(profile), id: id, save: save ? access : nil)
    }

    private func watch(_ client: DaemonConnection, target: Destination, folder: URL? = nil,
                       id: UUID, save: DaemonAccess? = nil) async throws {
        try await client.run(folder: folder, providerQuota: true, events: { type, frame in
            if type.hasPrefix("flow.") || type == "request.failed" {
                let event = try JSONDecoder().decode(WireValue.self, from: frame)
                await self.receiveFlow(event, id: id)
            }
            if type == "session.updated" || type == "integration.configured" || type == "session.listed" {
                struct Runtime: Decodable { let info: WireValue? }
                let runtime = try JSONDecoder().decode(Runtime.self, from: frame)
                if let info = runtime.info { await self.receiveQuota(info, id: id) }
            }
            guard type == "sessions.changed" || type.hasPrefix("session.") || type == "request.failed" else { return }
            let event = try JSONDecoder().decode(CatalogEvent.self, from: frame)
            await self.receiveCatalog(event, id: id)
        }) { workspace in
            try await self.accept(target, workspace: workspace, client: client, id: id, save: save)
        }
    }

    private func receiveFlow(_ event: WireValue, id: UUID) {
        guard current?.id == id else { return }
        if event["info"] != nil { quota.receive(event) }
        flows.receive(event)
    }

    private func receiveQuota(_ info: WireValue, id: UUID) {
        guard current?.id == id else { return }
        quota.receive(.object(["info": info]))
    }

    private func receiveCatalog(_ event: CatalogEvent, id: UUID) {
        guard current?.id == id else { return }
        if event.type == "session.updated", let path = event.workspace { relocateLaunch(path, id: id) }
        catalog.receive(event, id: id)
        if let revision = event.flowRevision { flows.invalidate(String(revision)) }
    }

    private func stopWatching() {
        flows.stop()
        quota.reset()
        catalog.stop()
    }

    private func relocateLaunch(_ path: String, id: UUID) {
        guard let active = current, active.id == id, path.hasPrefix("/"), !path.utf8.contains(0),
              path != active.workspace.path else { return }
        let target: Destination = if case .local = active.target {
            .local(URL(filePath: path, directoryHint: .isDirectory))
        } else { active.target }
        current = ActiveWorkspace(id: id, target: target,
                                  workspace: ConnectedWorkspace(path: path, capabilities: active.workspace.capabilities))
        if active.workspace.capabilities.contains("agent_flows"), let peer = catalog.cleanupPeer { flows.start(peer) }
    }

    func wake() {
        guard pending == nil, !unpairing, let target = current?.target else { return }
        stopWatching()
        activeTask?.cancel()
        activeTask = nil
        current = nil
        connect(target, restoring: true)
    }

    private func recover(_ target: Destination, after error: Error) {
        guard retryCount < 4, pending == nil else { return }
        if let worker = error as? WorkerError, worker != .unavailable { return }
        retryCount += 1
        let delay = 1 << (retryCount - 1)
        recovery = Task {
            do { try await Task.sleep(for: .seconds(delay)) } catch { return }
            guard !Task.isCancelled, current == nil, pending == nil else { return }
            connect(target, restoring: true)
        }
    }

    private func begin(retry: Destination?, restoring: Bool = false, owner: UUID?,
                       operation: @escaping @MainActor (UUID) async throws -> Void) {
        guard !unpairing else { return }
        cancelAttempt()
        let id = UUID()
        pending = (id, owner)
        progress = "Connecting…"
        candidate = Task {
            guard !Task.isCancelled else { return }
            do { try await operation(id) }
            catch {
                guard !Task.isCancelled else { return }
                if pending?.id == id {
                    if let unusedPairing { discard(unusedPairing); self.unusedPairing = nil }
                    pending = nil
                    candidate = nil
                    progress = nil
                    retryTarget = retry
                    if restoring, let retry { recover(retry, after: error) }
                } else if current?.id == id {
                    stopWatching()
                    retryTarget = current?.target
                    activeTask = nil
                    current = nil
                    if let retryTarget { recover(retryTarget, after: error) }
                } else { return }
                failure = error.localizedDescription
            }
        }
    }

    private func accept(_ target: Destination, workspace: ConnectedWorkspace, client: DaemonConnection, id: UUID,
                        save access: DaemonAccess? = nil) throws {
        try Task.checkCancellation()
        guard pending?.id == id else { throw CancellationError() }
        if case .remote(let profile) = target, let access {
            let updated = profiles.filter { $0.id != profile.id } + [profile]
            let data = try JSONEncoder().encode(updated)
            let old = unusedPairing == nil ? nil : try secrets.load(profile)
            try secrets.save(access, for: profile)
            unusedPairing = nil
            if let old, old.deviceKey != access.deviceKey { discard(Pairing(profile: profile, access: old)) }
            defaults.set(data, forKey: "connections")
            profiles = updated
        }
        let previous = activeTask
        stopWatching()
        let key = daemonID(for: target)
        catalog = catalogs[key, default: SessionCatalog()]
        catalogs[key] = catalog
        catalog.start(client: client, id: id, workspace: workspace)
        current = ActiveWorkspace(id: id, target: target, workspace: workspace)
        if workspace.capabilities.contains("agent_flows") { flows.start(client) }
        activeTask = candidate
        retryCount = 0
        candidate = nil
        pending = nil
        failure = nil
        progress = nil
        retryTarget = nil
        previous?.cancel()
    }

    func cancelAttempt(ownedBy owner: UUID) {
        if pending?.owner == owner { cancelAttempt() }
    }

    func cancelAttempt() {
        recovery?.cancel()
        recovery = nil
        if let unusedPairing { discard(unusedPairing); self.unusedPairing = nil }
        pending = nil
        candidate?.cancel()
        candidate = nil
        progress = nil
        failure = nil
        retryTarget = nil
    }

    func disconnect() {
        cancelAttempt()
        stopWatching()
        activeTask?.cancel()
        activeTask = nil
        current = nil
    }

    func forget(_ profile: RemoteProfile) {
        guard current?.target != .remote(profile), pending == nil, !unpairing else { return }
        unpairing = true
        Task {
            defer { unpairing = false }
            do {
                if profile.portal?.renewable == true {
                    guard let access = try secrets.load(profile), access.deviceKey != nil else {
                        throw ConnectionIssue("Missing device key. Revoke this Mac in the portal.")
                    }
                    try await portal.revoke(Pairing(profile: profile, access: access))
                }
                try secrets.remove(profile)
                catalogs.removeValue(forKey: profile.id)
                browser.associate(nil, with: .remote(profile))
                profiles.removeAll { $0.id == profile.id }
                defaults.set(try JSONEncoder().encode(profiles), forKey: "connections")
                cancelAttempt()
            } catch { failure = error.localizedDescription }
        }
    }
}
