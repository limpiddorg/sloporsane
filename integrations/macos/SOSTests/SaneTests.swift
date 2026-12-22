import Foundation
import Testing
@testable import SOS

private func wire(_ json: String) throws -> WireValue {
    try JSONDecoder().decode(WireValue.self, from: Data(json.utf8))
}

private let objectiveInfo = #"""
{"objective_plans":[{"id":"old","content":[{"type":"text","text":"First"}],"objective_stack":"Swift"},{"id":"new"}],
 "objective_plan_turns":[{"message_id":"one","objective_id":"old","updated":true},{"message_id":"two","objective_id":"old","updated":false},
                         {"message_id":"three","objective_id":"new","updated":true}],"implementation_branches":[]}
"""#
private let branchInfo = #"""
{"objective_plans":[{"id":"old"},{"id":"new"}],"active_implementation_id":"child",
 "implementation_branches":[{"objective_id":"old","id":"child"}],"implementation_view":true}
"""#

@Test func saneDrawerOpensOnlyItsDisplayedVersion() throws {
    let source = try wire(objectiveInfo)
    let current = try #require(SaneObjective(info: source, message: "three"))
    let browsed = try #require(SaneObjective(info: source, message: "three", browsing: "old"))
    #expect(current.id == "new" && browsed.id == "old")
    #expect(SaneObjective(info: source, message: "one")?.title == "Objective plan · updated")
    #expect(SaneObjective(info: source, message: "two")?.title == "Objective plan")
    #expect(SaneObjective(info: source, message: "intermediate") == nil)
    #expect(browsed.versions[browsed.index].saneMessageText == "First")
    #expect(source["objective_plans"]?.items.last?.string("id") == "new")
    let name = UUID().uuidString
    let store = try #require(UserDefaults(suiteName: name))
    defer { store.removePersistentDomain(forName: name) }
    var settings = SaneDefaults(store)
    #expect(!settings.reviewFirst && settings.pace == .everything)
    let opened = try wire(branchInfo)
    for pace in SanePace.allCases {
        for review in [true, false] {
            settings.reviewFirst = review
            settings.pace = pace
            settings.save(to: store)
            #expect(SaneDefaults(store) == settings)
            let launch = try #require(SaneOpening(objective: browsed.id, info: source, defaults: settings))
            #expect(launch.objective == "old" && launch.request(parent: "parent").type == "implementation.open")
            let first = try #require(launch.firstCommand(session: "child", info: opened))
            let fields = first.fields(session: "child")
            if review {
                #expect(first.type == "message.send" && fields["text"]?.text == "Implementation plan request")
                #expect(fields["implementation_request"]?.flag == true && fields["mode"]?.text == "sane")
                #expect(fields["pace"] == nil && fields["phase"] == nil)
                let accept = SaneCommand.accept(launch.defaults.pace)
                #expect(accept.type == "implementation.start" && accept.fields(session: "child")["pace"]?.text == pace.rawValue)
            } else {
                #expect(first.type == "implementation.auto_plan" && fields["pace"]?.text == pace.rawValue)
                #expect(fields["sessionId"]?.text == "child" && fields["text"] == nil)
            }
            #expect(launch.firstCommand(session: "other", info: opened) == nil)
        }
    }
    let returned = try wire(branchInfo.replacingOccurrences(of: "true", with: "false"))
    let reopen = try #require(SaneOpening(objective: "old", info: returned, defaults: settings))
    #expect(reopen.request(parent: "parent").type == "implementation.view")
    #expect(reopen.branch == "child" && reopen.firstCommand(session: "child", info: opened) == nil)
    #expect(SaneOpening(objective: "new", info: returned, defaults: settings) == nil)
    #expect(SaneOpening(objective: "foreign", info: source, defaults: settings) == nil)
    #expect(SaneOpening(objective: "old", info: opened, defaults: settings) == nil)
}

@MainActor @Test func planningCommandsStayLocalAndRespectAvailability() throws {
    let reader = SessionReader()
    var performed: [ReaderCommand] = []
    let actions = ReaderActions(available: [.environment, .newChat, .resume]) { performed.append($0) }
    let info = try wire(#"{"skills":[{"name":"model"},{"name":"undo"}]}"#)
    let planning = ComposerCommands.implementation(info: info, planning: true, actions: actions)
    let review = ComposerCommands.implementation(info: info, planning: false, actions: actions)
    #expect(review.available == ["connect", "model", "permissions", "mcps"])
    let settings: [String: EnvironmentSection] = ["model": .models, "permissions": .permissions, "mcps": .mcps, "connect": .providers]
    for (name, section) in settings {
        #expect(try planning.parse("  /" + name) == .local(name, ""))
        try planning.performLocal(name, reader: reader, actions: actions)
        #expect(reader.environmentSection == section && performed.last == .environment)
    }
    for name in ["new", "resume", "compact", "recap"] {
        #expect(try planning.parse("/" + name) == .local(name, ""))
        #expect(throws: ConnectionIssue.self) { _ = try review.parse("/" + name) }
    }
    for invalid in ["/undo", "/worktree", "/btw hello", "/model unexpected", "/unknown"] {
        #expect(throws: ConnectionIssue.self) { _ = try planning.parse(invalid) }
    }
    let unavailable = ComposerCommands.implementation(info: info, planning: true, actions: nil)
    #expect(throws: ConnectionIssue.self) { _ = try unavailable.parse("/model") }
    #expect(throws: ConnectionIssue.self) { try planning.performLocal("model", reader: reader, actions: nil) }
    #expect(performed.count == settings.count && reader.sane.pending == nil)
}

@Test func planningSkillsUseOrdinarySaneMessagesAndPreserveRawInput() throws {
    let info = try wire(#"{"skills":[{"name":"trace"},{"name":"check"}]}"#)
    let catalog = ComposerCommands.implementation(info: info, planning: true, actions: nil)
    let raw = #""two words" src/file.swift"#
    let text = "/trace /check " + raw
    guard case .message(let skills) = try catalog.parse(text) else { Issue.record("Expected skill invocations"); return }
    let command = SaneCommand.chat(text, skills), fields = command.fields(session: "child")
    #expect(command.type == "message.send" && fields["mode"]?.text == "sane" && fields["text"]?.text == text)
    #expect(fields["implementation_request"] == nil && fields["phase"] == nil)
    let invocations = try #require(fields["skills"]?.items)
    #expect(invocations.map { $0.string("name") } == ["trace", "check"])
    #expect(invocations.map { $0.string("input") } == [raw, raw])
    #expect(try catalog.parse("Mention /trace in prose") == .message([]))
    #expect(SaneCommand.chat("Explain").fields(session: "child")["skills"] == nil)
    #expect(SaneCommand.plan.fields(session: "child")["skills"] == nil)
    #expect(throws: ConnectionIssue.self) { _ = try catalog.parse(String(repeating: "/trace ", count: 7)) }
}

@Test func saneHistoryVerifiesParentAndRequestedBranch() throws {
    func start(_ session: String, _ parent: String) -> Data {
        Data("""
        {"type":"session.attach_started","requestId":"r","sessionId":"\(session)","messageCount":0,
         "session":{"id":"\(session)","title":"","workspace":"/tmp","updatedAt":0,"discussion_id":"\(parent)"},
         "page":{"first":"","last":"","hasOlder":false,"hasNewer":false}}
        """.utf8)
    }
    for type in ["session.attach", "implementation.open", "implementation.view"] {
        let pending = SessionRequest(type: type, requestId: "r", sessionId: "parent", branchId: type == "implementation.view" ? "child" : nil)
        var staging = HistoryTransfer(pending)
        #expect(throws: ConnectionIssue.self) { _ = try staging.receive(start("child", "foreign")) }
        if type == "implementation.view" {
            #expect(throws: ConnectionIssue.self) { _ = try staging.receive(start("different", "parent")) }
        }
        #expect(try staging.receive(start("child", "parent")) == nil)
        let page = try staging.receive(Data(#"{"type":"session.attached","requestId":"r","sessionId":"child","messageCount":0}"#.utf8))
        #expect(page?.session.discussion_id == "parent")
    }
    var closing = HistoryTransfer(SessionRequest(type: "implementation.close", requestId: "r", sessionId: "parent"))
    #expect(throws: ConnectionIssue.self) { _ = try closing.receive(start("child", "parent")) }
    #expect(try closing.receive(start("parent", "")) == nil)
}

@Test func saneInspectionTracksConfirmedImportsNotTechnicalValidation() throws {
    func run(status: String, cursor: Int, reviewed: Bool = false, built: Bool = true, version: Int = 1) throws -> SaneRun {
        SaneRun(value: try wire("""
        {"status":"\(status)","active_duration_ms":8500,"work_step":1,"review_step":\(cursor),"version_count":\(version),
         "plan":{"steps":[{},{}]},"steps":[{"whole":{"complete":true,"reviewed":\(cursor > 0)}},
         {"whole":{"complete":\(built),"reviewed":\(reviewed)},"validation":{"started":true,"complete":true}}]}
        """))
    }
    let active = try run(status: "running", cursor: 0, built: false)
    var state = SaneState()
    let now = ContinuousClock.now
    state.update(active, previous: nil, archive: false, now: now)
    #expect(state.selection == .step(1))
    #expect(state.activeSince == now - .milliseconds(8500))
    state.selection = .plan
    let interrupted = try run(status: "interrupted", cursor: 0, built: false)
    state.update(interrupted, previous: active, archive: false)
    #expect(state.activeSince == nil && state.selection == .plan)
    state.update(interrupted, previous: nil, archive: false)
    #expect(state.selection == .step(1) && interrupted.interrupted)
    let technical = try run(status: "completed", cursor: 0)
    state.selection = .step(0)
    state.update(technical, previous: interrupted, archive: false)
    #expect(technical.built && !technical.finished && state.selection == .step(0))
    let first = try run(status: "completed", cursor: 1)
    state.update(first, previous: technical, archive: false)
    #expect(!first.finished && state.selection == .step(1))
    let accepted = try run(status: "completed", cursor: 2, reviewed: true)
    state.update(accepted, previous: first, archive: false)
    #expect(accepted.finished && state.selection == .conclusion)
    state.update(accepted, previous: nil, archive: true)
    #expect(state.selection == .step(0))
    #expect(try !run(status: "completed", cursor: 2).finished)
    let revised = try run(status: "running", cursor: 1, built: false, version: 2)
    state.update(revised, previous: first, archive: false)
    #expect(state.selection == .step(1))
}

@Test func discussionPreviewKeepsTheArchivedSelectionApartFromTheLiveCursor() throws {
    let active = SaneRun(value: try wire(#"{"status":"running","version_count":2,"review_step":0,"work_step":1}"#))
    let revised = SaneRun(value: try wire(#"{"status":"running","version_count":3,"review_step":0,"work_step":0}"#))
    var state = SaneState()
    state.update(active, previous: nil, archive: false)
    state.revisions = [7]
    state.switchVersion(0)
    #expect(state.past?.revision == 7 && state.inspection == .plan)
    state.past?.run = SaneRun(value: try wire(#"{"status":"archived","revision":7}"#))
    state.inspection = .substep(1, 2)
    state.readingDiscussion = true
    state.update(revised, previous: active, archive: false)
    state.readingDiscussion = false
    #expect(state.past?.index == 0 && state.past?.run?.status == "archived")
    #expect(state.inspection == .substep(1, 2))
    #expect(state.selection == .step(0))
    state.switchVersion(nil)
    #expect(state.past == nil && state.inspection == .step(0))
}

@MainActor @Test func saneActivityUsesBoundariesRatherThanAnnouncements() throws {
    let step = try wire(#"{"substeps":[{"announced":true},{"started":true},{"finalized":true},{"unnecessary":true},{"complete":true}]}"#)
    #expect(SaneRun.progress(step) == 3)
    let records = try wire(#"[{"id":"a"},{"id":"a"},{"id":"compaction-status-1","content":[{"type":"text","text":"started"}]},{"id":"summary","compaction":{}},{"id":"next"}]"#)
    #expect(SaneActivity.sections(records.items) == [0..<2, 2..<4, 4..<5])
    let split = try wire(#"[{"model_call":{"duration_ms":1000,"output_tokens":6}},{"model_call":{"duration_ms":100}},{"model_call":{"duration_ms":3000,"output_tokens":10}},{"content":[{"type":"text","text":"Result"}]},{}]"#)
    #expect(SaneActivity.sections(split.items) == [0..<3, 3..<4, 4..<5])
    #expect(SaneActivity.throughput(split.items[0..<3]) == "4.0 tok/s")
    #expect(SaneActivity.throughput(split.items[1..<2]) == nil)
}
