import Foundation
import Testing
@testable import SOS

@MainActor func waitFor(_ description: String, _ condition: () -> Bool) async throws {
    let deadline = ContinuousClock.now + .seconds(15)
    while !condition() && ContinuousClock.now < deadline { try await Task.sleep(for: .milliseconds(30)) }
    try #require(condition(), "Timed out: \(description)")
}

@MainActor @Test func configureAndRestoreEnvironment() async throws {
    let home = try TestHome()
    defer { try? FileManager.default.removeItem(at: home.root) }
    let binary = Bundle.main.bundleURL.appending(path: "Contents/Helpers/sosd")
    let worker = Process(), input = Pipe()
    worker.executableURL = URL(filePath: ProcessInfo.processInfo.environment["SOS_TEST_PYTHON"] ?? "/opt/homebrew/bin/python3")
    worker.arguments = ["-IB", TestHome.project.appending(path: "Tests/reader_worker.py").path, binary.path, "environment"]
    worker.environment = home.environment
    worker.currentDirectoryURL = home.root
    worker.standardInput = input
    try worker.run()
    defer {
        try? input.fileHandleForWriting.close()
        worker.waitUntilExit()
        #expect(worker.terminationStatus == 0)
    }
    func marker(_ name: String) -> String? { try? String(contentsOf: home.root.appending(path: name), encoding: .utf8) }
    try await waitFor("daemon") { marker("ready")?.isEmpty == false }
    let url = try #require(marker("ready"))
    let daemon = try LocalDaemon(arguments: ["SOS", "--socket", home.root.appending(path: "s").path], environment: home.environment)
    let model = WorkspaceModel(localDaemon: daemon)
    let pane = ReadingPane()
    defer { pane.reader.stop(); model.disconnect() }
    model.open(home.root)
    try await waitFor("catalog") { model.catalog.ready }
    let active = try #require(model.current)
    let peer = try await model.readerConnection(for: active)
    let (ready, signal) = AsyncStream<Bool>.makeStream()
    let task = Task {
        defer { signal.finish() }
        try await peer.run(folder: home.root) { _ in signal.yield(true) }
    }
    defer { task.cancel() }
    let configured = await ready.first(where: { @Sendable value in value })
    try #require(configured == true)
    let defaults = EnvironmentControls(peer: peer, local: true, sessionID: nil)
    try await defaults.loadProviders()
    #expect(defaults.apiTypes.contains("responses"))
    defaults.createProvider(name: "Slow", address: url + "/slow", apiType: "chat_completions", key: "")
    try await waitFor("in-flight discovery") { marker("discovering") != nil }
    defaults.cancel()
    try await waitFor("cancelled discovery") { !defaults.busy }
    try await defaults.loadProviders()
    #expect(!defaults.providers.contains { $0.bool("custom") })
    try await checkProviderCancellation(defaults, home: home, url: url)
    defaults.createProvider(name: "Fixture", address: url, apiType: "chat_completions", key: "")
    try await waitFor("create provider") { !defaults.busy }
    try #require(defaults.error == nil)
    let provider = try #require(defaults.providers.first { $0.string("name") == "Fixture" })
    var selected = false
    defaults.selectProvider(provider.selfID) { selected = true }
    try await waitFor("select provider") { !defaults.busy }
    try #require(selected && defaults.error == nil)
    #expect(defaults.info.string("provider") == provider.selfID)
    #expect(defaults.info.string("model") == "mock")
    try await defaults.loadModels()
    #expect(defaults.levels.isEmpty)
    let mock = try #require(defaults.models.first { $0.id.model == "mock" })
    #expect(mock.sourceLabel == "Fixture · Custom")
    #expect(mock.matches(["MOCK", "fixture"]))
    #expect(!mock.matches(["mock", "codex"]))
    #expect(!mock.valid("32767"))
    try await defaults.select(mock, context: "49152")
    #expect(defaults.info["context_limit"]?.integer == 49152)
    try input.fileHandleForWriting.write(contentsOf: Data("s".utf8))
    try await waitFor("web selection") { marker("saved")?.isEmpty == false }
    let id = try #require(marker("saved"))
    try await waitFor("saved conversation") { model.catalog.snapshot.sessions.contains { $0.id == id } }
    pane.bind(model)
    pane.select(id, model: model)
    try await waitFor("attachment") { pane.reader.ready }
    let reader = try #require(try pane.controlsPeer())
    let restored = EnvironmentControls(peer: reader, local: true, sessionID: id, reader: pane.reader)
    try await restored.loadProviders()
    #expect(restored.info.string("model") == "mock")
    #expect(restored.info["context_limit"]?.integer == 49152)
    defaults.refresh()
    try await waitFor("updated defaults") { !defaults.busy }
    #expect(defaults.info.string("model") == "second")
    #expect(defaults.info["context_limit"]?.integer == 65536)
    try await restored.loadModels()
    let second = try #require(restored.models.first { $0.id.model == "second" })
    try await restored.select(second, context: "57344")
    #expect(pane.reader.turn.info.string("model") == "second")
    #expect(pane.reader.turn.info["context_limit"]?.integer == 57344)
    try await restored.loadPermissions()
    #expect(restored.policy?.supported == true)
    #expect(restored.grants.isEmpty)
    let policy = try #require(restored.policy)
    var verifier = CheckDraft(policy)
    verifier.confidence = 0
    let fields = try #require(verifier.fields(policy))
    try await restored.selectPolicy(fields)
    try await defaults.loadPermissions()
    #expect(defaults.policy?.mode == "auto" && defaults.policy?.confidence == 0)
    try await defaults.selectPolicy(["mode": .string("ask")])
    try await restored.loadPermissions()
    #expect(restored.policy?.mode == "ask")
    try await checkSubsessions(restored, defaults: defaults)
    try await checkMCP(restored, home: home, python: try #require(worker.executableURL).path)

    pane.newChat(model, temporary: true)
    try await waitFor("draft settings") { pane.reader.ready }
    let draftPeer = try #require(try pane.controlsPeer())
    let composing = EnvironmentControls(peer: draftPeer, local: true, sessionID: nil, reader: pane.reader)
    try await composing.loadModels()
    try await composing.select(mock, context: "40960")
    #expect(pane.reader.turn.info.string("model") == "mock")
    #expect(pane.reader.turn.info["context_limit"]?.integer == 40960)
    #expect(pane.reader.turn.info.bool("ephemeral") && pane.reader.composing)
}

@MainActor private func checkProviderCancellation(_ controls: EnvironmentControls, home: TestHome, url: String) async throws {
    // An existing provider with no cached models forces discovery during selection.
    let config = home.root.appending(path: ".config/sos/config.json")
    try FileManager.default.createDirectory(at: config.deletingLastPathComponent(), withIntermediateDirectories: true)
    let fixture = ["custom_providers": ["custom-slow": ["name": "Slow", "base_url": url + "/slow"]]]
    try JSONSerialization.data(withJSONObject: fixture).write(to: config, options: .atomic)
    try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: config.path)
    let discovering = home.root.appending(path: "discovering")
    try FileManager.default.removeItem(at: discovering)
    try await controls.loadProviders()
    let before = controls.info.string("provider")
    var selected = false
    controls.selectProvider("custom-slow") { selected = true }
    try await waitFor("selection discovery") { FileManager.default.fileExists(atPath: discovering.path) }
    try #require(controls.cancellation == "auth.cancel")
    controls.cancel()
    try await waitFor("cancel provider selection") { !controls.busy }
    #expect(controls.error == nil && controls.cancellation == nil)
    try await controls.loadProviders()
    #expect(!selected && controls.info.string("provider") == before)

    // A provider removed after the list was displayed must not start a new chat.
    _ = try await controls.ask("provider.delete", ["provider": .string("custom-slow")])
    controls.selectProvider("custom-slow") { selected = true }
    try await waitFor("reject missing provider") { !controls.busy }
    #expect(controls.error != nil && !selected && controls.info.string("provider") == before)
}

