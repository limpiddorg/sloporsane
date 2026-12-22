import Foundation
import Testing
@testable import SOS

@MainActor
func withConversation(_ scenario: String, run: (WorkspaceModel, ReadingPane, URL, FileHandle) async throws -> Void) async throws {
    let home = try TestHome()
    defer { try? FileManager.default.removeItem(at: home.root) }
    let worker = Process(), input = Pipe()
    worker.executableURL = URL(filePath: ProcessInfo.processInfo.environment["SOS_TEST_PYTHON"] ?? "/opt/homebrew/bin/python3")
    worker.arguments = ["-IB", TestHome.project.appending(path: "Tests/reader_worker.py").path,
                        Bundle.main.bundleURL.appending(path: "Contents/Helpers/sosd").path, scenario]
    worker.environment = home.environment
    worker.currentDirectoryURL = home.root
    worker.standardInput = input
    try worker.run()
    defer {
        try? input.fileHandleForWriting.close()
        worker.waitUntilExit()
        #expect(worker.terminationStatus == 0)
    }
    let daemon = try LocalDaemon(arguments: ["SOS", "--socket", home.root.appending(path: "s").path], environment: home.environment)
    let model = WorkspaceModel(localDaemon: daemon)
    let pane = ReadingPane()
    defer { pane.reader.stop(); model.disconnect() }
    try await waitFor("provider") { FileManager.default.fileExists(atPath: home.root.appending(path: "ready").path) }
    model.open(home.root)
    try await waitFor("catalog") { model.catalog.ready }
    pane.bind(model)
    try await run(model, pane, home.root, input.fileHandleForWriting)
}

@MainActor @Test func competingSendRestoresOnlyRejectedInput() {
    let reader = SessionReader()
    let send = SessionRequest(type: "message.send", text: "my submission")
    reader.turn.pending = send
    reader.position.draft = "new typing"
    let observed = WireValue.object(["type": .string("message.accepted"), "turnRequestId": .string("web")])
    reader.receiveTurn(observed)
    reader.live.apply(observed)
    #expect(reader.live.turn == "web" && reader.turn.pending?.requestId == send.requestId)
    let rejection = WireValue.object(["type": .string("request.failed"), "requestId": .string(send.requestId),
                                      "code": .string("send_cooldown"), "retryAfterMs": .integer(8400)])
    reader.receiveTurn(rejection)
    reader.receiveTurn(rejection)
    #expect(reader.position.draft == "my submission\n\nnew typing")
    #expect(reader.turn.pending == nil && reader.turn.secondsLeft() > 0)
    #expect(reader.live.executing && reader.live.turn == "web")
}

@MainActor @Test func confirmedSendFollowsLatestOnlyInSendingWindow() async throws {
    try await withConversation("turns") { model, pane, _, input in
        let reader = pane.reader
        pane.newChat(model)
        try await waitFor("new chat") { reader.ready }
        // Fill more than one page without waiting for eleven withdrawal windows.
        for index in 1...11 {
            let text = "Turn \(index)"
            let workspace = reader.composing ? reader.draftWorkspace : nil
            reader.perform(SessionRequest(type: "message.send", workspace: workspace, mode: "sane", text: text))
            try await waitFor(text) { reader.canChangeHistory && reader.page?.records.contains { $0.text == text } == true }
        }
        let id = try #require(pane.selected)
        try await waitFor("listing") { model.catalog.snapshot.sessions.contains { $0.id == id } }
        let observer = ReadingPane()
        defer { observer.reader.stop() }
        observer.bind(model)
        observer.select(id, model: model)
        try await waitFor("second window") { observer.reader.canNavigate }
        for window in [reader, observer.reader] {
            window.navigate("before")
            try await waitFor("older page") { window.canNavigate && window.page?.bounds.hasNewer == true }
            #expect(!window.position.following)
        }
        let bookmark = try #require(observer.reader.position.anchor)
        let text = "Hold this turn"
        reader.position.draft = text
        reader.sendDraft()
        #expect(!reader.position.following && reader.turn.pending?.type == "message.send")
        try await waitFor("confirmed send") {
            reader.position.following && reader.page?.records.contains { $0.text == text } == true && observer.reader.live.executing
        }
        try input.write(contentsOf: Data("f".utf8))
        try await waitFor("latest reply") {
            reader.canChangeHistory && !observer.reader.live.executing &&
                reader.page?.records.last(where: { $0.role == "user" || $0.role == "assistant" })?.role == "assistant"
        }
        #expect(reader.position.following && reader.position.anchor == nil && reader.position.offset == nil)
        #expect(reader.page?.bounds.hasNewer == false)
        #expect(!observer.reader.position.following && observer.reader.position.anchor == bookmark)
        #expect(observer.reader.page?.bounds.hasNewer == true)
    }
}

@MainActor @Test func withdrawAndRecallWithoutLosingTyping() async throws {
    try await withConversation("turns") { model, pane, _, _ in
        pane.newChat(model, temporary: true)
        let reader = pane.reader
        try await waitFor("temporary chat") { reader.ready }
        reader.setSlop(true)
        try await waitFor("mode") { reader.attachedInSlop }
        reader.position.draft = "Hold this turn"
        reader.sendDraft()
        reader.position.draft = "first version"
        try await waitFor("acceptance") { reader.live.executing && reader.turn.withdrawal != nil }
        let id = try #require(pane.selected)
        #expect(reader.page?.session.ephemeral == true)
        try await waitFor("listing") { model.catalog.snapshot.sessions.contains { $0.id == id } }
        let observer = ReadingPane()
        defer { observer.reader.stop() }
        observer.bind(model)
        observer.select(id, model: model)
        reader.sendDraft()
        try await waitFor("pending") { reader.live.queued != nil && observer.reader.live.queued != nil }
        #expect(observer.reader.turn.withdrawal == nil && !observer.reader.canSubmit)
        #expect(observer.reader.turn.secondsLeft() > 0)
        let revision = try #require(reader.live.queued?["requestId"]?.text)
        reader.changePending(revision: revision, replacement: "second version")
        try await waitFor("replacement") { reader.live.queued?.string("text") == "second version" }
        reader.changePending(revision: revision)
        #expect(reader.turn.pending == nil)
        reader.position.draft = "new typing"
        reader.changePending(revision: try #require(reader.live.queued?["requestId"]?.text))
        try await waitFor("recall") { reader.live.queued == nil && observer.reader.live.queued == nil }
        #expect(reader.position.draft == "second version\n\nnew typing")
        reader.sendDraft()
        try await waitFor("second pending") { reader.live.queued != nil }
        reader.position.draft = "latest typing"
        reader.withdraw()
        try await waitFor("withdrawal") { !reader.live.executing && !observer.reader.live.executing && reader.request == nil }
        #expect(reader.position.draft == "Hold this turn\n\nsecond version\n\nnew typing\n\nlatest typing")
        #expect(observer.reader.position.draft.isEmpty)
        #expect(reader.page?.records.isEmpty == true)
        reader.sendDraft()
        try await waitFor("resumed send") { reader.live.executing }
        reader.cancelExecution()
        try await waitFor("terminal cancellation") { !reader.live.executing && reader.turn.cancelling == nil }
        #expect(reader.turn.notice?.contains("cancelled") == true)
    }
}
