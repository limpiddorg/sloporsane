import Foundation
import SwiftUI
import Testing
@testable import SOS

private func stepReview(_ overrides: [String: WireValue] = [:], step: Int = 0, archive: Bool = false) throws -> SaneReviewContext {
    let built: WireValue = .object([
        "whole": .object(["complete": .boolean(true), "reviewed": .boolean(false)]),
        "generation": .integer(2), "progress_boundary": .integer(9), "review_branch": .string("step-chat"),
        "substeps": .array([.object(["diffs": .array([.object(["path": .string("src/state.txt"), "hunk_count": .integer(2)])])]),
                            .object(["diffs": .array([])])])])
    let definition: WireValue = .object(["substeps": .array([.object([:]), .object([:])])])
    var payload: [String: WireValue] = ["status": .string("completed"), "review_step": .integer(0), "revision": .integer(5),
        "plan": .object(["steps": .array([definition, definition])]), "steps": .array([built, built])]
    payload.merge(overrides) { _, value in value }
    return try #require(SaneReviewContext(session: "impl", implementation: .object(payload), step: step, archive: archive))
}

@Test func reviewBindsFileLocalHunkAndSeparatesIndicatorsFromImport() throws {
    let context = try stepReview()
    let file = try #require(SnapshotChange.files(context.built).first)
    let ask = try #require(context.command(.ask("/trace why", [SkillInput(name: "trace", input: "why")], file, 1), responding: false))
    #expect(ask.type == "implementation.review")
    #expect(ask.fields["path"]?.text == "src/state.txt")
    #expect(ask.fields["hunk"]?.integer == 1)
    #expect(ask.fields["skills"]?.items.first?.string("input") == "why")
    #expect(context.command(.ask("Why?", [], file, 2), responding: false) == nil)
    #expect(context.command(.ask("Why?", [], nil, 0), responding: true) == nil)
    let mark = try #require(context.command(.mark(0), responding: true))
    #expect(mark.type == "implementation.validate" && mark.fields["substep"]?.integer == 0)
    #expect(context.command(.mark(1), responding: false) == nil)
    #expect(context.command(.mark(2), responding: false) == nil)
    #expect(context.command(.validate, responding: true) == nil)
    let final = try #require(context.command(.validate, responding: false))
    #expect(final.fields["substep"]?.integer == 2 && final.fields["revision"]?.integer == 5)
    let future = try stepReview(step: 1), frozen = try stepReview(archive: true)
    let prior = try stepReview(["status": .string("archived")])
    for unavailable in [future, prior, frozen] {
        #expect(unavailable.command(.ask("Why?", [], nil, 0), responding: false) == nil)
        #expect(unavailable.command(.validate, responding: false) == nil)
        #expect(unavailable.command(.accept, responding: false) == nil)
    }
}

@Test func constructionDecisionLeavesOnlyReadOnlyReviewAvailable() throws {
    let active = try stepReview(["status": .string("running"), "work_step": .integer(1)])
    let file = try #require(active.files.first)
    let ask = SaneReviewContext.Action.ask("Why this change?", [], file, 1)
    let sent = try #require(active.command(ask, responding: false, decisionPending: true))
    #expect(sent.type == "implementation.review" && sent.fields["hunk"]?.integer == 1)
    #expect(active.command(ask, responding: true, decisionPending: true) == nil)
    #expect(active.command(.cancel, responding: true, decisionPending: true)?.type == "implementation.review.cancel")
    #expect(active.command(.mark(0), responding: false, decisionPending: true) == nil)
    #expect(active.command(.validate, responding: false, decisionPending: true) == nil)
    let proposal = try stepReview(["proposed_rework": .string("Revise the reader")])
    #expect(proposal.command(.accept, responding: false, decisionPending: true) == nil)
    #expect(proposal.command(.decline, responding: false, decisionPending: true) == nil)
    let archive = try stepReview(archive: true)
    #expect(archive.command(ask, responding: false, decisionPending: true) == nil)
}

