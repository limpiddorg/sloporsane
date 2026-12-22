import Foundation
import Testing
@testable import SOS

@Test func agentReaderKeepsRecordedActivityBetweenMessages() throws {
    let payload = #"""
    [{"id":"system","role":"system","content":[{"type":"text","text":"not a message"}]},
     {"id":"parent","role":"user","content":[{"type":"text","text":"Question"}]},
     {"id":"a","role":"assistant","content":[{"type":"text","text":"Looking"},{"type":"reasoning","text":"Checking"},
        {"type":"tool_call","toolName":"bash","arguments":{"mainCommand":"git"}}]},
     {"id":"r","role":"tool","content":[{"type":"tool_result","output":"Saved result"}]},
     {"id":"checkpoint","role":"assistant","compaction":{},"content":[{"type":"text","text":"Summary"}]},
     {"id":"b","role":"assistant","content":[{"type":"text","text":"Answer"}]}]
    """#
    let records = try JSONDecoder().decode([HistoryRecord].self, from: Data(payload.utf8))
    let entries = AgentEntry.transcript(records)
    try #require(entries.count == 5)
    guard case .message(true, "Question") = entries[0], case .message(false, "Looking") = entries[1],
          case .activity(let evidence) = entries[2], case .compaction("Summary") = entries[3],
          case .message(false, "Answer") = entries[4] else {
        Issue.record("Expected one Activity between the progress message and the saved checkpoint")
        return
    }
    #expect(evidence.map(\.type) == ["reasoning", "tool_call", "tool_result"])
    #expect(evidence[1].arguments?.string("mainCommand") == "git")
    #expect(evidence.last?.output == "Saved result")
}

@MainActor @Test func inspectNestedAgentAndIndependentFork() async throws {
    try await withConversation("turns") { model, pane, home, _ in
        try "nested sample".write(to: home.appending(path: "sample.txt"), atomically: true, encoding: .utf8)
        pane.newChat(model)
        let reader = pane.reader
        try await waitFor("new chat") { reader.ready }
        let peer = try #require(reader.controlPeer)
        let settings = try await peer.control("subsessions.configure", ["enabled": .boolean(true), "max_depth": .integer(2)])
        #expect(settings["info"]?["max_subsession_depth"]?.integer == 2)
        reader.position.draft = "Start nested agents"
        reader.sendDraft()
        try await waitFor("completed tree") { pane.selected != nil && reader.canChangeHistory && reader.request == nil }
        let id = try #require(pane.selected)
        let turn = try #require(reader.page?.records.first { $0.role == "user" }?.id)
        let summary = try #require(reader.branches.summaries[turn])
        let nested = try #require(summary.items.first { $0.string("name") == "Inspector" })
        #expect(summary.item(nested.string("parentId"))?.string("name") == "Reviewer")
        reader.position.draft = "untouched parent"
        reader.readAgent(AgentKey(turn: turn, child: nested.string("id")))
        try await waitFor("nested history") { reader.branches.fetchedRevision != nil }
        let child = reader.branches.transcript
        #expect(child.contains { $0.role == "user" && $0.text.contains("Read the nested sample") })
        #expect(child.contains { $0.content.contains { $0.toolName == "read" } })
        reader.branches.back()
        reader.review(.fork, anchor: turn)
        try await waitFor("fork preview") { reader.preview != nil }
        reader.confirm(try #require(reader.preview))
        try await waitFor("fork result") { !reader.forking }
        let fork = try #require(reader.forkID)
        #expect(fork != id)
        try await waitFor("fork listing") { model.catalog.snapshot.sessions.contains { $0.id == fork } }
        let other = ReadingPane()
        defer { other.reader.stop() }
        other.bind(model)
        other.select(fork, model: model)
        try await waitFor("fork history") { other.reader.ready }
        #expect(other.reader.page?.records.contains { $0.id == turn } == true)
        #expect(reader.page?.session.id == id && pane.selected == id)
        #expect(reader.controlPeer === peer && reader.position.draft == "untouched parent")
    }
}

@MainActor @Test func btwCommandReturnsToOffPageCompactionWithoutReplacingDrafts() async throws {
    try await withConversation("turns") { model, pane, _, _ in
        let reader = pane.reader
        pane.newChat(model)
        try await waitFor("new chat") { reader.ready }
        reader.position.draft = "First turn"
        reader.sendDraft()
        try await waitFor("first answer") { reader.canChangeHistory && reader.page?.records.contains { $0.role == "assistant" } == true }
        reader.compact()
        try await waitFor("compaction anchor") { reader.canChangeHistory && reader.page?.records.last?.compaction != nil }
        let anchor = try #require(reader.page?.records.last)
        reader.position.asides[""] = "Unsent picker draft"
        reader.position.draft = "/btw First question"
        reader.sendAsideCommand("First question")
        try await waitFor("BTW opened") { reader.branches.scrollThread != nil && !reader.branches.running }
        let thread = try #require(reader.branches.threads.first)
        #expect(thread.anchor == anchor.id && thread.pageAnchor != thread.anchor)
        #expect(reader.position.draft.isEmpty && reader.branches.scrollThread == thread.id)
        reader.branches.scrollThread = nil
        reader.position.asides[thread.id] = "Unsent inline draft"

        reader.position.draft = "/btw \(thread.id)"
        reader.sendAsideCommand(thread.id)
        #expect(reader.branches.sending == nil && reader.turn.failure != nil && reader.position.draft == "/btw \(thread.id)")
        reader.position.draft = "/btw btw-999999 Wrong target"
        reader.sendAsideCommand("btw-999999 Wrong target")
        try await waitFor("unknown branch refused") { reader.branches.sending == nil && reader.turn.failure != nil }
        #expect(reader.position.draft == "/btw btw-999999 Wrong target" && reader.branches.scrollThread == nil)
        reader.navigate("latest")
        try await waitFor("following again") { reader.canNavigate && reader.position.following }
        // Ten more turns put the first reply and its compaction outside the 20-message window.
        for index in 1...10 {
            let text = "Turn after compaction \(index)"
            reader.position.draft = text
            reader.sendDraft()
            try await waitFor(text) {
                reader.canChangeHistory && reader.page?.records.contains { $0.text == text } == true
            }
        }
        try #require(reader.page?.records.contains { $0.id == anchor.id } == false)
        let followUp = "\(thread.id) More detail"
        reader.position.draft = "/btw \(followUp)"
        reader.sendAsideCommand(followUp)
        reader.position.draft = "New typing"
        try await waitFor("off-page branch") {
            reader.canChangeHistory && reader.branches.scrollThread == thread.id && reader.branches.threads.first?.messages.count == 4
        }
        #expect(reader.branches.threads.count == 1 && reader.branches.expandedThread == thread.id)
        #expect(reader.branches.threads.first?.messages.last(where: { $0.role == "user" })?.text == "More detail")
        #expect(reader.page?.bounds.hasNewer == true && reader.position.anchor == anchor.identity && !reader.position.following)
        #expect(reader.position.draft == "New typing")
        #expect(reader.position.asides == ["": "Unsent picker draft", thread.id: "Unsent inline draft"])
        reader.branches.scrollThread = nil
        reader.navigate("latest")
        try await waitFor("leave branch") { reader.canNavigate && reader.position.following }
        let peer = try #require(reader.controlPeer)
        let session = try #require(reader.page?.session.id)
        _ = try await peer.control("btw.list", ["sessionId": .string(session)])
        #expect(reader.request == nil && reader.branches.scrollThread == nil && reader.position.following)

        // An explicit navigation after submission supersedes the pending automatic jump.
        reader.sendAside(thread.id)
        reader.navigate("latest")
        try await waitFor("manual navigation wins") {
            reader.canChangeHistory && reader.branches.threads.first?.messages.count == 6
        }
        #expect(reader.branches.scrollThread == nil && reader.position.following && reader.page?.bounds.hasNewer == false)
        #expect(reader.position.draft == "New typing" && reader.position.asides[thread.id] == nil)
    }
}

@MainActor @Test func repeatedRedoOnlyRemovesTheMatchingRestoredInput() throws {
    let pixel = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a6a0AAAAASUVORK5CYII="
    let records = try JSONDecoder().decode([HistoryRecord].self, from: Data(#"""
        [
          {"id":"a","role":"user","content":[{"type":"text","text":"First"}],
           "images":[{"name":"a.png","origin":"file","mime":"image/png","data":"\#(pixel)"}]},
          {"id":"b","role":"user","content":[{"type":"text","text":"Second"}],
           "images":[{"name":"b.png","origin":"file","mime":"image/png","data":"\#(pixel)"}]},
          {"id":"other","role":"user","content":[{"type":"text","text":"Second"}]}
        ]
        """#.utf8))
    let position = ReadingPosition()
    let original = DraftFile.paste("Keep this")
    position.composition = MessageDraft(text: "/check", files: [original])
    position.restoreTurn(records[1])
    position.restoreTurn(records[0])
    #expect(position.draft == "First\n\nSecond\n\n/check")
    #expect(position.composition.files.map(\.name) == ["a.png", "b.png", original.name])
    let duplicates = try DraftFile.restored(records[1].images ?? [])
    let extra = try #require(duplicates.first)
    position.composition.files.append(extra)
    position.draft += " edited"
    position.redoTurn(records[0])
    #expect(position.draft == "Second\n\n/check edited")
    #expect(position.composition.files.map(\.name) == ["b.png", original.name, "b.png"])
    position.redoTurn(records[2])
    #expect(position.draft == "Second\n\n/check edited")
    position.redoTurn(records[1])
    #expect(position.composition == MessageDraft(text: "/check edited", files: [original, extra]))
    position.restoreTurn(records[0])
    position.draft = "Edited First\n\n/check edited"
    position.redoTurn(records[0])
    #expect(position.draft == "Edited First\n\n/check edited")
    #expect(position.composition.files == [original, extra])
}

@MainActor @Test func sideConversationAndNavigation() async throws {
    try await withConversation("turns") { model, pane, _, _ in
        let reader = pane.reader
        pane.newChat(model)
        try await waitFor("new chat") { reader.ready }
        reader.position.draft = "First turn"
        reader.sendDraft()
        try await waitFor("answer") { reader.page?.records.contains { $0.role == "assistant" } == true && reader.canChangeHistory }
        let anchor = try #require(reader.page?.records.first { $0.role == "user" }?.id)
        reader.position.draft = "keep this"
        reader.position.asides[""] = "Aside question"
        reader.sendAside()
        try await waitFor("side answer") { reader.branches.threads.first?.messages.count == 2 && !reader.branches.running }
        let branch = try #require(reader.branches.threads.first?.id)
        reader.position.asides[branch] = "Continue aside"
        reader.sendAside(branch)
        try await waitFor("continued BTW") { reader.branches.threads.first?.messages.count == 4 && !reader.branches.running }
        #expect(reader.page?.records.contains { $0.text.contains("Aside question") } == false)
        reader.review(.undo, anchor: anchor)
        try await waitFor("undo preview") { reader.preview != nil }
        let undo = try #require(reader.preview)
        #expect(reader.canConfirm(undo) && undo.message == "First turn")
        reader.confirm(undo)
        try await waitFor("undo") { reader.request == nil }
        #expect(reader.position.draft == "First turn\n\nkeep this")
        try #require(reader.turn.info.bool("can_redo"))
        reader.review(.redo, anchor: anchor)
        #expect(!reader.preparingPreview && reader.preview == nil)
        reader.review(.redo)
        try await waitFor("redo preview") { reader.preview != nil }
        let redo = try #require(reader.preview)
        #expect(!reader.canConfirm(undo) && reader.canConfirm(redo))
        #expect(redo.message == nil)
        reader.confirm(redo)
        try await waitFor("redo") { reader.request == nil }
        #expect(reader.position.draft == "keep this")
        reader.recap()
        try await waitFor("recap") { reader.page?.records.contains { $0.recap == true } == true && reader.idle }
        reader.compact()
        try await waitFor("compaction") { reader.page?.records.contains { $0.compaction != nil } == true && reader.idle }
    }
}
