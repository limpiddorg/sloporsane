import Darwin
import Foundation

private func usage(_ pid: pid_t) throws -> rusage_info_v6 {
    var result = rusage_info_v6()
    let status = withUnsafeMutablePointer(to: &result) { buffer in
        buffer.withMemoryRebound(to: rusage_info_t?.self, capacity: 1) {
            proc_pid_rusage(pid, RUSAGE_INFO_V6, $0)
        }
    }
    guard status == 0 else { throw ConnectionIssue("Cannot sample process \(pid): \(errno)") }
    return result
}

private func measure(_ label: String, daemon: pid_t? = nil, repetitions: Int = 5,
                     isolation: isolated (any Actor)? = #isolation, _ action: () async throws -> Void) async throws {
    let processes = [getpid(), daemon].compactMap { $0 }
    let start = try processes.map(usage)
    var times: [Double] = []
    for _ in 0..<repetitions {
        let t = DispatchTime.now().uptimeNanoseconds
        try await action()
        times.append(Double(DispatchTime.now().uptimeNanoseconds - t) / 1e6)
    }
    let end = try processes.map(usage)
    print("\(label): ms=[\(times.map { String(format: "%.2f", $0) }.joined(separator: ", "))]")
    var base = mach_timebase_info_data_t()
    mach_timebase_info(&base)
    for (i, before) in start.enumerated() {
        let after = end[i]
        let ticks = (after.ri_user_time - before.ri_user_time) + (after.ri_system_time - before.ri_system_time)
        let cpu = Double(ticks) * Double(base.numer) / Double(base.denom) / 1e6
        let energy = Double(after.ri_energy_nj - before.ri_energy_nj) / 1e6
        print(i == 0 ? "  native" : "  sosd  ",
              String(format: "CPU=%.2fms footprint=%.2fMiB lifetimePeak=%.2fMiB", cpu,
                     Double(after.ri_phys_footprint) / 1048576, Double(after.ri_lifetime_max_phys_footprint) / 1048576),
              "interruptWakeups=\(after.ri_interrupt_wkups - before.ri_interrupt_wkups)",
              after.ri_energy_nj == 0 ? "energy=n/a" : String(format: "energy=%.2fmJ", energy))
    }
}

@MainActor private func sessions(_ pid: pid_t) async throws {
    let home = URL(filePath: FileManager.default.currentDirectoryPath)
    let daemon = try LocalDaemon(arguments: ["benchmark", "--socket", home.appending(path: "s").path])
    let model = WorkspaceModel(localDaemon: daemon)
    let panes = (0..<20).map { _ in ReadingPane() }
    defer { panes.forEach { $0.reader.stop() }; model.disconnect() }
    func until(_ goal: String, _ ready: () -> Bool) async throws {
        let deadline = ContinuousClock.now + .seconds(30)
        while !ready() {
            if let error = model.failure ?? model.catalog.failure ?? panes.compactMap({ $0.reader.failure ?? $0.reader.turn.failure }).first {
                throw ConnectionIssue("\(goal): \(error)")
            }
            guard ContinuousClock.now < deadline else { throw ConnectionIssue("Timeout: \(goal)") }
            try await Task.sleep(for: .milliseconds(1))
        }
    }
    model.open(home.appending(path: "workspace"))
    try await until("watched catalog") { model.catalog.ready }
    for pane in panes { pane.bind(model); pane.newChat(model) }
    try await until("new chats") { panes.allSatisfy { $0.reader.canSubmit } }
    func attached() -> Bool {
        let snapshot = model.catalog.snapshot
        return snapshot.sessions.count == panes.count && panes.allSatisfy { pane in
            guard let page = pane.reader.page else { return false }
            return pane.reader.idle && pane.reader.canNavigate && snapshot.activity[page.session.id]?.openedBy == "macos" &&
                page.records.contains { $0.role == "assistant" && $0.text == "Fixture answer" }
        }
    }
    try await measure("20 concurrent turns (loopback fixture)", daemon: pid, repetitions: 1) {
        for (i, pane) in panes.enumerated() {
            pane.reader.perform(SessionRequest(type: "message.send", workspace: pane.reader.draftWorkspace,
                                               mode: "sane", text: "Fixture question \(i)"))
        }
        try await until("completed turns", attached)
    }
    let ids = panes.compactMap { $0.reader.page?.session.id }
    guard Set(ids).count == 20 else { throw ConnectionIssue.invalidFrame }
    for pane in panes { pane.select(nil, model: model) }
    try await until("detached") { ids.allSatisfy { model.catalog.snapshot.activity[$0]?.openedBy == nil } }
    try await measure("20 simultaneous attachments", daemon: pid, repetitions: 1) {
        for (pane, id) in zip(panes, ids) { pane.select(id, model: model) }
        try await until("attached", attached)
    }
    try await measure("20 simultaneous latest pages", daemon: pid) {
        for pane in panes { pane.reader.navigate("latest") }
        try await until("refreshed", attached)
    }
}

