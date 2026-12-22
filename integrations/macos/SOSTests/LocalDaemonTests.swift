import Foundation
import Testing
@testable import SOS

private extension TestHome {
    var socket: URL { root.appending(path: "s") }
    var arguments: [String] { ["SOS", "--socket", socket.path] }

    func waitForShutdown() async throws {
        for _ in 0..<100 {
            if !FileManager.default.fileExists(atPath: socket.path) { return }
            try await Task.sleep(for: .milliseconds(50))
        }
        Issue.record("sosd did not remove its test socket")
    }
}

private func configure(_ client: DaemonConnection, folder: URL) async throws -> Task<Void, Error> {
    let (ready, output) = AsyncStream<ConnectedWorkspace>.makeStream()
    let connection = Task {
        defer { output.finish() }
        try await client.run(folder: folder) { output.yield($0) }
    }
    guard let workspace = await ready.first(where: { _ in true }) else {
        try await connection.value
        throw ConnectionIssue("No configuration reply")
    }
    #expect(workspace.path == folder.path)
    #expect(workspace.capabilities.contains("shared_sessions"))
    return connection
}

@Test func connectAndReuseBundledDaemon() async throws {
    let home = try TestHome()
    defer { try? FileManager.default.removeItem(at: home.root) }
    let folder = home.root.appending(path: "Second workspace")
    try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: false)
    let daemon = try LocalDaemon(arguments: home.arguments, environment: home.environment)
    let client = try DaemonConnection(socket: await daemon.connect())
    let connection = try await configure(client, folder: home.root)
    defer { connection.cancel() }
    let other = try LocalDaemon(arguments: home.arguments, environment: home.environment, bundle: home.root)
    let second = try DaemonConnection(socket: await other.connect())
    connection.cancel()
    _ = await connection.result
    let reused = try await configure(second, folder: folder)
    reused.cancel()
    _ = await reused.result
    try await home.waitForShutdown()
    #expect(FileManager.default.fileExists(atPath: home.root.appending(path: ".local/state/sos/sessions").path))
}

@Test func remotePathsNeverResolveToMacFiles() throws {
    let remote = Destination.remote(try RemoteProfile(name: "Host", address: "wss://example.test"))
    let path = TestHome.project.appending(path: "README.md").path
    #expect(remote.localItem(path) == nil)
    #expect(Destination.local(TestHome.project).localItem(path)?.path == path)
    #expect(Destination.local(TestHome.project).localItem("file:///somewhere") == nil)
}

@MainActor @Test func switchingFoldersNamesTheTemporaryDraftOnlyOnConfirmation() async throws {
    try await withConversation("turns") { model, pane, root, _ in
        let destination = root.appending(path: "Draft workspace")
        try FileManager.default.createDirectory(at: destination, withIntermediateDirectories: false)
        #expect(try pane.controlsPeer() == nil)
        pane.newChat(model, temporary: true)
        let reader = pane.reader
        try await waitFor("temporary draft") { reader.ready }
        let draft = reader.position
        draft.draft = "Continue here"
        draft.selection = NSRange(location: 5, length: 0)
        let peer = try #require(try pane.controlsPeer())
        let controls = WorkspaceControls(peer: peer, sessionID: pane.selected)
        defer { controls.close() }
        controls.onMove = { id, workspace, _ in pane.moved(to: id, workspace: workspace, model: model) }
        try await controls.browse(destination.path)
        do {
            try await controls.move("workspace.switch", to: destination.appending(path: "missing").path)
            Issue.record("A missing directory must not create a conversation")
        } catch is ConnectionIssue {}
        #expect(pane.selected == nil && reader.composing && reader.temporary)
        #expect(reader.position === draft && reader.controlPeer === peer)
        try await controls.move("workspace.switch", to: controls.path)
        let id = try #require(pane.selected)
        try await waitFor("moved temporary draft") {
            reader.ready && reader.page?.session.id == id && model.catalog.snapshot.sessions.contains {
                $0.id == id && $0.workspace == destination.path && $0.ephemeral == true
            }
        }
        pane.bind(model)
        #expect(reader.temporary && !reader.composing && reader.page?.records.isEmpty == true)
        #expect(reader.position === draft && reader.position.draft == "Continue here")
        #expect(reader.position.selection.location == 5)
        pane.newChat(model, temporary: true)
        #expect(reader.position !== draft && reader.position.draft.isEmpty)
    }
}

