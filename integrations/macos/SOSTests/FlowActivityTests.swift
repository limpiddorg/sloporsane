import Foundation
import Testing
@testable import SOS

@Test func flowActivityPrioritizesRunningJobsAndOnlyOpensBoundConversations() throws {
    let data = Data(#"""
    {"flows":[],"queues":[],
     "tasks":[
        {"id":"1","flowId":"build","request":"Compile","status":"running"},
        {"id":"2","flowId":"build","request":"Package","status":"error"},
        {"id":"3","flowId":"other","request":"Test","status":"success"}],
     "runs":[
        {"id":"running","flowId":"build","taskId":"1","sessionId":"one","agentId":"a","agentName":"Build",
         "status":"running","output":"","parents":[]},
        {"id":"finished","flowId":"build","taskId":"1","sessionId":"two","agentId":"a","agentName":"Build",
         "status":"success","unread":true,"output":"Done","parents":[]},
        {"id":"unbound","flowId":"build","taskId":"2","sessionId":"","agentId":"a","agentName":"Build",
         "status":"error","unread":true,"output":"Unavailable","parents":[]},
        {"id":"other","flowId":"other","taskId":"3","sessionId":"three","agentId":"a","agentName":"Test",
         "status":"success","unread":true,"output":"Done","parents":[]}]}
    """#.utf8)
    let snapshot = try FlowSnapshot.decode(data)
    let index = FlowActivityIndex(snapshot, flowID: "build")
    #expect(index.tasks.map(\.id) == ["2", "1"])
    #expect(index.unread.map(\.id) == ["unbound", "finished"])
    #expect(index.agentJobs("a").map(\.id) == ["running", "unbound", "finished"])
    #expect(index.byTask["1"]?.map(\.id) == ["finished", "running"])
    #expect(index.target(for: snapshot.tasks[0])?.sessionId == "one")
    #expect(index.target(for: snapshot.tasks[1]) == nil)
    #expect(snapshot.runs.allSatisfy { !$0.canDelete })
}

private let pendingFlow = #"""
{"flows":[{"id":"f","name":"Build","version":3,"stages":[]}],"queues":[],
 "tasks":[{"id":"t","flowId":"f","request":"Compile","status":"waiting"}],
 "runs":[
    {"id":"a","flowId":"f","taskId":"t","agentId":"build","agentName":"Build","sessionId":"one",
     "flowVersion":2,"status":"success","output":"Built","parents":[],"canDelete":true},
    {"id":"b","flowId":"f","taskId":"t","agentId":"build","agentName":"Build","sessionId":"two",
     "flowVersion":2,"status":"failure","output":"Blocked","parents":[],"canDelete":false}],
 "batches":[{"flowId":"f","agentId":"review","agentName":"Review","version":2,"provider":"codex",
    "runIds":["b","a"],"canTrigger":true,"trigger":{"op":"and","satisfied":false,"children":[
        {"agentId":"build","name":"Build","event":"finished","received":2,"count":1,"satisfied":true},
        {"op":"or","satisfied":false,"children":[
            {"timerId":"delay","durationSeconds":10,"deadlineMs":1700000009999,"serverNowMs":1700000000500,"satisfied":false},
            {"agentId":"docs","name":"Docs","event":"success","received":0,"count":1,"satisfied":false}]}]}}]}
"""#

@Test func flowTriggerShowsFrozenConditionsAndUsesOnlyServerTimeAndElapsedTime() throws {
    let snapshot = try FlowSnapshot.decode(Data(pendingFlow.utf8))
    let trigger = try #require(snapshot.batches?.first?.trigger)
    guard case .result(let count) = trigger.children[0], case .group(let nested) = trigger.children[1],
          case .timer(let timer) = nested.children[0] else { Issue.record("Missing trigger conditions"); return }
    #expect(trigger.op == "and" && nested.op == "or")
    #expect(count.satisfied && count.received == 2 && count.count == 1)
    #expect(timer.remaining(after: .zero) == 10)
    #expect(timer.remaining(after: .milliseconds(500)) == 9)
    #expect(timer.remaining(after: .seconds(20)) == 0)
    #expect(!timer.satisfied && !nested.satisfied && !trigger.satisfied)
}

@Test func onlyTheExactIncompleteBatchCanBeTriggeredAndItsManualChildConfirmsIt() throws {
    let snapshot = try FlowSnapshot.decode(Data(pendingFlow.utf8))
    let batch = try #require(snapshot.batches?.first)
    #expect(snapshot.canTrigger(batch))
    #expect(!snapshot.confirmsTrigger(batch))
    for ids in [[], ["a"], ["a", "b"], ["b", "b"]] {
        var stale = batch
        stale.runIds = ids
        #expect(!snapshot.canTrigger(stale))
    }
    for text in [pendingFlow.replacingOccurrences(of: #""canTrigger":true,"#, with: ""),
                 pendingFlow.replacingOccurrences(of: "codex", with: "other"),
                 pendingFlow.replacingOccurrences(of: #""version":2"#, with: #""version":3"#)] {
        let changed = try FlowSnapshot.decode(Data(text.utf8))
        #expect(!changed.canTrigger(batch))
    }
    let launched = #"""
    {"flows":[],"tasks":[],"queues":[],"runs":[{"id":"c","flowId":"f","taskId":"t","sessionId":"three",
     "agentId":"review","agentName":"Review","flowVersion":2,"manual":true,"status":"running","output":"","parents":["b","a"]}]}
    """#
    #expect(try FlowSnapshot.decode(Data(launched.utf8)).confirmsTrigger(batch))
    let automatic = launched.replacingOccurrences(of: "true", with: "false")
    #expect(try !FlowSnapshot.decode(Data(automatic.utf8)).confirmsTrigger(batch))
}

@Test func jobDeletionRequiresFreshEligibilityAndKeepsTheTask() throws {
    let snapshot = try FlowSnapshot.decode(Data(pendingFlow.utf8))
    let job = try #require(snapshot.runs.first)
    #expect(snapshot.canDelete(job))
    #expect(!snapshot.canDelete(snapshot.runs[1]))
    #expect(!snapshot.confirmsDeletion(job))
    let changed = pendingFlow.replacingOccurrences(of: "Built", with: "Changed")
    #expect(try !FlowSnapshot.decode(Data(changed.utf8)).canDelete(job))
    let missingTask = #"{"flows":[],"tasks":[],"queues":[],"runs":[]}"#
    #expect(try !FlowSnapshot.decode(Data(missingTask.utf8)).confirmsDeletion(job))
}
