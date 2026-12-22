import Foundation
import Testing
@testable import SOS

private func frame(_ type: String, _ fields: [String: Any]) throws -> Data {
    var payload: [String: Any] = ["type": "session." + type, "sessionId": "s", "requestId": "r"]
    payload.merge(fields) { _, value in value }
    return try JSONSerialization.data(withJSONObject: payload)
}

private func start(_ count: Int) throws -> Data {
    try frame("attach_started", ["messageCount": count,
        "session": ["id": "s", "title": "Test", "workspace": "/tmp", "updatedAt": 0] as [String: Any],
        "page": ["first": "a", "last": "b", "hasOlder": true, "hasNewer": true] as [String: Any]])
}

private func chunk(_ data: String, message: Int = 0, part: Int = 0, last: Bool = true) throws -> Data {
    try frame("history_chunk", ["messageIndex": message, "partIndex": part, "last": last, "data": data])
}

private let request = SessionRequest(type: "session.attach", requestId: "r", sessionId: "s")
private let first = #"{"id":"a","role":"assistant","textPart":0,"content":[{"type":"text","text":"Café"}]}"#
private let second = #"{"id":"a","role":"assistant","textPart":2,"content":[]}"#
private let group = #"{"id":"g","role":"activity","count":2,"content":[]}"#

@Test func emptyActivityIsNotAnExpandableRow() throws {
    let empty = #"{"id":"g","role":"activity","count":0,"content":[]}"#
    let answer = #"{"id":"a","role":"assistant","content":[],"metadata":{"model":"mock","reasoning":"high","duration_ms":2600}}"#
    let decoder = JSONDecoder()
    #expect(try !decoder.decode(HistoryRecord.self, from: Data(empty.utf8)).showsActivity)
    #expect(try decoder.decode(HistoryRecord.self, from: Data(group.utf8)).showsActivity)
    #expect(try decoder.decode(HistoryRecord.self, from: Data(answer.utf8)).footer == "mock · high · 2s")
}