@MainActor @Test func switchWorkspaceAndReconfirmCleanup() async throws {
    let home = try TestHome()
    defer { try? FileManager.default.removeItem(at: home.root) }
    let repo = home.root.appending(path: "Temporary repository")
    try FileManager.default.createDirectory(at: repo, withIntermediateDirectories: false)
    let config = home.root.appending(path: ".config/sos/config.json")
    try FileManager.default.createDirectory(at: config.deletingLastPathComponent(), withIntermediateDirectories: true)
    let settings = """
    {"provider":"custom-test","model":"mock","reasoning":"none",
     "custom_providers":{"custom-test":{"name":"Mock","base_url":"http://127.0.0.1:1"}}}
    """
    try settings.write(to: config, atomically: true, encoding: .utf8)
    try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: config.path)
    func git(_ arguments: String...) throws {
        let process = Process()
        process.executableURL = Bundle.main.bundleURL.appending(path: "Contents/Helpers/git")
        process.currentDirectoryURL = repo
        process.environment = home.environment
        process.arguments = arguments
        try process.run()
        process.waitUntilExit()
        try #require(process.terminationStatus == 0)
    }
    // Both the initial folder and the second repository must stop Git discovery here.
    try git("init", "--template=", "-q", home.root.path)
    try git("init", "--template=", "-q")
    try git("-c", "user.name=SOS", "-c", "user.email=test@localhost", "commit", "--allow-empty", "-qm", "Baseline")
    let daemon = try LocalDaemon(arguments: home.arguments, environment: home.environment)
    let model = WorkspaceModel(localDaemon: daemon)
    let pane = ReadingPane()
    defer { pane.reader.stop(); model.disconnect() }
    model.open(home.root)
    try await waitFor("launch catalog") { model.catalog.ready }
    pane.bind(model)
    let launch = try DaemonConnection(socket: await daemon.connect())
    let task = try await configure(launch, folder: home.root)
    defer { task.cancel() }
    let browser = WorkspaceControls(peer: launch)
    try await browser.load()
    #expect(browser.entries["folders"]?.strings.contains(repo.lastPathComponent) == true)
    try await browser.browse(repo.path)
    #expect(browser.workspace == home.root.path)
    var session: String?
    browser.onMove = { id, workspace, configuration in
        #expect(workspace == repo.path && configuration == home.root.path)
        session = id
        pane.moved(to: id, workspace: workspace, model: model)
    }
    try await browser.move("workspace.switch", to: browser.path)
    task.cancel()
    _ = await task.result
    let id = try #require(session)
    func bindWorkspace(_ path: String) async throws {
        try await waitFor("catalog workspace \(path)") {
            model.catalog.ready && model.catalog.snapshot.sessions.contains { $0.id == id && $0.workspace == path }
        }
        pane.bind(model)
        try #require(pane.selected == id)
    }
    try await bindWorkspace(repo.path)
    try await waitFor("moved attachment") { pane.reader.ready }
    #expect(pane.reader.page?.session.workspace == repo.path)
    pane.reader.position.draft = "primary draft"
    let primaryPosition = pane.reader.position
    let peer = try #require(pane.reader.controlPeer)
    let controls = WorkspaceControls(peer: peer, sessionID: id)
    defer { controls.close() }
    try await controls.load()
    try await controls.list()
    let primary = try #require(controls.trees.first)
    #expect(controls.repositoryLabel == "Temporary repository · \(primary.branch)")
    let outside = WireValue.object(["type": .string("workspace.info"), "workspace": .string("/plain")])
    #expect(try WorkspaceControls.repositoryLabel(outside, workspace: "/plain") == nil)
    #expect(throws: ConnectionIssue.self) { try WorkspaceControls.repositoryLabel(outside, workspace: repo.path) }
    #expect(controls.trees.first?.selectable == false)
    do {
        try await controls.move("worktree.create", to: "blocked")
        Issue.record("Sane must prevent worktree creation in the manager")
    } catch is ConnectionIssue {}
    try await controls.setMode(slop: true)
    do {
        _ = try await peer.control("worktree.preview", ["paths": .array([.string(repo.path)])])
        Issue.record("The daemon must reject Primary cleanup")
    } catch is ConnectionIssue {}
    controls.onMove = { moved, workspace, configuration in
        #expect(moved == id && configuration == home.root.path)
        pane.moved(to: moved, workspace: workspace, model: model)
    }
    try await controls.move("worktree.create", to: "temporary")
    let path = controls.workspace
    try #require(path.hasPrefix(home.root.path + "/.local/share/sos/workspaces/"))
    try await bindWorkspace(path)
    #expect(pane.reader.position.draft.isEmpty)
    pane.reader.position.draft = "worktree draft"
    try await controls.move("worktree.switch", to: repo.path)
    try await bindWorkspace(repo.path)
    #expect(pane.reader.position === primaryPosition)
    #expect(pane.reader.position.draft == "primary draft")
    try await controls.move("worktree.switch", to: path)
    try await bindWorkspace(path)
    #expect(pane.reader.position.draft == "worktree draft")
    try await controls.list()
    try await waitFor("disk measurement") { controls.sizes["sizes"]?[path]?.integer != nil }
    controls.selected = [path]
    try await controls.review()
    let original = try #require(controls.preview)
    #expect(!original.requiresLoss && original.conversations.first?.string("id") == id)
    let file = URL(filePath: path).appending(path: "untracked")
    try "changes".write(to: file, atomically: true, encoding: .utf8)
    try await controls.confirm()
    let updated = try #require(controls.preview)
    #expect(updated.changed && updated.requiresLoss && !updated.confirmingLoss && !updated.deleteSessions)
    #expect(updated.confirmation != original.confirmation)
    try await controls.confirm()
    #expect(controls.preview?.confirmingLoss == true)
    #expect(FileManager.default.fileExists(atPath: file.path))
    try await controls.confirm()
    #expect(!FileManager.default.fileExists(atPath: path))
    try await bindWorkspace(repo.path)
    #expect(pane.reader.ready)
    #expect(pane.reader.position === primaryPosition)
    #expect(pane.reader.position.draft == "primary draft")
    pane.reader.stop()
    model.disconnect()
    try await home.waitForShutdown()
}

