import Foundation
import Testing
@testable import SOS

// A single-step Chat Completions fixture. The real daemon performs all branch,
// checkout, permission, progress and validation transitions.
private let implementationProvider = #"""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import json, itertools
calls = itertools.count()
class Provider(BaseHTTPRequestHandler):
    def respond(self, data):
        payload = json.dumps(data).encode()
        self.send_response(200)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)
    def do_GET(self):
        self.respond({'data': [{'id': 'mock'}]})
    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
        tools = {item['function']['name'] for item in body.get('tools', [])}
        messages = body['messages']
        out = {'role': 'assistant', 'content': 'Fixture ready.'}
        def tool(name, args):
            call = {'name': name, 'arguments': json.dumps(args)}
            out['content'] = None
            out.setdefault('tool_calls', []).append({'type': 'function', 'id': f'call-{next(calls)}', 'function': call})
        last_user = max((i for i, message in enumerate(messages) if message['role'] == 'user'), default=0)
        if 'Generate a short session title' not in str(messages[0]['content']) and not any(m['role'] == 'tool' for m in messages[last_user + 1:]):
            if 'complete_implementation_step' in tools:
                tool('write', {'filePath': 'fixture.txt', 'content': 'isolated', 'explanation': 'Store the fixture.'})
                tool('report_implementation_progress', {'substep': 0, 'status': 'completed', 'explanation': 'Stored a known text.'})
                tool('complete_implementation_step', {'explanation': 'Added the fixture.', 'substeps': [{}], 'conclusion': 'Fixture added.'})
            elif 'submit_implementation_plan' in tools:
                tool('submit_implementation_plan', {'steps': [{'title': 'Make the fixture', 'objective': 'Create fixture.txt.',
                      'substeps': [{'title': 'Write fixture', 'intention': 'Store a known text.', 'changes': 'Add fixture.txt.'}],
                      'validation': ['No command is needed to check this fixed text.']}]})
            elif 'submit_objective_plan' in tools:
                tool('submit_objective_plan', {'plan': 'Add a fixed text fixture. Request: ' + str(messages[last_user]['content'])})
        self.respond({'choices': [{'message': out, 'finish_reason': 'tool_calls' if out.get('tool_calls') else 'stop'}]})
