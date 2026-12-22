import Foundation
import Testing
@testable import SOS

@MainActor @Test func webDecisionSurvivesNativeReconnect() async throws {
    try await withConversation("decisions") { model, pane, home, pipe in
        func marker(_ name: String) -> Bool { FileManager.default.fileExists(atPath: home.appending(path: name).path) }
        pane.newChat(model)
        let reader = pane.reader
        try await waitFor("new chat") { reader.ready }
        reader.setSlop(true)
        try await waitFor("Slop") { reader.attachedInSlop }
        reader.position.draft = "Save settings · Complete while detached"
        reader.sendDraft()
        try await waitFor("permission") { reader.decision != nil }
        let first = try #require(reader.decision)
        let id = try #require(pane.selected)
        #expect(first.id.type == "permission.requested")
        #expect(reader.live.activity.tools.contains { $0.name == "write" })
        try pipe.write(contentsOf: Data("\(id)\n".utf8))
        try await waitFor("web reservation") { marker("reserved") }
        pane.select(nil, model: model)
        pane.select(id, model: model)
        try await waitFor("restored permission") { reader.decision != nil }
        #expect(reader.decision?.id.token == first.id.token)
        #expect(reader.decision?.id.generation != first.id.generation)
        reader.answer(first.id, .reject)
        #expect(reader.answering == nil)
        reader.position.draft = "Keep editing"
        try pipe.write(contentsOf: Data("a".utf8))
        try await waitFor("decision from web") { marker("answered") && reader.decision == nil && marker("sample.txt") }
        #expect(reader.live.executing)
        pane.select(nil, model: model)
        try await waitFor("detached work") { model.catalog.snapshot.activity[id]?.openedBy == nil }
        try pipe.write(contentsOf: Data("f".utf8))
        try await waitFor("unread terminal answer") { model.catalog.snapshot.sessions.first { $0.id == id }?.unseenCompletion == true }
        pane.select(id, model: model)
        try await waitFor("final history") { reader.ready }
        #expect(reader.position.draft == "Keep editing")
        #expect(reader.page?.records.filter { $0.role == "user" }.count == 1)
        #expect(reader.page?.records.filter { $0.text.contains("Shared **answer**") }.count == 1)
        #expect(reader.decision == nil && !reader.live.executing)
    }
}

@MainActor @Test func approveOnceFromMac() async throws {
    try await withConversation("turns") { model, pane, home, _ in
        pane.newChat(model)
        let reader = pane.reader
        try await waitFor("new chat") { reader.ready }
        reader.setSlop(true)
        try await waitFor("Slop") { reader.attachedInSlop }
        reader.position.draft = "Save settings"
        reader.sendDraft()
        try await waitFor("permission") { reader.decision != nil }
        let prompt = try #require(reader.decision)
        try #require(prompt.id.type == "permission.requested")
        reader.position.draft = "no"
        #expect(reader.answering == nil && reader.decision?.id == prompt.id)
        reader.answer(prompt.id, .allow)
        reader.answer(prompt.id, .reject)
        #expect(reader.answering == prompt.id)
        try await waitFor("approved write") { reader.idle && reader.answering == nil }
        let saved = try String(contentsOf: home.appending(path: "sample.txt"), encoding: .utf8)
        #expect(saved == "sample")
        #expect(reader.position.draft == "no" && reader.turn.failure == nil)
    }
}

@MainActor @Test func answerOnlyCurrentNativePrompt() async throws {
    try await withConversation("turns") { model, pane, home, _ in
        let pattern = "test-pattern-539"
        try pattern.write(to: home.appending(path: "sample.txt"), atomically: true, encoding: .utf8)
        pane.newChat(model)
        let reader = pane.reader
        try await waitFor("new chat") { reader.ready }
        reader.position.draft = "Choose a check"
        reader.sendDraft()
        try await waitFor("choice") { reader.decision != nil }
        let choice = try #require(reader.decision)
        try #require(choice.id.type == "question.requested")
        reader.position.draft = "next message"
        reader.answer(choice.id, .choice(1))
        try await waitFor("next prompt") { reader.decision.map { $0.id != choice.id } == true }
        let bash = try #require(reader.decision)
        try #require(bash.id.type == "bash_prompt.requested" && bash.fields == ["PATTERN": true])
        reader.answer(choice.id, .reject)
        #expect(reader.answering == nil)
        reader.answer(bash.id, .inputs(["PATTERN": pattern]))
        try await waitFor("final answer") {
            reader.idle && reader.page?.records.contains { $0.text.contains("Shared **answer**") } == true
        }
        #expect(reader.position.draft == "next message" && reader.answering == nil)
        #expect(reader.page?.records.contains { $0.text.contains(pattern) } == false)
    }
}

