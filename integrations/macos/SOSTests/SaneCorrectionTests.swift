import Foundation
import Testing
@testable import SOS

@MainActor @Test func saneCorrectionSurvivesImportConflictAndArchive() async throws {
    let home = try TestHome()
    defer { try? FileManager.default.removeItem(at: home.root) }
    let provider = Process()
    provider.executableURL = URL(filePath: ProcessInfo.processInfo.environment["SOS_TEST_PYTHON"] ?? "/opt/homebrew/bin/python3")
    provider.arguments = ["-IB", TestHome.project.appending(path: "Tests/correction_provider.py").path,
                          Bundle.main.bundleURL.appending(path: "Contents/Helpers/git").path]
    provider.currentDirectoryURL = home.root
    provider.environment = home.environment
    try provider.run()
    defer { if provider.isRunning { provider.terminate() }; provider.waitUntilExit() }
    try await waitFor("correction provider") { FileManager.default.fileExists(atPath: home.root.appending(path: "ready").path) }

    let workspace = home.root.appending(path: "workspace"), file = workspace.appending(path: "state.txt")
    let daemon = try LocalDaemon(arguments: ["SOS", "--socket", home.root.appending(path: "s").path], environment: home.environment)
    let model = WorkspaceModel(localDaemon: daemon)
    let pane = ReadingPane(), reader = pane.reader
    defer { reader.stop(); model.disconnect() }
    model.open(workspace)
    try await waitFor("catalog") { model.catalog.ready }
    pane.bind(model)
    pane.newChat(model)
    try await waitFor("new Sane chat") { reader.ready }
    reader.position.draft = "Set state.txt."
    reader.sendDraft()
    try await waitFor("published objective") { reader.canSwitchImplementation && reader.turn.info["objective_plans"]?.items.count == 1 }
    let parent = try #require(reader.discussionID)
    let objective = try #require(reader.turn.info["objective_plans"]?.items.first?["id"]?.text)
    var settings = SaneDefaults()
    settings.reviewFirst = false
    settings.pace = .everything
    reader.openObjective(objective, defaults: settings)

    func allowWrite(version: Int) async throws {
        try await waitFor("write permission for version \(version)") { reader.decision != nil }
        let prompt = try #require(reader.decision)
        try #require(prompt.prompt.string("tool") == "write")
        reader.answer(prompt.id, .allow)
        try await waitFor("built version \(version)") {
            reader.canSwitchImplementation && reader.live.implementation?.string("status") == "completed" &&
                reader.live.implementation?["version_count"]?.integer == version
        }
    }
    try await allowWrite(version: 1)
    let branch = try #require(reader.page?.session.id)
    func context() -> SaneReviewContext? {
        guard let value = reader.live.implementation else { return nil }
        return SaneReviewContext(session: branch, implementation: value, step: 0, archive: reader.implementationArchive)
    }
    let original = try #require(context())
    let change = try #require(SnapshotChange.files(original.built).first)
    reader.reviewState.perform(.ask("Change initial to corrected.", [], change, 0), context: original, reader: reader)
    try await waitFor("hunk-specific review proposal") {
        guard let current = context(), current.proposed else { return false }
        return reader.reviewState.thread(current)?.branch.string("status") == "completed"
    }
    let proposal = try #require(context())
    #expect(proposal.run.version == 1 && !proposal.canValidate)
    reader.reviewState.perform(.accept, context: proposal, reader: reader)
    try await allowWrite(version: 2)
    let corrected = try #require(context())
    #expect(corrected.canValidate && !corrected.run.finished)
    #expect(try String(contentsOf: file, encoding: .utf8) == "baseline\n")

    try "conflict\n".write(to: file, atomically: true, encoding: .utf8)
    reader.reviewState.perform(.validate, context: corrected, reader: reader)
    try await waitFor("conflict") { reader.reviewState.error?.contains("state.txt") == true && !reader.reviewState.busy }
    #expect(reader.sane.selection == .step(0) && context()?.canValidate == true)
    #expect(try String(contentsOf: file, encoding: .utf8) == "conflict\n")
    try "baseline\n".write(to: file, atomically: true, encoding: .utf8)
    reader.reviewState.perform(.validate, context: corrected, reader: reader)
    try await waitFor("confirmed import") { reader.canSwitchImplementation && reader.sane.selection == .conclusion }
    #expect(try String(contentsOf: file, encoding: .utf8) == "corrected\n")
    reader.selectDiscussion()
    try await waitFor("editable Discussion") { reader.discussion && reader.page?.session.id == parent && reader.canSwitchImplementation }

    // Reopen after changing the checkout. Both historical reads must come from the daemon.
    try "later edit\n".write(to: file, atomically: true, encoding: .utf8)
    reader.openObjective(objective, defaults: settings)
    try await waitFor("frozen corrected implementation") { reader.canSwitchImplementation && reader.implementationArchive && context() != nil }
    let frozen = try #require(context()), peer = try #require(reader.controlPeer)
    #expect(frozen.run.finished && !frozen.eligible && reader.page?.session.id == branch)
    let history = try await peer.control("implementation.history", ["sessionId": .string(branch), "all": .boolean(true)])
    let prior = try #require(history["implementations"]?.items.first)
    #expect(prior.bool("lazy") && prior["revision"]?.integer == proposal.revision)
    let version = try await peer.control("implementation.version", ["sessionId": .string(branch), "revision": .integer(Int64(proposal.revision))])
    let saved = try #require(version["implementation"])
    #expect(saved.string("status") == "archived")
    let archived = try #require(SaneReviewContext(session: branch, implementation: saved, step: 0, archive: true))
    #expect(archived.hasSavedReview && !archived.eligible && archived.branch == proposal.branch)
    #expect(!archived.built.string("review_end").isEmpty)
    for (run, text) in [(saved, "initial"), (frozen.run.value, "corrected")] {
        let selection = try #require(SnapshotSelection(session: branch, implementation: run, step: 0, substep: 0, path: change.path))
        let detail = try await selection.read { try await peer.control("implementation.diff", $0) }
        #expect(detail.before == "baseline\n" && detail.after == text + "\n")
        #expect(detail.explanations == ["Store the \(text) text."])
    }
    #expect(try String(contentsOf: file, encoding: .utf8) == "later edit\n")
}