@MainActor private func checkSubsessions(_ controls: EnvironmentControls, defaults: EnvironmentControls) async throws {
    let saved = try #require(controls.savedDepth)
    controls.subsessionDepth = "3"
    for enabled in [false, true] {
        controls.setSubsessions(enabled)
        try await waitFor("toggle delegation") { !controls.busy }
        try #require(controls.error == nil && controls.info.bool("subsessions_enabled") == enabled)
        #expect(controls.savedDepth == saved && controls.subsessionDepth == "3")
    }
    controls.subsessionDepth = "0"
    controls.saveSubsessionDepth()
    #expect(!controls.busy && controls.savedDepth == saved)

    // Saving a depth must not undo a separate toggle from another client.
    _ = try await defaults.ask("subsessions.configure", ["enabled": .boolean(false)])
    controls.subsessionDepth = "3"
    controls.saveSubsessionDepth()
    try await waitFor("save delegation depth") { !controls.busy }
    #expect(controls.error == nil && controls.savedDepth == 3 && !controls.info.bool("subsessions_enabled"))
}

@MainActor private func checkMCP(_ controls: EnvironmentControls, home: TestHome, python: String) async throws {
    let path = home.root.appending(path: ".sos/mcps.json")
    try FileManager.default.createDirectory(at: path.deletingLastPathComponent(), withIntermediateDirectories: true)
    let fixture = TestHome.project.appending(path: "../../tests/fixtures/mcp_stdio.py").standardizedFileURL
    func configure(_ extra: [String]) throws {
        let server: [String: Any] = ["command": python, "args": ["-IB", fixture.path] + extra, "enabled": false]
        try JSONSerialization.data(withJSONObject: ["mcpServers": ["fixture": server]]).write(to: path)
    }
    try configure([])
    try await controls.loadMCPs()
    let server = try #require(controls.servers.first)
    #expect(!server.trusted && !server.enabled)
    controls.connectServer(server)
    #expect(controls.challenge != nil && !controls.busy)
    controls.connectServer(server, approved: true)
    try await waitFor("MCP connect") { !controls.busy }
    try #require(controls.error == nil)
    let connected = try controls.reviewed(server)
    #expect(connected.connected && !connected.enabled)
    let enabled = try await controls.changeServer(server, "mcp.enable", ["enabled": .boolean(true)])
    #expect(enabled.connected && enabled.enabled)
    let disabled = try await controls.changeServer(server, "mcp.enable", ["enabled": .boolean(false)])
    #expect(disabled.connected && !disabled.enabled)
    try await controls.changeServer(server, "mcp.disconnect")
    try configure(["2025-11-25"])
    try await controls.loadMCPs()
    #expect(throws: ConnectionIssue.self) { _ = try controls.reviewed(server) }
}