@Test func validateExactDecisionPayload() throws {
    let generation = UUID()
    let prompt = WireValue.object(["sessionId": .string("s"), "type": .string("bash_prompt.requested"),
                                   "questionId": .string("q"), "fields": .object(["VALUE": .boolean(true)])])
    #expect(LiveDecision(prompt, session: "other", generation: generation) == nil)
    let item = try #require(LiveDecision(prompt, session: "s", generation: generation))
    #expect(item.payload(.choice(0)) == nil)
    #expect(item.payload(.inputs(["OTHER": "fixture"])) == nil)
    #expect(item.payload(.inputs(["VALUE": "a\0b"])) == nil)
    #expect(item.payload(.inputs(["VALUE": String(repeating: "a", count: 4097)])) == nil)
    #expect(item.payload(.inputs(["VALUE": "fixture"]))?.0 == "bash_prompt.reply")
    let question = WireValue.object(["sessionId": .string("s"), "type": .string("question.requested"),
                                     "questionId": .string("q2"), "options": .array([.string("A"), .string("B")])])
    let choice = try #require(LiveDecision(question, session: "s", generation: generation))
    #expect(choice.payload(.choice(2)) == nil)
    #expect(choice.payload(.choice(1))?.1["choice"]?.integer == 1)
}

@Test func permissionFileLabelsKeepExternalPathsExplicit() {
    #expect(LiveDecision.fileLabel("/project/src/file", directory: "/project") == "src/file")
    #expect(LiveDecision.fileLabel("/project/a\nb", directory: "/project") == "a\\u000ab")
    for path in ["/project-other/file", "/project/../external", "/project", "/project//file"] {
        #expect(LiveDecision.fileLabel(path, directory: "/project") == path)
    }
}

@Test func bashInputsAreExactAndEscapedOnlyForDisplay() throws {
    let prompt = WireValue.object(["sessionId": .string("s"), "type": .string("bash_prompt.requested"),
                                   "questionId": .string("q"), "fields": .object(["A_1": .boolean(true), "B": .boolean(false)])])
    let item = try #require(LiveDecision(prompt, session: "s", generation: UUID()))
    let limit = String(repeating: "é", count: 2048)
    #expect(item.payload(.inputs(["A_1": limit])) == nil)
    #expect(item.payload(.inputs(["A_1": limit + "é", "B": ""])) == nil)
    let reply = try #require(item.payload(.inputs(["A_1": limit, "B": "\t"])))
    #expect(reply.1["values"]?["A_1"]?.text == limit)
    #expect(reply.1["values"]?["B"]?.text == "\t")
    #expect(item.payload(.reject)?.1["values"] == nil)
    #expect(LiveDecision.preview("a\u{202e}\tb\nc", multiline: true) == "a\\u202e\\u0009b\nc")
    #expect(LiveDecision.preview("dir\nname") == "dir\\u000aname")
}

@Test func rememberRequiresEveryScopeToBeDisplayable() throws {
    func decision(_ scopes: [WireValue]) throws -> LiveDecision {
        let prompt = WireValue.object(["sessionId": .string("s"), "type": .string("permission.requested"),
                                       "permissionId": .string("p"), "always": .array(scopes)])
        return try #require(LiveDecision(prompt, session: "s", generation: UUID()))
    }
    let valid = try decision([.string("*")])
    #expect(valid.payload(.remember)?.1["decision"]?.text == "always")
    let invalid = try decision([.string("*"), .null])
    #expect(invalid.scopes.isEmpty)
    #expect(invalid.payload(.remember) == nil)
    #expect(invalid.payload(.reject)?.1["decision"]?.text == "no")
}

@Test func recommendationsAreOnlyRecognizedAsSuffixes() {
    let option = LiveDecision.choice("Run checks (Recommended)  ")
    #expect(option.recommended && option.title == "Run checks")
    #expect(!LiveDecision.choice("(recommended)").recommended)
    #expect(!LiveDecision.choice("Run (recommended) checks").recommended)
}
