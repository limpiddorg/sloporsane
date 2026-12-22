import Foundation
import Security
import Testing
@testable import SOS

final class MemoryAccess: AccessStore {
    var entries: [String: DaemonAccess] = [:]
    func load(_ profile: RemoteProfile) -> DaemonAccess? { entries[profile.id] }
    func save(_ access: DaemonAccess, for profile: RemoteProfile) { entries[profile.id] = access }
    func remove(_ profile: RemoteProfile) { entries.removeValue(forKey: profile.id) }
}

final class MemoryDefaults: UserDefaults, @unchecked Sendable {
    var values: [String: Data] = [:]
    override func data(forKey defaultName: String) -> Data? { values[defaultName] }
    override func set(_ value: Any?, forKey defaultName: String) { values[defaultName] = value as? Data }
}

// Only this test session trusts the ephemeral loopback anchor. Keep the system's
// TLS policies, including the hostname check, and never install a certificate.
private final class FixtureTrust: NoRedirects, @unchecked Sendable {
    let anchor: SecCertificate
    init(anchor: SecCertificate) { self.anchor = anchor }

    func urlSession(_ session: URLSession, didReceive challenge: URLAuthenticationChallenge,
                    completionHandler: @escaping @Sendable (URLSession.AuthChallengeDisposition, URLCredential?) -> Void) {
        guard challenge.protectionSpace.host == "127.0.0.1", let trust = challenge.protectionSpace.serverTrust,
              SecTrustSetAnchorCertificates(trust, [anchor] as CFArray) == errSecSuccess,
              SecTrustSetAnchorCertificatesOnly(trust, true) == errSecSuccess,
              SecTrustEvaluateWithError(trust, nil) else {
            completionHandler(.cancelAuthenticationChallenge, nil)
            return
        }
        completionHandler(.useCredential, URLCredential(trust: trust))
    }
}

@MainActor
func waitForAttempt(_ model: WorkspaceModel) async throws {
    for _ in 0..<600 {
        if model.progress == nil { return }
        try await Task.sleep(for: .milliseconds(25))
    }
    throw ConnectionIssue("Connection test timed out")
}

@Test @MainActor func invalidRemoteClearsPreviousRetryTarget() async throws {
    let model = WorkspaceModel(defaults: MemoryDefaults(), secrets: MemoryAccess())
    let previous = Destination.remote(try RemoteProfile(name: "Previous", address: "wss://previous.test"))
    for (address, token) in [("ws://new.test", PortalFixture.token), ("wss://new.test", "invalid")] {
        model.connect(previous) // No saved key, so the failure is retryable without network access.
        try await waitForAttempt(model)
        try #require(model.retryTarget == previous)

        model.addRemote(name: "New", address: address, token: token)
        #expect(model.failure != nil)
        #expect(model.retryTarget == nil)
        #expect(model.progress == nil)
    }
}

@Test @MainActor func closingConnectionsCancelsOnlyItsOwnAttempt() throws {
    let model = WorkspaceModel(defaults: MemoryDefaults(), secrets: MemoryAccess(), portal: PortalFixture([]).client)
    let first = UUID(), second = UUID()
    let profile = try RemoteProfile(name: "Worker", address: PortalFixture.worker)
    // Stay on the main actor until all pending tasks have been cancelled.
    model.signIn(address: PortalFixture.origin, username: "Alice", password: "fixture", owner: first)
    model.cancelAttempt(ownedBy: second)
    #expect(model.progress != nil)
    model.cancelAttempt(ownedBy: first)
    #expect(model.progress == nil)

    model.addRemote(name: profile.name, address: PortalFixture.worker, token: PortalFixture.token, owner: second)
    model.cancelAttempt(ownedBy: first)
    #expect(model.progress != nil)
    model.cancelAttempt(ownedBy: second)
    #expect(model.progress == nil)

    model.connect(.remote(profile), restoring: true)
    model.cancelAttempt(ownedBy: second)
    #expect(model.progress != nil)
    model.cancelAttempt()
    #expect(model.progress == nil)
}

