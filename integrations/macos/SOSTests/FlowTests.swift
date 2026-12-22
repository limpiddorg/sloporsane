import Foundation
import Testing
@testable import SOS

@Test func flowChunksAreOrderedAndNeverPublishAnIncompleteCatalog() throws {
    func part(_ index: Int64, _ text: String, requestId: String = "list") -> WireValue {
        .object(["requestId": .string(requestId), "type": .string("flow.chunk"),
                 "partIndex": .integer(index), "data": .string(text)])
    }
    func final(_ count: Int64) -> WireValue {
        .object(["requestId": .string("list"), "type": .string("flow.state"), "parts": .integer(count)])
    }
    var transfer = FlowTransfer(requestId: "list")
    #expect(throws: ConnectionIssue.self) { try transfer.receive(part(0, "{", requestId: "other")) }
    #expect(throws: ConnectionIssue.self) { try transfer.receive(part(1, "{")) }
    #expect(throws: ConnectionIssue.self) { try transfer.receive(final(0)) }
    let first = try transfer.receive(part(0, #"{"flows":[],"tasks":[],"runs":["#))
    #expect(first == nil)
    #expect(throws: ConnectionIssue.self) { try transfer.receive(part(0, "{")) }
    #expect(throws: ConnectionIssue.self) { try transfer.receive(final(2)) }
    let second = try transfer.receive(part(1, #"],"queues":[]}"#))
    #expect(second == nil)
    let bytes = try #require(try transfer.receive(final(2)))
    #expect(try FlowSnapshot.decode(bytes).runs.isEmpty)
    #expect(throws: ConnectionIssue.self) { try transfer.receive(final(2)) }
    #expect(throws: DecodingError.self) { try FlowSnapshot.decode(Data(#"{"flows":[],"tasks":[],"queues":[]}"#.utf8)) }
}

@Test func flowLabelsAndQueueOrderUseTheRecordedJobNotTheCurrentAgent() throws {
    let data = Data(#"""
    {"flows":[{"id":"f","version":3,"name":"Ship","stages":[[{"id":"a","name":"Compile"}]]}],
     "tasks":[{"id":"9","flowId":"f","request":"Build it","status":"waiting"}],
     "runs":[
        {"id":"x","flowId":"f","taskId":"9","sessionId":"one","agentId":"a","agentName":"Build",
         "runNumber":2,"flowVersion":1,"status":"failure","output":"Blocked","parents":[],"unread":true,"canResume":true},
        {"id":"y","flowId":"f","taskId":"9","sessionId":"two","agentId":"b","agentName":"Test",
         "status":"success","output":"Done","parents":["x"],"canResume":true},
        {"id":"z","flowId":"f","taskId":"9","sessionId":"three","agentId":"c","agentName":"Check",
         "status":"error","output":"Disconnected","parents":[]}],
     "queues":[{"flowId":"f","agentId":"review","sourceId":"a","runIds":["x"]},
               {"flowId":"f","agentId":"report","sourceId":"a","runIds":["x"]}],
     "batches":[{"flowId":"f","agentId":"review","agentName":"Review","version":1,"runIds":["y","x"]}]}
    """#.utf8)
    let snapshot = try FlowSnapshot.decode(data)
    #expect(snapshot.flows.first?.title == "Ship v3")
    #expect(snapshot.runs.map(\.title) == ["Build #2 · Flow v1", "Test #9", "Check #9"])
    #expect(snapshot.runs.map(\.canResume) == [true, false, false])
    #expect(snapshot.runs.map(\.label) == ["Failure", "Success", "Execution error"])
    #expect(snapshot.runs.filter(\.unread).map(\.id) == ["x"])
    #expect(snapshot.waiting(in: "f").map(\.runIds) == [["y", "x"], ["x"]])
}

@Test func flowForkRequiresTheRecordedJobSessionAndAnchor() throws {
    func job(id: String = "run", session: String = "source", anchor: String? = "work") throws -> FlowJob {
        var fields: [String: WireValue] = ["id": .string(id), "flowId": .string("flow"), "taskId": .string("task"),
            "agentId": .string("a"), "agentName": .string("Build"), "sessionId": .string(session),
            "status": .string("success"), "output": .string("Done"), "parents": .array([])]
        fields["anchor"] = anchor.map(WireValue.string)
        return try JSONDecoder().decode(FlowJob.self, from: JSONEncoder().encode(fields))
    }
    let source = try job()
    #expect(source.matchesFork(source))
    #expect(try !source.matchesFork(job(id: "other")))
    #expect(try !source.matchesFork(job(session: "independent")))
    #expect(try !source.matchesFork(job(anchor: "follow-up")))
    for invalid in try [job(session: ""), job(anchor: nil), job(anchor: " "), job(anchor: "steer_1")] {
        #expect(!invalid.matchesFork(invalid))
    }
}

// A protocol peer plays the editor. Only tests author definitions; the Mac app
// uses the watched launch workspace, just as when another client edits a graph.
private func saveBuildFlow(_ peer: DaemonConnection, id: String = "", agent: String) async throws -> String {
    let node: WireValue = .object([
        "id": .string("build"), "name": .string(agent), "mode": .string("sane"), "icon": .string("book"),
        "color": .string("blue"), "instructions": .string("Check the build"), "criterion": .string("Build passes"),
        "onSuccess": .string("Report"), "onFailure": .string("Report blockers"), "notify": .boolean(true),
        "notifySuccess": .boolean(true), "notifyFailure": .boolean(true), "scope": .string("flow"),
        "policy": .string("all"), "minimum": .integer(1), "rules": .array([])
    ])
    let definition = WireValue.object(["id": .string(id), "name": .string("Release"), "stages": .array([.array([node])])])
    let reply = try await peer.control("flow.save", ["flow": definition])
    return try #require(reply["flowId"]?.text)
}

@MainActor @Test func forkRunningJobOpensIndependentChatAndKeepsSourceAttached() async throws {
    try await withConversation("turns") { model, pane, _, input in
        let editor = try #require(model.catalog.cleanupPeer)
        let flow = try await saveBuildFlow(editor, agent: "Build")
        let catalog = model.flows, reader = pane.reader
        try await waitFor("watched Flow") { catalog.ready && catalog.snapshot?.flows.first?.id == flow }
        catalog.submit(flow, request: "Hold this turn")
        try await waitFor("job anchor") { catalog.ready && catalog.jobs.first?.anchor?.isEmpty == false }
        let job = try #require(catalog.jobs.first)
        let anchor = try #require(job.anchor)
        pane.select(job.sessionId, model: model)
        try await waitFor("running job") { reader.live.executing && reader.canForkFlow(job) }
        let source = try #require(reader.controlPeer)
        reader.position.draft = "Keep this in the job"
        #expect(!reader.canChangeHistory)
        reader.forkFlow(job)
        #expect(reader.forking && !reader.canForkFlow(job))
        reader.forkFlow(job)
        try await waitFor("live fork") { !reader.forking }
        let fork = try #require(reader.forkID)
        try await waitFor("independent chat listed") { model.catalog.snapshot.sessions.map(\.id) == [fork] }
        #expect(reader.controlPeer === source && reader.live.executing && pane.selected == job.sessionId)
        #expect(reader.position.draft == "Keep this in the job" && reader.flowJob?.id == job.id)

        let chat = ReadingPane()
        defer { chat.reader.stop() }
        chat.bind(model)
        chat.select(fork, model: model)
        try await waitFor("ordinary discussion") { chat.reader.idle }
        #expect(chat.reader.page?.records.contains { $0.role == "user" && $0.id == anchor } == true)
        chat.reader.forkFlow(job)
        #expect(!chat.reader.forking && chat.reader.flowJob == nil && chat.reader.position.draft.isEmpty)
        try input.write(contentsOf: Data("f".utf8))
        try await waitFor("original job finished") { !reader.live.executing && reader.flowJob?.failed == true && reader.canForkFlow(job) }
    }
}

@MainActor @Test func launchAndResumeOneFlowJobAcrossEditsAndClients() async throws {
    try await withConversation("turns") { model, pane, root, input in
        let active = try #require(model.current)
        let editor = try await model.readerConnection(for: active)
        let (ready, signal) = AsyncStream<Bool>.makeStream()
        let client = Task {
            defer { signal.finish() }
            try await editor.run(folder: root) { _ in signal.yield(true) }
        }
        defer { client.cancel() }
        let connected = await ready.first(where: { @Sendable _ in true })
        try #require(connected == true)
        let catalog = model.flows
        let flow = try await saveBuildFlow(editor, agent: "Build")
        try await waitFor("watched Flow") { catalog.ready && catalog.snapshot?.flows.first?.id == flow }
        catalog.submit(flow, request: "   ")
        #expect(!catalog.busy)
        catalog.submit(flow, request: "Hold this turn")
        catalog.submit(flow, request: "Duplicate")
        try await waitFor("job bound") { catalog.ready && catalog.jobs.first?.running == true }
        let job = try #require(catalog.jobs.first)
        #expect(!job.sessionId.isEmpty && job.sessionId != job.id)
        #expect(pane.reader.page == nil && model.catalog.snapshot.sessions.isEmpty)
        _ = try await saveBuildFlow(editor, id: flow, agent: "Compile")
        try await waitFor("edited Flow") { catalog.ready && catalog.snapshot?.flows.first?.version == 2 }
        #expect(catalog.jobs.map(\.title) == ["Build #1 · Flow v1"])
        let reader = pane.reader
        pane.select(job.sessionId, model: model)
        try await waitFor("job attachment") { reader.canQueueFlow && catalog.ready && reader.turn.secondsLeft() == 0 }
        #expect(!reader.discussion && reader.flowSession)
        reader.position.draft = "/new"
        reader.queueFlow()
        try await waitFor("literal Pending") { reader.live.queued?.string("text") == "/new" }
        #expect(reader.live.queued?.bool("interpretCommands") == false)
        let pending = try #require(reader.live.queued?["requestId"]?.text)
        reader.changePending(revision: pending, replacement: "/literal correction")
        try await waitFor("Pending updated") { reader.live.queued?.string("text") == "/literal correction" }
        reader.position.draft = "Other typing"
        try input.write(contentsOf: Data("f".utf8))
        // The fixture returns ordinary chat text, not a verdict. The daemon must
        // end this job with a technical error rather than launch another turn.
        try await waitFor("undelivered draft") { !reader.live.executing && catalog.ready && reader.canResumeFlow }
        #expect(reader.position.draft == "/literal correction\n\nOther typing")
        #expect(reader.live.queued == nil)
        let failed = try #require(reader.flowJob)
        #expect(failed.status == "error" && failed.unread && failed.id == job.id)
        let listed = try await editor.control("flow.list")
        #expect(listed["state"]?["runs"]?.items.first?.bool("unread") == true)
        catalog.acknowledge(failed)
        try await waitFor("native acknowledgement") { catalog.ready && reader.flowJob?.unread == false }
        let acknowledged = try await editor.control("flow.list")
        #expect(acknowledged["state"]?["runs"]?.items.first?.bool("unread") == false)
        reader.resumeFlow()
        let first = try #require(reader.turn.pending?.requestId)
        reader.resumeFlow(quick: true)
        #expect(reader.turn.pending?.requestId == first)
        try await waitFor("resume reply") {
            catalog.ready && reader.turn.pending == nil && reader.canResumeFlow && reader.flowJob?.unread == true &&
            reader.page?.records.contains { $0.text == "/literal correction\n\nOther typing" } == true
        }
        #expect(catalog.jobs.map(\.id) == [job.id])
        #expect(catalog.jobs.first?.sessionId == job.sessionId && catalog.jobs.first?.flowVersion == 1)
        _ = try await editor.control("flow.read", ["runId": .string(job.id)])
        try await waitFor("watch acknowledgement") { catalog.ready && reader.flowJob?.unread == false }
        reader.position.draft = "Keep this"
        reader.resumeFlow(quick: true)
        #expect(reader.turn.pending?.text == "Resume" && reader.position.draft == "Keep this")
        try await waitFor("quick resume") {
            catalog.ready && reader.turn.pending == nil && reader.canResumeFlow && reader.flowJob?.unread == true
        }
        _ = try await editor.control("flow.delete", ["runId": .string(job.id)])
        try await waitFor("stale job") { catalog.ready && catalog.jobs.isEmpty }
        reader.resumeFlow()
        reader.forkFlow(failed)
        #expect(!reader.forking && reader.turn.pending == nil && reader.position.draft == "Keep this")
        // A request already in transit when the job was removed also fails safely.
        let attached = try #require(reader.controlPeer)
        await #expect(throws: ConnectionIssue.self) {
            _ = try await attached.control("flow.resume", ["runId": .string(job.id),
                                                            "sessionId": .string(job.sessionId), "text": .string("Stale")])
        }
        #expect(catalog.snapshot?.tasks.first?.label == "No jobs")

        #expect(catalog.supportsTriggers && catalog.supportsTimers)
        for count in 1...2 {
            catalog.submit(flow, request: "Check the build \(count)")
            try await waitFor("deletable job") {
                catalog.ready && catalog.jobs.count == count && catalog.jobs.allSatisfy(\.canDelete)
            }
        }
        let selection = catalog.jobs
        catalog.deleteConfirmed(selection, scope: UUID())
        catalog.deleteConfirmed([selection[0], selection[0]], scope: catalog.scope)
        #expect(!catalog.busy)
        var confirmed = false
        catalog.deleteConfirmed(selection, scope: catalog.scope) { confirmed = true }
        try await waitFor("both native deletions confirmed") { catalog.ready && confirmed }
        #expect(catalog.jobs.isEmpty)
        #expect(catalog.snapshot?.tasks.count == 3 && catalog.snapshot?.tasks.allSatisfy { $0.label == "No jobs" } == true)
        let deleted = try await editor.control("flow.list")
        #expect(deleted["state"]?["runs"]?.items.isEmpty == true)
    }
}
