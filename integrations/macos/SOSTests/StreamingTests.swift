import Foundation
import Testing
@testable import SOS

@MainActor @Test func provisionalOutputIsScopedToOneAttempt() {
    let snapshot = WireValue.object(["executing": .boolean(true), "turnRequestId": .string("current")])
    var live = ReaderLive(snapshot)
    func part(_ output: Int64, _ content: Int64, _ text: String) -> WireValue {
        .object(["outputIndex": .integer(output), "contentIndex": .integer(content), "delta": .string(text)])
    }
    func delta(_ attempt: Int64, _ sequence: Int64, _ parts: [WireValue], turn: String = "current") -> WireValue {
        .object(["type": .string("provider.text_delta"), "turnRequestId": .string(turn),
                 "attempt": .integer(attempt), "sequence": .integer(sequence), "parts": .array(parts)])
    }
    let first = delta(1, 0, [part(2, 0, "last"), part(0, 1, "second"), part(0, 0, "fir")])
    live.apply(first)
    live.apply(first)
    live.apply(delta(2, 0, [part(0, 0, "wrong")], turn: "previous"))
    live.apply(delta(1, 1, [part(0, 0, "st")]))
    #expect(live.output.parts.keys.sorted().compactMap { live.output.parts[$0] } == ["first", "second", "last"])
    live.apply(.object(["type": .string("execution.retry"), "retry": .object(["attempt": .integer(1)])]))
    live.apply(delta(1, 2, [part(0, 0, "late")]))
    #expect(live.output.parts.isEmpty)
    let next = delta(2, 0, [part(0, 0, "recovered")])
    live.apply(next)
    live.apply(.object(["type": .string("execution.retry"), "retry": .object(["attempt": .integer(0)])]))
    #expect(live.output.parts.values.first == "recovered")
    live.apply(.object(["type": .string("provider.message_arrived"), "turnRequestId": .string("current"), "attempt": .integer(2)]))
    live.apply(next)
    #expect(live.output.parts.isEmpty)
    live.apply(delta(3, 0, [part(0, 0, "another call")]))
    live.apply(.object(["type": .string("execution.cancelled")]))
    live.apply(first)
    #expect(!live.executing && live.output.bytes == 0)

    live = ReaderLive(snapshot)
    live.apply(delta(1, 1, [part(0, 0, "suffix after reattach")]))
    live.apply(first)
    #expect(live.output.parts.isEmpty)
    live.apply(next)
    live.apply(delta(2, 2, [part(0, 0, "missing sequence 1")]))
    #expect(live.output.parts.isEmpty)
    live.apply(delta(3, 0, [part(0, 0, String(repeating: "é", count: 131073))]))
    #expect(live.output.bytes == 0)
}

@MainActor @Test func nativePreviewAndWebFinalShareOneHistory() async throws {
    try await withConversation("streaming") { model, pane, root, commands in
        let id = try String(contentsOf: root.appending(path: "ready"), encoding: .utf8)
        pane.select(id, model: model)
        let reader = pane.reader
        try await waitFor("web turn") { reader.ready && reader.live.turn == "stream" }
        try commands.write(contentsOf: Data("s".utf8))
        try await waitFor("first preview before truncation") { reader.live.output.parts.values.first == "Abandoned" }
        #expect(reader.live.output.attempt == 1 && reader.live.executing)
        try commands.write(contentsOf: Data("t".utf8))
        try await waitFor("replacement preview before completion") {
            reader.live.output.attempt == 2 && reader.live.output.parts.values.first == "Réponse"
        }
        #expect(reader.live.output.parts.count == 1)
        #expect(reader.page?.records.contains { $0.role == "assistant" } == false)
        let restored = ReadingPane()
        defer { restored.reader.stop() }
        restored.bind(model)
        restored.select(id, model: model)
        try await waitFor("second attachment") { restored.reader.ready && restored.reader.live.executing }
        #expect(restored.reader.live.output.parts.isEmpty)
        try commands.write(contentsOf: Data("f".utf8))
        try await waitFor("legacy completion") { FileManager.default.fileExists(atPath: root.appending(path: "completed").path) }
        for view in [reader, restored.reader] {
            try await waitFor("authoritative page") {
                !view.live.executing && view.request == nil && view.page?.records.contains { $0.role == "assistant" } == true
            }
            #expect(view.live.output.parts.isEmpty)
            #expect(view.page?.records.filter { $0.role == "assistant" }.map(\.text) == ["Final **answer**"])
        }
    }
}