server = ThreadingHTTPServer(('127.0.0.1', 0), Provider)
Path('port').write_text(str(server.server_port))
server.serve_forever()
"""#

@MainActor @Test func saneInterruptAndReattachBeforeHumanValidation() async throws {
    let home = try TestHome()
    defer { try? FileManager.default.removeItem(at: home.root) }
    let provider = Process()
    provider.executableURL = URL(filePath: ProcessInfo.processInfo.environment["SOS_TEST_PYTHON"] ?? "/opt/homebrew/bin/python3")
    provider.arguments = ["-IB", "-c", implementationProvider]
    provider.currentDirectoryURL = home.root
    provider.environment = home.environment
    try provider.run()
    defer { if provider.isRunning { provider.terminate() }; provider.waitUntilExit() }
    let portFile = home.root.appending(path: "port")
    try await waitFor("Sane fixture port") { (try? String(contentsOf: portFile, encoding: .utf8).isEmpty) == false }
    let port = try String(contentsOf: portFile, encoding: .utf8)
    let config = home.root.appending(path: ".config/sos/config.json")
    try FileManager.default.createDirectory(at: config.deletingLastPathComponent(), withIntermediateDirectories: true)
    try """
    {"provider":"custom-test","model":"mock","reasoning":"none",
     "custom_providers":{"custom-test":{"name":"Mock","base_url":"http://127.0.0.1:\(port)"}}}
    """.write(to: config, atomically: true, encoding: .utf8)
    try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: config.path)
    let repo = home.root.appending(path: "workspace")
    try FileManager.default.createDirectory(at: repo, withIntermediateDirectories: false)
    for args in [["init", "--template=", "-q"], ["-c", "user.name=SOS", "-c", "user.email=test@localhost", "commit", "--allow-empty", "-qm", "Baseline"]] {
        let git = Process()
        git.executableURL = Bundle.main.bundleURL.appending(path: "Contents/Helpers/git")
        git.arguments = args
        git.currentDirectoryURL = repo
        git.environment = home.environment
        try git.run()
        git.waitUntilExit()
        try #require(git.terminationStatus == 0)
    }
    let daemon = try LocalDaemon(arguments: ["SOS", "--socket", home.root.appending(path: "s").path], environment: home.environment)
    let model = WorkspaceModel(localDaemon: daemon)
    let pane = ReadingPane(), reader = pane.reader
    defer { reader.stop(); model.disconnect() }
    model.open(repo)
    try await waitFor("catalog") { model.catalog.ready }
    pane.bind(model)
    pane.newChat(model)
    try await waitFor("new Sane chat") { reader.ready }
    reader.position.draft = "Add a fixture"
    reader.sendDraft()
    try await waitFor("published objective") {
        reader.canSwitchImplementation && reader.turn.info["objective_plan_turns"]?.items.count == 1
    }
    let parent = try #require(reader.discussionID)
    let objective = try #require(reader.turn.info["objective_plans"]?.items.first?["id"]?.text)
    reader.position.draft = "Change the fixture plan"
    reader.sendDraft()
    try await waitFor("second objective") {
        reader.canSwitchImplementation && reader.turn.info["objective_plan_turns"]?.items.count == 2
    }
    let latest = try #require(reader.turn.info["objective_plans"]?.items.last?["id"]?.text)
    try #require(latest != objective)
    reader.position.draft = "Keep this in Discussion"
    var settings = SaneDefaults()
    settings.reviewFirst = true
    settings.pace = .stepByStep
    reader.openObjective(objective, defaults: settings)
    try await waitFor("manual plan") { reader.canSwitchImplementation && reader.turn.info.bool("implementation_plan_ready") }
    let branch = try #require(reader.page?.session.id)
    #expect(branch != parent && reader.discussionLocked && reader.live.implementation == nil)
    #expect(SaneObjective.branch(for: objective, in: reader.turn.info) == branch)
    #expect(reader.turn.info["objective_plans"]?.items.last?["id"]?.text == latest)
    #expect(reader.position.draft == "Keep this in Discussion")
    reader.selectDiscussion()
    try await waitFor("return before acceptance") { reader.page?.session.id == parent && reader.canSubmit }
    #expect(reader.returnedFromPlanning && !reader.canChangeHistory && reader.position.draft == "Keep this in Discussion")
    reader.selectImplementation()
    try await waitFor("restore unaccepted plan") {
        reader.page?.session.id == branch && reader.canSwitchImplementation && reader.turn.info.bool("implementation_plan_ready")
    }
    #expect(!reader.returnedFromPlanning && !reader.canSubmit && reader.sane.pace == settings.pace)
    reader.performSane(.accept(reader.sane.pace))
    try await waitFor("permission in isolated construction") { reader.decision != nil }
    reader.cancelExecution()
    try await waitFor("interrupted implementation") {
        reader.canSwitchImplementation && reader.live.implementation?.string("status") == "interrupted"
    }
    try await waitFor("listed parent") { model.catalog.snapshot.sessions.contains { $0.id == parent } }
    pane.select(parent, model: model)
    try await waitFor("restore interrupted step") {
        reader.canSwitchImplementation && reader.live.implementation?.string("status") == "interrupted"
    }
    #expect(reader.page?.session.id == branch && reader.sane.selection == .step(0))
    reader.selectDiscussion()
    try await waitFor("read-only parent preview") { reader.sane.preview?.session.id == parent && reader.canNavigate }
    #expect(reader.discussionLocked && reader.page?.session.id == branch && reader.decision == nil)
    reader.selectImplementation()
    reader.performSane(.resume)
    try await waitFor("resumed write") { reader.decision != nil }
    let decision = try #require(reader.decision)
    try #require(decision.prompt.string("tool") == "write")
    reader.answer(decision.id, .allow)
    try await waitFor("technical completion") { reader.live.implementation?.string("status") == "completed" }
    let run = SaneRun(value: try #require(reader.live.implementation))
    #expect(run.built && !run.finished && run.review == 0)
    #expect(run.steps.first?["validation"]?.bool("complete") == true)
    #expect(run.steps.first?["whole"]?["diffs"]?.items.first?.bool("lazy") == true)
    #expect(!FileManager.default.fileExists(atPath: repo.appending(path: "fixture.txt").path))
    #expect(reader.discussionLocked && !reader.canSubmit && reader.sane.selection == .step(0))

    // Worktrees remain browsable, using the attached branch rather than the sidebar's parent ID.
    let peer = try #require(try pane.controlsPeer())
    let workspace = WorkspaceControls(peer: peer, sessionID: reader.page?.session.id)
    try await workspace.load()
    try await workspace.list()
    #expect(pane.selected == parent && workspace.workspace == repo.path)
    #expect(workspace.trees.map(\.id) == [repo.path])
    workspace.close()

    let review = try #require(SaneReviewContext(session: branch, implementation: run.value, step: 0, archive: false))
    reader.reviewState.perform(.validate, context: review, reader: reader)
    try await waitFor("confirmed import") { reader.canSwitchImplementation && reader.sane.selection == .conclusion }
    let text = try String(contentsOf: repo.appending(path: "fixture.txt"), encoding: .utf8)
    #expect(text == "isolated")
    reader.selectDiscussion()
    try await waitFor("editable Discussion") { reader.discussion && reader.page?.session.id == parent }
    #expect(reader.position.draft == "Keep this in Discussion")
    reader.openObjective(objective, defaults: settings)
    try await waitFor("restored archive") { reader.canSwitchImplementation && reader.implementationArchive && reader.live.implementation != nil }
    #expect(reader.page?.session.id == branch && reader.sane.selection == .step(0))
    reader.selectDiscussion()
    try await waitFor("return from archive") { reader.discussion && reader.page?.session.id == parent }
}