@Test func concurrentTextualLauncherUsesOneDaemon() async throws {
    let home = try TestHome()
    defer { try? FileManager.default.removeItem(at: home.root) }
    let daemon = try LocalDaemon(arguments: home.arguments, environment: home.environment)
    let textual = Process(), input = Pipe(), output = Pipe()
    let python = ProcessInfo.processInfo.environment["SOS_TEST_PYTHON"] ?? "/opt/homebrew/bin/python3"
    textual.executableURL = URL(filePath: python)
    textual.environment = home.environment
    textual.currentDirectoryURL = home.root
    textual.standardInput = input
    textual.standardOutput = output
    // Load only the standard-library startup module. No Python dependencies or
    // installed TUI are needed, and either launcher can win the socket lock.
    textual.arguments = ["-IB", "-c", """
        import asyncio, json, pathlib, sys
        sys.path.insert(0, sys.argv[1])
        import daemon_startup as startup
        startup.BUNDLED_DAEMON = pathlib.Path(sys.argv[2])
        async def main():
            first = True
            async def connect():
                nonlocal writer, first
                try:
                    reader, writer = await asyncio.open_unix_connection(sys.argv[3])
                except FileNotFoundError:
                    if first:
                        first = False
                        print('M', end='', flush=True)
                        assert sys.stdin.read(1) == 'G'
                    raise
                assert json.loads(await reader.readline())['type'] == 'daemon.ready'
            writer = None
            await startup.connect_or_start(connect, sys.argv[3])
            print('Y', flush=True)
            sys.stdin.read(1)
            writer.close()
            await writer.wait_closed()
        asyncio.run(main())
        """, TestHome.project.appending(path: "../tui/src/sos_tui").standardizedFileURL.path,
        Bundle.main.bundleURL.appending(path: "Contents/Helpers/sosd").path, home.socket.path]
    try textual.run()
    defer { try? input.fileHandleForWriting.close() }
    func expectSignal(_ value: String) async throws {
        let reader = output.fileHandleForReading
        try await TestHome.waitForOutput(output, from: textual)
        let signal = try reader.read(upToCount: 1)
        try #require(signal == Data(value.utf8))
    }
    try await expectSignal("M")
    try input.fileHandleForWriting.write(contentsOf: Data("G".utf8))
    let mac = try await daemon.connect()
    try await expectSignal("Y")
    try input.fileHandleForWriting.close()
    textual.waitUntilExit()
    #expect(textual.terminationStatus == 0)
    let log = try String(contentsOf: daemon.log, encoding: .utf8)
    #expect(log.components(separatedBy: "[sosd] Listening on").count == 2)
    try mac.close()
    try await home.waitForShutdown()
}

@Test func refuseOccupiedSocketAndUpdateActivation() async throws {
    let home = try TestHome()
    defer { try? FileManager.default.removeItem(at: home.root) }
    var environment = home.environment
    environment["XDG_DATA_HOME"] = home.root.path
    environment["XDG_STATE_HOME"] = "relative"
    let daemon = try LocalDaemon(arguments: home.arguments, environment: environment)
    #expect(daemon.log.path == home.root.path + "/.local/state/sos/sosd.log")
    let marker = home.root.appending(path: "sos/app/.install.lock/activating")
    try FileManager.default.createDirectory(at: marker, withIntermediateDirectories: true)
    await #expect(throws: ConnectionIssue.self) { _ = try await daemon.connect() }
    #expect(!FileManager.default.fileExists(atPath: daemon.log.path))
    try FileManager.default.removeItem(at: marker)
    try Data("keep".utf8).write(to: home.socket)
    await #expect(throws: ConnectionIssue.self) { _ = try await daemon.connect() }
    #expect(try String(contentsOf: home.socket, encoding: .utf8) == "keep")
}