@Test @MainActor func switchOnlyAfterVerifiedRemoteConfiguration() async throws {
    let home = try TestHome()
    defer { try? FileManager.default.removeItem(at: home.root) }
    let proxy = Process(), input = Pipe(), output = Pipe()
    proxy.currentDirectoryURL = home.root
    proxy.executableURL = URL(filePath: ProcessInfo.processInfo.environment["SOS_TEST_PYTHON"] ?? "/opt/homebrew/bin/python3")
    proxy.environment = home.environment
    proxy.arguments = ["-IB", TestHome.project.appending(path: "Tests/tls_worker.py").path,
                       Bundle.main.bundleURL.appending(path: "Contents/Helpers/sosd").path]
    proxy.standardInput = input
    proxy.standardOutput = output
    try proxy.run()
    defer { try? input.fileHandleForWriting.close(); proxy.waitUntilExit() }
    let reader = output.fileHandleForReading
    try await TestHome.waitForOutput(output, from: proxy)
    let port = String(decoding: reader.availableData, as: UTF8.self).trimmingCharacters(in: .whitespacesAndNewlines)
    try #require(Int(port) != nil)
    let url = "wss://127.0.0.1:\(port)/sos"
    let certificate = try Data(contentsOf: home.root.appending(path: "cert.der"))
    let trust = FixtureTrust(anchor: try #require(SecCertificateCreateWithData(nil, certificate as CFData)))
    let session = privateSession(delegate: trust)
    let store = MemoryAccess(), defaults = MemoryDefaults()
    let portal = PortalFixture(PortalFixture.login + [PortalFixture.dashboard(url), PortalFixture.issue,
        (200, "{\"status\":\"Ready\",\"endpoint\":\"\(url)\",\"token\":\"\(PortalFixture.token)\"}"), (204, "")])
    let model = WorkspaceModel(defaults: defaults, secrets: store, session: session, portal: portal.client)
    defer { model.disconnect(); session.invalidateAndCancel() }
    let token = String(repeating: "a", count: 64)
    model.addRemote(name: "Worker", address: url, token: token)
    try await waitForAttempt(model)
    let first = try #require(model.current, "\(model.failure ?? "No connection")")
    #expect(first.workspace.path == home.root.appending(path: "Server workspace").path)
    #expect(defaults.values.values.allSatisfy { !String(decoding: $0, as: UTF8.self).contains(token) })
    for letter in ["b", "c"] {
        model.addRemote(name: "Replacement", address: url, token: String(repeating: letter, count: 64))
        try await waitForAttempt(model)
        #expect(model.failure != nil)
        #expect(model.current?.id == first.id)
        #expect(store.entries.count == 1 && store.entries.values.first?.token == token)
    }
    #expect(FileManager.default.fileExists(atPath: home.root.appending(path: "rejected").path))
    #expect(!FileManager.default.fileExists(atPath: home.root.appending(path: "followed").path))
    model.disconnect()
    #expect(model.current == nil && model.profiles.count == 1)
    model.connect(first.target)
    try await waitForAttempt(model)
    #expect(model.current?.target == first.target)

    model.signIn(address: PortalFixture.origin, username: "Alice", password: "fixture")
    try await waitForAttempt(model)
    let managed = try #require(model.profiles.first { $0.portal != nil }, "\(model.failure ?? "No pairing")")
    #expect(store.entries.count == 2 && model.current?.target == .remote(managed))
    model.disconnect()
    #expect(await portal.requests.count == 4)
    store.save(try DaemonAccess(token: String(repeating: "b", count: 64), deviceKey: PortalFixture.device), for: managed)
    model.connect(.remote(managed))
    try await waitForAttempt(model)
    #expect(model.current?.target == .remote(managed))
    #expect(store.load(managed)?.token == token)
    model.disconnect()
    model.forget(managed)
    for _ in 0..<100 where model.unpairing { try await Task.sleep(for: .milliseconds(10)) }
    #expect(store.entries.count == 1 && store.load(managed) == nil)
    #expect(await portal.requests.suffix(2).map { $0.url?.path } == ["/api/mobile/connect", "/api/mobile/revoke"])
}

@Test func validateDaemonAddresses() throws {
    #expect(try RemoteProfile(name: "", address: "WSS://Example.test:443/").endpoint.absoluteString == "wss://example.test/sos")
    for address in ["ws://host", "wss://host:0", "wss://host:65536", "wss://user@host", "wss://host/a",
                    "wss://host?key=value", "wss://host#secret", "wss://host%2fother", "wss://host:"] {
        #expect(throws: ConnectionIssue.self) { _ = try RemoteProfile(name: "", address: address) }
    }
    #expect(throws: ConnectionIssue.self) { _ = try DaemonAccess(token: String(repeating: "A", count: 64)) }
}