private func history() async throws {
    // Match session.history's 20-message window and ten-message overlap.
    let count = 1010
    let frames = try stride(from: 0, through: count - 20, by: 10).map { start -> [Data] in
        func frame(_ type: String, _ fields: [String: Any]) throws -> Data {
            var object = fields
            object["type"] = "session." + type
            object["requestId"] = "r"
            object["sessionId"] = "s"
            return try JSONSerialization.data(withJSONObject: object)
        }
        var page = [try frame("attach_started", ["messageCount": 20,
            "session": ["id": "s", "title": "Fixture", "workspace": "/work", "updatedAt": 0] as [String: Any],
            "page": ["first": "m\(start)", "last": "m\(start + 19)", "hasOlder": start > 0,
                     "hasNewer": start + 20 < count, "start": start, "end": start + 20, "total": count] as [String: Any]])]
        for index in 0..<20 {
            let id = start + index
            let assistant = id % 2 == 1
            let text = assistant ? "## Result\n\nCheck **value** \(id).\n\n```swift\nlet value = \(id)\n```" : "Check \(id)"
            let record = try JSONSerialization.data(withJSONObject: ["id": "m\(id)", "role": assistant ? "assistant" : "user",
                                                                      "content": [["type": "text", "text": text]]])
            page.append(try frame("history_chunk", ["messageIndex": index, "partIndex": 0, "last": true,
                                                     "data": String(decoding: record, as: UTF8.self)]))
        }
        page.append(try frame("attached", ["messageCount": 20]))
        return page
    }
    try await measure("History: 100 overlapping pages, \(count) messages") {
        let decoder = HistoryDecoder()
        var previous: HistoryPage?
        for page in frames {
            try await decoder.begin(SessionRequest(type: "session.history", requestId: "r", sessionId: "s"))
            for frame in page {
                if var next = try await decoder.receive(frame) {
                    if let previous { next.retainActivities(from: previous) }
                    guard next.records.count == 20, next.records.last?.blocks.count == 3 else { throw ConnectionIssue.invalidFrame }
                    previous = next
                }
            }
        }
        guard previous?.bounds.end == count else { throw ConnectionIssue.invalidFrame }
    }
}

private func diff() async throws {
    var before = "", after = "", patch = ""
    for i in 1...50_000 {
        let old = "let value\(i) = \(i)\n"
        let new = i.isMultiple(of: 10) ? "let value\(i) = \(i + 1)\n" : old
        before += old
        after += new
        if old != new { patch += "@@ -\(i) +\(i) @@\n-\(old)+\(new)" }
    }
    let file = try SnapshotFile(.object(["path": .string("Fixture.swift"), "before": .string(before),
                                         "after": .string(after), "patch": .string(patch)]))
    try await measure("Diff: reconstruct 50,000 lines, 5,000 hunks") {
        let document = try await SnapshotDocument.prepare(file)
        guard document.lines.count == 55_000, document.positions.count == 5_000 else { throw ConnectionIssue.invalidFrame }
    }
    let document = try await SnapshotDocument.prepare(file)
    try await measure("Diff: highlight 55,000 rows") {
        let tokens = try await document.highlights(path: file.path)
        guard tokens.count == document.lines.count else { throw ConnectionIssue.invalidFrame }
    }
}

private func flows() async throws {
    let runs = (1...10_000).map { i in
        #"{"id":"j\#(i)","flowId":"f","taskId":"1","sessionId":"s\#(i)","agentId":"a","agentName":"Build","runNumber":\#(i),"status":"success","output":"Built","parents":[],"unread":true}"#
    }
    let payload = #"{"flows":[{"id":"f","name":"Build","stages":[[{"id":"a","name":"Build"}]]}],"tasks":[{"id":"1","flowId":"f","request":"Build it","status":"success"}],"queues":[],"runs":["# + runs.joined(separator: ",") + "]}"
    let bytes = Data(payload.utf8), size = 64 * 1024
    var frames = try stride(from: 0, to: bytes.count, by: size).enumerated().map { index, offset in
        try JSONSerialization.data(withJSONObject: ["type": "flow.chunk", "requestId": "r", "partIndex": index,
            "data": String(decoding: bytes[offset..<min(offset + size, bytes.count)], as: UTF8.self)])
    }
    frames.append(try JSONSerialization.data(withJSONObject: ["type": "flow.state", "requestId": "r", "parts": frames.count]))
    try await measure("Flows: 10,000 jobs, \(frames.count - 1) chunks") {
        var transfer = FlowTransfer(requestId: "r")
        var unread = 0
        for frame in frames {
            if let data = try transfer.receive(JSONDecoder().decode(WireValue.self, from: frame)) {
                unread = try FlowSnapshot.decode(data).runs.count(where: \.unread)
            }
        }
        guard unread == runs.count else { throw ConnectionIssue.invalidFrame }
    }
}

@main struct Benchmark {
    static func main() async {
        do {
            let args = CommandLine.arguments.dropFirst()
            switch args.first {
            case "sessions":
                guard let pid = args.last.flatMap(pid_t.init) else { throw ConnectionIssue("Missing sosd PID") }
                try await sessions(pid)
            case "history": try await history()
            case "diff": try await diff()
            case "flows": try await flows()
            default: throw ConnectionIssue("Unknown workload")
            }
        } catch {
            FileHandle.standardError.write(Data("\(error.localizedDescription)\n".utf8))
            exit(1)
        }
    }
}
