import Foundation
import Testing
import UserNotifications
@testable import SOS

@Test func menuAttentionUsesOnlyTheCurrentWatchSnapshot() throws {
    var snapshot = CatalogSnapshot()
    func update(_ json: String) throws -> MenuEvent? {
        let event = try JSONDecoder().decode(CatalogEvent.self, from: Data(json.utf8))
        _ = snapshot.apply(event)
        let item = try #require(snapshot.sessions.first)
        return MenuEvent.session(item, activity: snapshot.activity[item.id], summary: snapshot.attention[item.id], daemon: "local")
    }
    let waiting = try update(#"""
    {"type":"session.listed","sessions":[{"id":"a","title":"A","updatedAt":1,"workspace":"/work","unseenCompletion":true}],
     "activity":{"a":{"working":true,"waitingFor":"question"}},
     "attention":{"a":{"agents":3,"elapsedMs":5000,"eventId":"first"}}}
    """#)
    #expect(waiting?.status == "Reply needed" && waiting?.action == .open("a"))
    #expect(waiting?.agents == 3)
    let start = try #require(waiting?.started)
    #expect(abs(snapshot.sampledAt.timeIntervalSince(start) - 5) < 0.01)
    let next = try update(#"{"type":"sessions.changed","activity":{"a":{"working":true,"waitingFor":"bash_prompt"}},"attention":{"a":{"agents":1,"eventId":"second"}}}"#)
    #expect(next?.status == "Input needed" && waiting?.id != next?.id)
    let review = try update(#"{"type":"sessions.changed","activity":{},"attention":{"a":{"agents":0,"reviewStep":0,"eventId":"step"}}}"#)
    #expect(review?.status == "Review step 1" && review?.action == .open("a"))
    let finished = try update(#"{"type":"sessions.changed","activity":{},"attention":{}}"#)
    #expect(finished?.category == .replies && finished?.started == nil)
    let opened = try update(#"{"type":"sessions.changed","activity":{"a":{"working":false,"openedBy":"web"}}}"#)
    #expect(opened == nil)
}

@Test func separateApprovalsOnTheSameFlowJob() throws {
    let bytes = Data(#"{"id":"run","flowId":"flow","taskId":"1","agentId":"agent","agentName":"A","sessionId":"job","status":"running","output":"","parents":[],"unread":false}"#.utf8)
    let job = try JSONDecoder().decode(FlowJob.self, from: bytes)
    var snapshot = CatalogSnapshot()
    func approval(_ id: String) throws -> MenuEvent {
        let data = Data(#"{"type":"sessions.changed","activity":{"job":{"working":true,"waitingFor":"permission"}},"attention":{"job":{"agents":3,"elapsedMs":5000,"eventId":"\#(id)"}}}"#.utf8)
        _ = snapshot.apply(try JSONDecoder().decode(CatalogEvent.self, from: data))
        return try #require(MenuEvent.job(job, waitingFor: snapshot.activity[job.sessionId]?.waitingFor,
                                          summary: snapshot.attention[job.sessionId], ready: true, daemon: "local", workspace: "/work"))
    }
    let first = try approval("one"), second = try approval("two")
    #expect(snapshot.sessions.isEmpty && first.agents == 3 && first.started != nil)
    #expect(first.id != second.id && second.action == .open("job"))
}

@Test func menuNotificationsArePrivateAndDoNotReplay() throws {
    let bytes = Data(#"{"id":"run","flowId":"flow","taskId":"1","agentId":"agent","agentName":"Private name","sessionId":"job","status":"failure","output":"Private output","parents":[],"unread":true}"#.utf8)
    let job = try JSONDecoder().decode(FlowJob.self, from: bytes)
    func result(_ daemon: String, ready: Bool = true) throws -> MenuEvent {
        try #require(MenuEvent.job(job, ready: ready, daemon: daemon, workspace: "/secret"))
    }
    let first = try result("one"), second = try result("two")
    #expect(first.id != second.id && first.action == .open("job"))
    #expect(try result("one", ready: false).action == nil)
    var ledger = NotificationLedger()
    var settings = MenuOptions(notify: true)
    let requests = ledger.update([first, first], options: settings).add
    #expect(requests.count == 1)
    let request = try #require(requests.first)
    #expect(request.content.title == "Job failed")
    #expect(request.content.body == "Open SOS to view details." && request.content.userInfo.isEmpty)
    #expect(!request.identifier.contains("secret"))
    let disconnected = ledger.update([], options: settings)
    #expect(disconnected.remove == [first.id])
    ledger = try JSONDecoder().decode(NotificationLedger.self, from: JSONEncoder().encode(ledger))
    let reconnected = ledger.update([first], options: settings)
    #expect(reconnected.add.isEmpty)
    settings.titles = true
    let switched = ledger.update([second], options: settings)
    #expect(switched.add.first?.content.body == job.title)
    settings.titles = false
    settings.categories.remove(.quota)
    let low = MenuEvent.quota("account", daemon: "two")
    let muted = ledger.update([second, low], options: settings)
    #expect(muted.remove == [second.id] && muted.add.isEmpty)
    settings.categories.insert(.quota)
    let resumed = ledger.update([low], options: settings)
    #expect(resumed.add.isEmpty)
}

@MainActor @Test func menuBuoyDistinguishesZeroAndUnavailable() {
    #expect(MenuController.title(.percent, count: 2, percent: 0) == "0%")
    #expect(MenuController.title(.percent, count: 2, percent: nil) == "–")
    #expect(MenuController.title(.ring, count: 2, percent: nil) == "–")
    #expect(MenuController.title(.count, count: 2, percent: nil) == "2")
    #expect(MenuController.title(.icon, count: 2, percent: 30).isEmpty)
}

@MainActor @Test func menuFollowsWebDecisionWithoutOpeningTheSession() async throws {
    try await withConversation("decisions") { model, pane, _, pipe in
        pane.newChat(model)
        try await waitFor("new chat") { pane.reader.ready }
        pane.reader.setSlop(true)
        try await waitFor("Slop") { pane.reader.attachedInSlop }
        pane.reader.position.draft = "Save settings · Complete while detached"
        pane.reader.sendDraft()
        try await waitFor("approval") { MenuActivity(model).attention.first?.status == "Approval needed" }
        let id = try #require(pane.selected)
        let key = try #require(MenuActivity(model).attention.first?.id)
        pane.reader.stop()
        try await waitFor("menu only") { model.catalog.snapshot.activity[id]?.openedBy == nil }
        #expect(MenuActivity(model).attention.first?.id == key)
        try pipe.write(contentsOf: Data("\(id)\na".utf8))
        try await waitFor("web decision") {
            let events = MenuActivity(model)
            return events.attention.isEmpty && events.running.first?.action == .open(id) && model.catalog.snapshot.activity[id]?.openedBy == nil
        }
        try pipe.write(contentsOf: Data("f".utf8))
        try await waitFor("unread result") { MenuActivity(model).attention.first?.category == .replies }
        #expect(model.catalog.snapshot.sessions.first { $0.id == id }?.unseenCompletion == true)
        #expect(model.catalog.snapshot.activity[id]?.openedBy == nil)
    }
}