@Test func refusalUsesOnlySavedAuthorizationTarget() throws {
    let row = #"{"activityIndex":0,"kind":"tool","toolName":"bash","arguments":{"command":"summary"},"result":{"isError":true,"metadata":{"permissions":[{"decision":"ai_refused","confidence":0.125}],"refused_message_id":"ref","refused_action":{"tool":"bash","arguments":{"command":"saved"},"working_directory":"/project/sub","workspace":"/project"}}}}"#
    var transfer = HistoryTransfer(SessionRequest(type: "session.activity_detail", requestId: "r", sessionId: "s", groupId: "g", activityIndex: 0))
    _ = try transfer.receive(frame("attach_started", ["messageCount": 1, "purpose": "activity-detail", "groupId": "g", "activityIndex": 0,
        "session": ["id": "s", "title": "Test", "workspace": "/tmp", "updatedAt": 0] as [String: Any],
        "page": ["first": "g", "last": "g", "hasOlder": false, "hasNewer": false] as [String: Any]]))
    _ = try transfer.receive(chunk(String(group.dropLast()) + #","activities":["# + row + "]}"))
    let page = try transfer.receive(frame("attached", ["messageCount": 1]))
    let detail = try #require(page?.records.first?.activities?.first)
    #expect(detail.refusalID == "ref")
    #expect(detail.approvalTarget?.string("workspace") == "/project")
    #expect(detail.formattedArguments?.contains("saved") == true)
    #expect(detail.formattedArguments?.contains("summary") == false)
    #expect(detail.refusalLabel.contains("12.5%"))
    for field in ["refused_message_id", "working_directory", "refused_action", "ai_refused"] {
        let legacy = try JSONDecoder().decode(ActivityItem.self, from: Data(row.replacingOccurrences(of: field, with: "old").utf8))
        #expect(legacy.approvalTarget == nil)
    }
}

@Test func statisticsUseModelTimeNotToolTime() throws {
    let row = #"{"id":"g","role":"activity","content":[],"duration_ms":65070,"model_call":{"duration_ms":2000,"output_tokens":21}}"#
    let record = try JSONDecoder().decode(HistoryRecord.self, from: Data(row.utf8))
    #expect(record.statistics == "1m 5s · 10.5 tok/s")
    let incomplete = try JSONDecoder().decode(HistoryRecord.self, from: Data(row.replacingOccurrences(of: "2000", with: "0").utf8))
    #expect(incomplete.statistics == "1m 5s")
}

@Test func onlyPublishCompletePagesAndRetainOverlap() throws {
    func page(_ records: [String]) throws -> HistoryPage {
        var staging = HistoryTransfer(request)
        #expect(try staging.receive(start(records.count)) == nil)
        for (i, record) in records.enumerated() {
            #expect(try staging.receive(chunk(String(record.dropLast()), message: i, last: false)) == nil)
            #expect(try staging.receive(chunk("}", message: i, part: 1)) == nil)
        }
        let complete = try staging.receive(frame("attached", ["messageCount": records.count]))
        return try #require(complete)
    }
    let rows = #","activities":[{"kind":"tool","activityIndex":0,"toolName":"bash","arguments":{"mainCommand":"git"}},{"kind":"tool","activityIndex":1,"toolName":"glob","arguments":{"pattern":"*.swift"}}]}"#
    let old = try page([first, String(group.dropLast()) + rows, second])
    #expect(old.records.first?.text == "Café")
    var next = try page([group, second, #"{"id":"b","role":"user","content":[]}"#])
    next.retainActivities(from: old)
    #expect(next.records.map(\.identity) == ["g:0", "a:2", "b:0"])
    #expect(next.records[0].activities?.map(\.title) == ["bash · git", "glob · *.swift"])
    #expect(try page([]).records.isEmpty)
}

@Test func discardInterruptedOrInvalidFragments() async throws {
    let decoder = HistoryDecoder()
    let end = try frame("attached", ["messageCount": 1])
    for invalid in try [end, chunk(first, message: 1), chunk(first, part: 2),
                        frame("attached", ["requestId": "other", "messageCount": 1]),
                        chunk(String(repeating: "a", count: 256 * 1024), part: 1)] {
        try await decoder.begin(request)
        _ = try await decoder.receive(start(1))
        _ = try await decoder.receive(chunk("{", last: false))
        await #expect(throws: ConnectionIssue.self) { _ = try await decoder.receive(invalid) }
        await #expect(throws: ConnectionIssue.self) { _ = try await decoder.receive(end) }
    }
    var stage = HistoryTransfer(request)
    _ = try stage.receive(start(2))
    _ = try stage.receive(chunk(first))
    #expect(throws: ConnectionIssue.self) { _ = try stage.receive(chunk(first, message: 1)) }
}

@Test func restoreLiveReferencesAndMatchResolutions() throws {
    func decode(_ text: String) throws -> WireValue { try JSONDecoder().decode(WireValue.self, from: Data(text.utf8)) }
    var live = ReaderLive(try decode(#"{"executing":true,"turnRequestId":"turn","permission":{"permissionId":"p"},"question":{"questionId":"q"},"implementation":{"revision":2},"draft":{"text":"old"}}"#))
    #expect(live.implementation?["revision"]?.integer == 2)
    #expect(live.recoveredDraft?["text"]?.text == "old")
    live.apply(try decode(#"{"type":"permission.resolved","permissionId":"old"}"#))
    #expect(live.permission != nil)
    live.apply(try decode(#"{"type":"permission.resolved","permissionId":"p"}"#))
    live.apply(try decode(#"{"type":"bash_prompt.answered","questionId":"q"}"#))
    #expect(live.permission == nil && live.question == nil)
    #expect(live.executing && live.turn == "turn")
}
