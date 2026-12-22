import AppKit
import Carbon.HIToolbox
import Foundation
import Testing
@testable import SOS

private func pixel() throws -> MessageImage {
    let data = Data(base64Encoded: "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a6a0AAAAASUVORK5CYII=")!
    return try MessageImage(name: "pixel.png", origin: "clipboard", data: data)
}

@MainActor @Test func capturedDraftAndLimits() throws {
    let home = try TestHome()
    defer { try? FileManager.default.removeItem(at: home.root) }
    let doc = home.root.appending(path: "a.txt")
    try "original".write(to: doc, atomically: true, encoding: .utf8)
    let file = try DraftFile.read(doc)
    try "different".write(to: doc, atomically: true, encoding: .utf8)
    var draft = MessageDraft(text: "Inspect", files: [file])
    #expect(try draft.combinedText() == "Inspect\n\nAttached document \"a.txt\":\noriginal")
    #expect(throws: ConnectionIssue.self) { try draft.add(Array(repeating: file, count: 8)) }
    #expect(throws: ConnectionIssue.self) { try draft.add([DraftFile(name: "many", content: .document(String(repeating: "é", count: 40000)))]) }
    #expect(throws: ConnectionIssue.self) { try draft.add([DraftFile(name: "sample.pdf", content: .pdf(Data()))]) }
    #expect(throws: ConnectionIssue.self) { try MessageDraft(text: String(repeating: "é", count: 50001)).combinedText() }
    #expect(throws: ConnectionIssue.self) { try MessageImage(name: "big.png", origin: "file", data: Data(count: 5 * 1024 * 1024 + 1)) }
    #expect(draft.files == [file])
    let position = ReadingPosition()
    #expect(position.paste("/compact\n" + String(repeating: "x", count: 1001), at: position.selection))
    #expect(position.draft.isEmpty && position.composition.files.count == 1)
    #expect(position.paste(String(repeating: "é", count: 50_001), at: position.selection))
    #expect(position.composition.files.count == 1 && position.warning != nil)
    #expect(!position.paste("/compact", at: position.selection) && position.composition.literal)
    position.quote("a\nb")
    #expect(position.draft == "> a\n> b\n\n")
}