@MainActor @Test func listShortcutsRespectReviewEligibilityProposalsAndFocusTraversal() throws {
    let active = try stepReview()
    let proposal = try stepReview(["proposed_rework": .string("Repair the reader")])
    let past = try stepReview(["status": .string("archived")])
    func shortcut(_ key: KeyEquivalent, _ context: SaneReviewContext?, _ modifiers: EventModifiers = [],
                  selection: SaneSelection = .substep(0, 0)) -> SaneReviewShortcut.Action? {
        SaneReviewShortcut(key, modifiers: modifiers, context: context, inspection: selection)?.action
    }
    #expect(shortcut(.tab, active, selection: .step(0)) == .toggle)
    #expect(shortcut("/", active) == .command)
    #expect(shortcut(.tab, active, .shift) == nil)
    #expect(shortcut(.tab, nil, selection: .plan) == .unavailable)
    #expect(shortcut(.tab, past) == .unavailable)
    #expect(shortcut("/", past) == .unavailable)
    #expect(shortcut(.leftArrow, past) == .move(-1))
    #expect(shortcut(.rightArrow, active) == .move(1))
    #expect(shortcut(.leftArrow, active, selection: .step(0)) == nil)
    #expect(shortcut(.leftArrow, proposal) == .choice(true))
    #expect(shortcut(.rightArrow, proposal) == .choice(false))
    #expect(shortcut(.rightArrow, proposal, .command) == nil)
}

@Test func proposedPlanRequiresDiscussionBeforeConstruction() throws {
    var proposal: [String: WireValue] = ["proposed_rework": .string("Repair the reader")]
    let local = try stepReview(proposal)
    #expect(local.command(.accept, responding: false)?.type == "implementation.rework")
    #expect(local.command(.decline, responding: false)?.type == "implementation.rework.reject")
    #expect(local.command(.validate, responding: false) == nil)
    proposal["proposed_plan_markdown"] = .string("# Revised plan")
    let plan = try stepReview(proposal)
    #expect(plan.command(.accept, responding: false)?.type == "implementation.revision.open")
    proposal["revision_planning"] = .boolean(true)
    let opened = try stepReview(proposal)
    #expect(opened.command(.ask("Can we adjust that?", [], nil, 0), responding: false)?.type == "implementation.revision.review")
    #expect(opened.command(.accept, responding: true) == nil)
    #expect(opened.command(.accept, responding: false)?.type == "implementation.rework")
}

@MainActor @Test func conflictingImportDoesNotAdvanceTheReviewCursor() throws {
    let context = try stepReview(), state = SaneReviewState()
    let request = try #require(context.command(.validate, responding: false))
    #expect(state.begin(request))
    #expect(state.importing(context))
    #expect(!state.begin(request))
    state.receive(.object(["type": .string("implementation.updated"), "sessionId": .string("impl"), "implementation": context.run.value]))
    #expect(state.busy)
    state.receive(.object(["type": .string("request.failed"), "requestId": .string(request.id),
                           "error": .string("src/state.txt has conflicting edits. This step remains unvalidated.")]))
    #expect(!state.busy && !state.importing(context) && state.error?.contains("src/state.txt") == true)
    #expect(context.run.review == 0 && !context.run.finished)
    let retry = try #require(context.command(.validate, responding: false))
    #expect(state.begin(retry))
    state.receive(.object(["type": .string("implementation.updated"), "sessionId": .string("impl"),
                           "requestId": .string(request.id), "implementation": context.run.value]))
    #expect(state.busy)
    let imported = try stepReview(["review_step": .integer(1)])
    state.receive(.object(["type": .string("implementation.updated"), "sessionId": .string("impl"),
                           "requestId": .string(retry.id), "implementation": imported.run.value]))
    #expect(!state.busy && state.error == nil)
}