@Test func checkCredentialMatchesItsExactDestination() throws {
    let config: WireValue = .object(["protocol": .string("typesafe"), "endpoint": .string("https://example.test/a"),
        "model": .string("one"), "has_key": .boolean(true)])
    let policy = PermissionPolicy(.object(["model_config": config, "info": .object(["permission_check_version": .integer(1)])]))
    var draft = CheckDraft(policy)
    draft.model = "  "
    #expect(draft.fields(policy) == nil)
    draft.model = "two"
    let fields = try #require(draft.fields(policy))
    #expect(fields["model_config"]?["has_key"] == nil && fields["key"] == nil)
    draft.endpoint = "https://example.test/b"
    #expect(draft.fields(policy) == nil)
    draft.confidence = 0
    #expect(draft.fields(policy) != nil)
    #expect(draft.fields(PermissionPolicy(.null)) == nil)
}

@Test func onlyOpenExplicitAuthorizationURLs() throws {
    for value in ["file:///tmp/login", "http://remote.test/login", "https://key@host.test/login"] {
        #expect(throws: ConnectionIssue.self) { _ = try AuthorizationPage(.object(["url": .string(value)])) }
    }
    let valid = try AuthorizationPage(.object(["url": .string("https://example.test/authorize?state=1")]))
    #expect(valid.url.host == "example.test")
}
