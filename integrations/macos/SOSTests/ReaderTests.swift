import SwiftUI
import Testing
@testable import SOS

@MainActor @Test func longDraftScrollsInsideCompactEditor() throws {
    let position = ReadingPosition(), focus = DraftFocus()
    position.draft = String(repeating: "A full line of text\n", count: 12)
    let editor = DraftEditor(position: position, focus: focus, maxHeight: 80, commands: nil) { _ in false }
    let host = NSHostingView(rootView: editor.fixedSize(horizontal: false, vertical: true).frame(width: 240))
    host.setFrameSize(host.fittingSize)
    host.layoutSubtreeIfNeeded()
    let text = try #require(focus.view)
    let viewport = try #require(text.enclosingScrollView)
    #expect((60...80).contains(viewport.frame.height))
    #expect(text.frame.height > viewport.contentSize.height)
}

@MainActor @Test func restoreMidTurnWithoutOpeningOtherSessions() async throws {
    let home = try TestHome()
    defer { try? FileManager.default.removeItem(at: home.root) }
    let process = Process(), input = Pipe()
    process.executableURL = URL(filePath: ProcessInfo.processInfo.environment["SOS_TEST_PYTHON"] ?? "/opt/homebrew/bin/python3")
    process.arguments = ["-IB", TestHome.project.appending(path: "Tests/reader_worker.py").path,
                         Bundle.main.bundleURL.appending(path: "Contents/Helpers/sosd").path]
    process.environment = home.environment
    process.currentDirectoryURL = home.root
    process.standardInput = input
    try process.run()
    defer {
        try? input.fileHandleForWriting.close()
        process.waitUntilExit()
        #expect(process.terminationStatus == 0)
    }
    let daemon = try LocalDaemon(arguments: ["SOS", "--socket", home.root.appending(path: "s").path], environment: home.environment)
    let model = WorkspaceModel(localDaemon: daemon)
    let a = ReadingPane(), b = ReadingPane()
    defer { a.reader.stop(); b.reader.stop(); model.disconnect() }
    func until(_ goal: String, _ predicate: () -> Bool) async throws {
        let deadline = ContinuousClock.now + .seconds(15)
        while !predicate() && process.isRunning && ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(30))
        }
        let failure = model.failure ?? model.catalog.failure ?? a.reader.failure ?? b.reader.failure ?? "Timeout"
        try #require(predicate(), "\(goal): \(failure)")
    }
    let ready = home.root.appending(path: "ready")
    try await until("fixture") { FileManager.default.fileExists(atPath: ready.path) }
    let id = try String(contentsOf: ready, encoding: .utf8)
    model.open(home.root)
    try await until("unread completion") {
        model.catalog.ready && model.catalog.snapshot.sessions.contains { $0.unseenCompletion == true }
    }
    let unread = try #require(model.catalog.snapshot.sessions.first { $0.id != id })
    #expect(unread.unseenCompletion == true)
    #expect(model.catalog.snapshot.activity[unread.id]?.openedBy == nil)
    #expect(model.catalog.snapshot.activity[id]?.openedBy == "web")
    let preview = try await model.catalog.preview(unread.id)
    #expect(preview == "Complete while detached")
    #expect(model.catalog.snapshot.sessions.first { $0.id == unread.id }?.unseenCompletion == true)
    #expect(model.catalog.snapshot.activity[unread.id]?.openedBy == nil)
    model.catalog.refresh()
    try input.fileHandleForWriting.write(contentsOf: Data("r".utf8))
    try await until("watched rename") { model.catalog.matching("Renamed by web", unreadOnly: false).first?.id == id }
    for pane in [a, b] {
        pane.bind(model)
        pane.select(id, model: model)
    }
    try await until("concurrent reads") { a.reader.ready && b.reader.ready }
    #expect(!model.catalog.canDelete(id))
    model.catalog.setPinned(id, pinned: true)
    try await until("attached pin") {
        model.catalog.editable(id) && model.catalog.snapshot.sessions.first { $0.id == id }?.pinned == true
    }
    model.catalog.setTags(id, text: "Shared shared")
    try await until("attached tags") {
        model.catalog.editable(id) && model.catalog.snapshot.sessions.first { $0.id == id }?.tags == ["shared"]
    }
    model.catalog.rename(id, title: "Native title")
    try await until("attached rename") {
        model.catalog.editable(id) && model.catalog.matching("Native title shared", unreadOnly: false).first?.id == id
    }
    let connection = try #require(model.catalog.cleanupPeer)
    for session in [id, unread.id] {
        try await model.catalog.apply(.addTags(["review"]), to: session, on: connection)
    }
    try await until("batch tag preserves existing tags") {
        model.catalog.matching("ntvtl", unreadOnly: false, tags: ["shared", "review"]).first?.id == id &&
        model.catalog.matching("", unreadOnly: true, tags: ["review"]).map(\.id) == [unread.id]
    }
    await #expect(throws: ConnectionIssue.self) {
        try await model.catalog.apply(.delete, to: id, on: connection)
    }
    func window(_ pane: ReadingPane) -> NSWindow {
        let window = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 720, height: 480),
                              styleMask: [.titled, .closable, .resizable], backing: .buffered, defer: false)
        window.isReleasedWhenClosed = false
        window.tabbingIdentifier = "ReaderTests"
        let actions = ReaderActions(available: [.latest]) { _ in pane.reader.navigate("latest") }
        window.contentView = NSHostingView(rootView: ConversationView(reader: pane.reader, actions: actions, retry: {}))
        return window
    }
    let first = window(a), second = window(b)
    defer { first.close(); second.close() }
    first.makeKeyAndOrderFront(nil)
    first.addTabbedWindow(second, ordered: .above)
    second.makeKeyAndOrderFront(nil)
    #expect(first.tabbedWindows?.count == 2)
    let old = a.reader.generation
    a.reader.position.draft = "first"
    b.reader.position.draft = "second"
    b.reader.position.anchor = b.reader.page?.records.first?.identity
    b.reader.position.offset = 0
    b.reader.position.following = false
    first.makeKeyAndOrderFront(nil)
    model.wake()
    a.bind(model)
    b.bind(model)
    try await until("reconnect") { model.current != nil && model.catalog.ready }
    a.bind(model)
    b.bind(model)
    try await until("restored") { a.reader.ready && b.reader.ready }
    #expect(a.reader.generation != old)
    try a.reader.receive(.object(["type": .string("execution.completed"), "sessionId": .string(id)]), generation: old)
    #expect(a.reader.live.executing && a.reader.live.turn == "in-progress")
    #expect(a.reader.live.queued?["requestId"]?.text == "pending")
    #expect(a.reader.position.draft == "first" && b.reader.position.draft == "second")
    #expect(a.reader.position.following && !b.reader.position.following)
    #expect(b.reader.position.anchor == b.reader.page?.records.first?.identity)
    #expect(model.catalog.snapshot.sessions.first { $0.id == unread.id }?.unseenCompletion == true)
    #expect(model.catalog.snapshot.activity[unread.id]?.openedBy == nil)
    await #expect(throws: ConnectionIssue.self) {
        try await model.catalog.apply(.delete, to: unread.id, on: connection)
    }
    let restoredConnection = try #require(model.catalog.cleanupPeer)
    try await model.catalog.apply(.delete, to: unread.id, on: restoredConnection)
    try await until("delete detached conversation") {
        model.catalog.ready && !model.catalog.snapshot.sessions.contains { $0.id == unread.id }
    }
    #expect(model.catalog.nextOffer == nil)
    #expect(model.catalog.snapshot.sessions.contains { $0.id == id })
    try input.fileHandleForWriting.write(contentsOf: Data("f".utf8))
    try await until("web and native completion") {
        FileManager.default.fileExists(atPath: home.root.appending(path: "completed").path) && !a.reader.live.executing &&
        a.reader.page?.records.contains { $0.text.contains("Shared **answer**") } == true && b.reader.hasUpdates
    }
    #expect(a.reader.live.queued == nil)
    #expect(b.reader.page?.records.contains { $0.text.contains("Shared **answer**") } == false)
    second.makeKeyAndOrderFront(nil)
    b.reader.navigate("latest")
    try await until("explicit jump") { b.reader.canNavigate && b.reader.position.following }
    #expect(b.reader.page?.records.filter { $0.role == "user" }.count == 1)
    #expect(b.reader.page?.records.contains { $0.text.contains("Shared **answer**") } == true)
    let answer = try #require(b.reader.page?.records.first { $0.text.contains("Shared **answer**") })
    guard case .code("let value = 42", language: "swift") = answer.blocks.last else {
        Issue.record("Missing Swift code block")
        return
    }
}

@MainActor @Test func disabledReaderCommandHasNoEffect() {
    var executed: [ReaderCommand] = []
    let actions = ReaderActions(available: [.latest]) { executed.append($0) }
    actions.perform(.older)
    actions.perform(.latest)
    #expect(executed == [.latest])
}
