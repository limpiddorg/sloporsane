import Foundation
import Testing
@testable import SOS

@Test func activityKeepsOnlyVisibleToolSummaries() throws {
    var activity = LiveActivity()
    let event = #"""
    {"messages":[{"role":"assistant","content":[
        {"type":"tool_call","toolName":"submit_objective_plan","callId":"0"},
        {"type":"tool_call","toolName":"read","callId":"1","arguments":{"filePath":"/workspace/main.swift"}},
        {"type":"tool_call","toolName":"skill","callId":"2","arguments":{"name":"check-api"}},
        {"type":"tool_call","toolName":"grep","callId":"3","arguments":{"pattern":"a\nb"}},
        {"type":"tool_call","toolName":"wait","callId":"4","arguments":{"status":"Waiting for CI..."}}
    ]}]}
    """#
    activity.apply(try JSONDecoder().decode(WireValue.self, from: Data(event.utf8)))
    #expect(activity.tools.map(\.label) == ["/workspace/main.swift", "check-api", "a b", "Waiting for CI..."])
    #expect(activity.tools.compactMap(\.status) == ["Waiting for CI"])
}

@Test func slowShellStatusFollowsTheBackgroundProcess() throws {
    var activity = LiveActivity()
    func apply(_ event: String) throws {
        activity.apply(try JSONDecoder().decode(WireValue.self, from: Data(event.utf8)))
    }
    try apply(#"{"messages":[{"role":"assistant","content":[{"type":"tool_call","toolName":"bash","callId":"c","arguments":{"mainCommand":"make","command":"make all"}}]}]}"#)
    #expect(activity.tools.first?.label == "make")
    #expect(activity.tools.first?.status == nil)
    try apply(#"{"type":"execution.command_slow","callId":"c"}"#)
    #expect(activity.tools.first?.status == "Running make")
    try apply(#"{"messages":[{"role":"tool","content":[{"type":"tool_result","callId":"c","metadata":{"background_job":"j"}}]}]}"#)
    try apply(#"{"messages":[{"role":"system","id":"background_other"}]}"#)
    #expect(activity.tools.first?.job == "j")
    try apply(#"{"messages":[{"role":"system","id":"background_j","content":[{"type":"reasoning","text":"untrusted"}]}]}"#)
    #expect(activity.tools.isEmpty && activity.reasoning == nil)
}