@MainActor @Test func inspectingRestoresFileAndHunkPerVersionAndSubstep() throws {
    let state = SaneReviewState()
    let first: WireValue = .object(["path": .string("src/first"), "hunk_count": .integer(1)])
    let shared: WireValue = .object(["path": .string("src/shared"), "hunk_count": .integer(3)])
    let built: WireValue = .object(["whole": .object(["complete": .boolean(true)]), "substeps": .array([
        .object(["diffs": .array([first, shared])]), .object(["diffs": .array([shared])])])])
    let live = try stepReview(["steps": .array([built])])
    let archived = try stepReview(["steps": .array([built]), "status": .string("archived")])
    let files = live.files
    try #require(files.count == 3)
    state.inspect(files[1], in: live, at: 2)
    state.inspect(files[2], in: live, at: 1)
    #expect(state.file(.substep(0, 0), in: live) == files[1])
    #expect(state.file(.substep(0, 0), in: archived) == files[0])
    #expect(state.hunk(files[1], in: live) == 2)
    #expect(state.hunk(files[2], in: live) == 1)
    #expect(state.hunk(files[1], in: archived) == 0)
    #expect(state.file(.validation(0), in: live) == nil)
    #expect(state.file(.step(0), in: live) == nil)
    let mark = try #require(live.command(.mark(0), responding: true))
    #expect(state.begin(mark))
    #expect(!state.importing(live))
}

@Test func archivedReviewRequiresAnImmutableBoundary() throws {
    let thread = SaneReviewThread(session: "impl", branch: .object(["id": .string("step-chat"), "review": .boolean(true),
        "status": .string("running"), "error": .string("Later error")]), records: ["first", "last", "later"].map { .object(["id": .string($0)]) })
    func archive(_ boundary: String, reviewed: Bool = false) throws -> SaneReviewContext {
        try stepReview(["status": .string("archived"), "steps": .array([.object([
            "review_branch": .string("step-chat"), "review_end": .string(boundary),
            "whole": .object(["reviewed": .boolean(reviewed), "complete": .boolean(true)])])])])
    }
    let bounded = try archive("last"), absent = try archive(""), unresolved = try archive("missing")
    let reviewed = try archive("", reviewed: true)
    let saved = try #require(thread.frozen(for: bounded))
    #expect(saved.records.map { $0.string("id") } == ["first", "last"])
    #expect(!saved.running && saved.branch["error"] == nil)
    #expect(thread.frozen(for: absent) == nil)
    #expect(thread.frozen(for: unresolved) == nil)
    #expect(thread.frozen(for: reviewed)?.records.count == 3)
}

@MainActor @Test func reviewHistoryIsAtomicAndDoesNotReplaceNewDrafts() throws {
    let context = try stepReview(), state = SaneReviewState()
    let ask = try #require(context.command(.ask("First", [], nil, 0), responding: false))
    #expect(state.begin(ask))
    state.drafts[context.draftKey] = "Next question"
    func emit(_ type: String, _ extra: [String: WireValue]) {
        var event: [String: WireValue] = ["type": .string(type), "sessionId": .string("impl"), "requestId": .string("transfer")]
        event.merge(extra) { _, value in value }
        state.receive(.object(event))
    }
    emit("implementation.review.accepted", ["requestId": .string(ask.id), "branchId": .string("step-chat")])
    #expect(state.responding(context) && !state.busy)
    #expect(state.drafts[context.draftKey] == "Next question")
    emit("btw.started", ["session": .object(["id": .string("impl")]), "messageCount": .integer(1), "branch": .object([
        "id": .string("step-chat"), "review": .boolean(true), "status": .string("completed"), "review_step": .integer(0)])])
    emit("btw.chunk", ["messageIndex": .integer(0), "partIndex": .integer(0), "last": .boolean(false),
                       "data": .string(#"{"id":"answer","role":"assistant","content":["#)])
    emit("btw.chunk", ["messageIndex": .integer(0), "partIndex": .integer(1), "last": .boolean(true),
                       "data": .string(#"{"type":"text","text":"Saved answer"}]}"#)])
    #expect(state.thread(context) == nil)
    emit("btw.finished", ["messageCount": .integer(1)])
    #expect(state.thread(context)?.records.first?.saneMessageText == "Saved answer")
    #expect(!state.responding(context))
    let different = try stepReview(step: 1)
    #expect(state.thread(different) == nil)
}