@Test func composerKeyHandling() {
    func key(_ code: Int, _ modifiers: NSEvent.ModifierFlags = [], repeating: Bool = false) -> DraftKey? {
        DraftKey(code: code, modifiers: modifiers, repeating: repeating, character: code == kVK_ANSI_J ? "j" : nil)
    }
    #expect(key(kVK_Return) == .enter)
    #expect(key(kVK_ANSI_KeypadEnter, .shift) == .newline)
    #expect(key(kVK_ANSI_J, .control) == .newline)
    #expect(key(kVK_Tab, .shift) == .backtab)
    #expect(key(kVK_DownArrow, [.function, .numericPad], repeating: true) == .down)
    #expect(key(kVK_DownArrow, .shift) == nil)
    #expect(key(kVK_UpArrow, .option) == nil)
    #expect(key(kVK_Return, .command) == nil)
    for code in [kVK_Return, kVK_Tab, kVK_Escape, kVK_F8] { #expect(key(code, repeating: true) == .ignore) }
}

@Test func draftSuggestionsAtCaret() throws {
    let skills: [WireValue] = ["model", "measure", "math"].map { .object(["name": .string($0)]) }
    let commands = ComposerCommands(info: .object(["skills": .array(skills)]), available: ["model", "mcps"])
    let text = "𝄞 try /my old text"
    let caret = NSRange(location: "𝄞 try /m".utf16.count, length: 0)
    let choices = DraftSuggestion.choices(text, selection: caret, commands: commands, records: [])
    #expect(choices.map(\.title) == ["/math", "/measure", "/mcps", "/model"])
    #expect(commands.diagnostics.count == 1)
    let first = try #require(choices.first)
    #expect((text as NSString).replacingCharacters(in: first.range, with: first.insertion) == "𝄞 try /math old text")
    #expect(DraftSuggestion.choices(text, selection: caret, commands: nil, records: []).isEmpty)
    #expect(DraftSuggestion.choices(text, selection: NSRange(location: caret.location, length: 1), commands: commands, records: []).isEmpty)
    let highlights = commands.highlights(" /model /math /mcps ./math https://host/math /math.txt")
    #expect(highlights.map { $0.skill } == [false, true])
    #expect(highlights.map { $0.range.location } == [1, 8])
}

@Test func btwCommandSeparatesOnlyAnExactBranchID() throws {
    let catalog = ComposerCommands(info: .null, available: ["btw"])
    #expect(try catalog.parse("/btw") == .local("btw", ""))
    guard case .local("btw", let input) = try catalog.parse(" /btw  btw-12\t Explain\nmore  ") else {
        Issue.record("Expected a local BTW command")
        return
    }
    let continuation = try AsideCommand(input)
    #expect(continuation.branch == "btw-12" && continuation.text == "Explain\nmore")
    #expect(throws: ConnectionIssue.self) { try AsideCommand("btw-1  ") }
    for text in ["A new question", "btw-example", "btw-01 details", "btw-1?", "about btw-1"] {
        let fresh = try AsideCommand(text)
        #expect(fresh.branch.isEmpty && fresh.text == text)
    }
}

@Test func quotesUseOnlyDisplayedChatText() throws {
    let records = try JSONDecoder().decode([HistoryRecord].self, from: Data(#"""
        [
          {"id":"a","role":"user","content":[{"type":"text","text":"Earlier question"}]},
          {"id":"b","role":"assistant","content":[{"type":"text","text":"Answer\nMore detail"}]},
          {"id":"c","role":"activity","content":[{"type":"text","text":"Private details"}]}
        ]
        """#.utf8))
    let text = "Context\n> detSuffix"
    let caret = NSRange(location: "Context\n> det".utf16.count, length: 0)
    let choices = DraftSuggestion.choices(text, selection: caret, commands: nil, records: records)
    #expect(choices.count == 1)
    let quote = try #require(choices.first)
    #expect((text as NSString).replacingCharacters(in: quote.range, with: quote.insertion) == "Context\n> Answer\n> More detail\nSuffix")
    let recent = DraftSuggestion.choices(">", selection: NSRange(location: 1, length: 0), commands: nil, records: records)
    #expect(recent.map(\.title) == ["Answer\nMore detail", "Earlier question"])
    #expect(DraftSuggestion.choices("a >", selection: NSRange(location: 3, length: 0), commands: nil, records: records).isEmpty)
}

@Test func clipboardLimitAppliesToUnconvertedImages() throws {
    var data = try pixel().data
    data.append(Data(count: MessageImage.maxBytes))
    #expect(throws: ConnectionIssue.self) {
        try MessageImage(name: "Clipboard.png", origin: "clipboard", data: data, clipboardTIFF: true)
    }
    #expect(DraftFile.paste("é\nx").byteCount == 4)
    #expect(DraftFile.paste("é\nx").name == "Pasted text (2 lines)")
}

@MainActor @Test func acceptedImagePreservesNewEdits() throws {
    let reader = SessionReader(), image = try pixel()
    let draft = MessageDraft(text: "Inspect", files: [DraftFile(name: image.name, content: .image(image))])
    let sent = SessionRequest(type: "message.send", text: try draft.combinedText(), images: draft.images)
    let payload = try JSONDecoder().decode(WireValue.self, from: JSONEncoder().encode(sent))
    #expect(payload.string("text") == "Inspect")
    #expect(try DraftFile.restored(payload["images"]!.items).first?.content == .image(image))
    #expect(throws: ConnectionIssue.self) { try DraftFile.restored(Array(repeating: payload["images"]!.items[0], count: 9)) }
    #expect(throws: ConnectionIssue.self) {
        try DraftFile.restored([.object(["name": .string("live.png"), "origin": .string("file"), "mime": .string("image/png")])])
    }
    reader.turn.pending = sent
    reader.turn.submitted = draft
    let newer = MessageDraft(text: "New typing", files: [DraftFile(name: "notes", content: .paste("new notes"))])
    reader.position.composition = newer
    reader.receiveTurn(.object(["type": .string("message.accepted"), "requestId": .string(sent.requestId), "retractMs": .integer(5000)]))
    #expect(reader.position.composition == newer && reader.turn.withdrawal?.draft == draft)
    let undo = SessionRequest(type: "message.retract")
    reader.turn.pending = undo
    reader.receiveTurn(.object(["type": .string("message.retracted"), "requestId": .string(undo.requestId)]))
    #expect(reader.position.draft == "Inspect\n\nNew typing")
    #expect(reader.position.composition.files == draft.files + newer.files)
}

@MainActor @Test func previewSkillThenSendDocument() async throws {
    try await withConversation("turns") { model, pane, root, _ in
        let skill = root.appending(path: ".sos/skills/check")
        try FileManager.default.createDirectory(at: skill, withIntermediateDirectories: true)
        try """
        ---
        name: check
        description: Check a file
        argument-hint: "<file>"
        arguments: [file]
        argument-descriptions:
          file: File name
        ---
        Inspect $file
        """.write(to: skill.appending(path: "SKILL.md"), atomically: true, encoding: .utf8)
        pane.newChat(model)
        let reader = pane.reader
        try await waitFor("new draft") { reader.ready }
        let commands = reader.composerCommands
        #expect(try commands.parse("/subsessions") == .local("subsessions", ""))
        #expect(try commands.parse("/walkthrough") == .local("walkthrough", ""))
        let token = try #require(commands.completion("try /ch here", selection: NSRange(location: 7, length: 0)))
        let option = try #require(token.options.first)
        #expect(option.name == "check" && option.hint == "<file>" && option.arguments == ["1. file: File name"])
        #expect(try commands.parse("try /check") == .message([]))
        #expect(try commands.parse("/check /check 'a b'  ") == .message(Array(repeating: SkillInput(name: "check", input: "'a b'  "), count: 2)))
        #expect(throws: ConnectionIssue.self) { try commands.parse(String(repeating: "/check ", count: 7)) }
        #expect(reader.turn.pending == nil && reader.page == nil && model.catalog.snapshot.sessions.isEmpty)
        let image = try pixel()
        reader.position.composition = MessageDraft(text: "Describe", files: [DraftFile(name: image.name, content: .image(image))])
        reader.sendDraft()
        try await waitFor("unknown image support") { reader.turn.failure != nil && reader.turn.checking == nil }
        #expect(reader.position.composition.images == [image] && reader.position.draft == "Describe" && reader.page == nil)
        reader.position.composition = MessageDraft(text: "/check sample", files: [DraftFile(name: "sample", content: .document("captured"))])
        reader.sendDraft()
        reader.position.draft = "Next question"
        try await waitFor("saved skill turn") { reader.page?.records.contains { $0.role == "assistant" } == true }
        let record = try #require(reader.page?.records.first { $0.role == "user" })
        #expect(record.metadata?["invoked_skills"]?.strings == ["check"] && record.text.hasSuffix("captured"))
        #expect(reader.position.draft == "Next question")
    }
}
