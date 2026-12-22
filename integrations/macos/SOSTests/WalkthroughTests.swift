import Foundation
import Testing
@testable import SOS

@Test func walkthroughTopologyRespectsSavedAndSelectedBoundaries() throws {
    let payload = #"""
    {"target":"main","points":[
        {"hash":"split","subject":"Branch split","date":"2026-01-01","gap":0},
        {"hash":"base","subject":"Start","date":"2026-01-02","gap":3},
        {"hash":"prior","subject":"Saved","date":"2026-01-03","gap":7},
        {"hash":"end","subject":"Chosen","date":"2026-01-04","gap":0},
        {"hash":"head","subject":"Latest","date":"2026-01-05","gap":8}]}
    """#
    let value = try JSONDecoder().decode(WireValue.self, from: Data(payload.utf8))
    let saved = WalkthroughRevision(id: 1, version: 3, scope: "range", base: "base", head: "prior", created: 0, compatible: true)
    let end = WalkthroughCommit(hash: "end", subject: "Chosen", date: "2026-01-04")
    let update = WalkthroughRange(start: nil, end: end, previous: saved)
    let graph = try #require(WalkthroughGraph(value, range: update, head: "head"))
    #expect(graph.target == "main")
    #expect(graph.start == 1 && graph.previous == 2 && graph.end == 3)
    #expect(graph.points.map(\.gap) == [0, 3, 7, 0, 8])
    #expect(graph.points.allSatisfy { !$0.canStart })
    #expect(graph.points.filter(\.canEnd).map(\.commit.hash) == ["head"])
    #expect(WalkthroughGraph(nil, range: update, head: "head") == nil)
    #expect(WalkthroughGraph(value, range: update, head: "other") == nil)
    let backwards = WalkthroughRange(start: nil, end: graph.points[1].commit, previous: saved)
    #expect(WalkthroughGraph(value, range: backwards, head: "head") == nil)
    let regular = WalkthroughRange(start: graph.points[1].commit, end: end, previous: nil)
    let range = try #require(WalkthroughGraph(value, range: regular, head: "head"))
    #expect(range.points.filter(\.canStart).map(\.commit.hash) == ["split", "prior", "end"])
    #expect(range.points.filter(\.canEnd).map(\.commit.hash) == ["prior", "head"])
}

@Test func walkthroughExportOnlyContainsReaderData() throws {
    let payload = #"""
    {"id":9,"version":1,"base":"a","head":"b","branch":"../name","files":{"x":"+</script><script>external()"},
     "content":{"title":"Feature","overview":"Result","how":"Details","privateContext":"PRIVATE",
                "blocks":[{"kind":"demo","before":"A","after":"B","activity":"PRIVATE"}],"insights":[],"decisions":[]},
     "truncated":false,"conversations":[{"title":"PRIVATE"}]}
    """#
    let document = try JSONDecoder().decode(WalkthroughDocument.self, from: Data(payload.utf8))
    #expect(document.filename == "walkthrough-9-v1.html")
    #expect(document.revision.scope == "legacy" && document.revision.range.contains("local snapshot"))
    #expect(WalkthroughRevision.date(document.revision.created) == "Date unavailable")
    let html = try document.html()
    #expect(html.contains("function renderWalkthrough") && html.contains("default-src 'none'"))
    #expect(html.contains(#"\u003cscript>external()"#))
    #expect(!html.contains("PRIVATE") && !html.contains("</script><script>external()"))
}

@MainActor @Test func explainSavedTurnAndReopenEarlierWalkthrough() async throws {
    let home = try TestHome()
    defer { try? FileManager.default.removeItem(at: home.root) }
    let repository = home.root.appending(path: "repo")
    try FileManager.default.createDirectory(at: repository, withIntermediateDirectories: false)
    let sample = repository.appending(path: "feature.txt")
    func git(_ args: String...) throws {
        let process = Process()
        process.executableURL = Bundle.main.bundleURL.appending(path: "Contents/Helpers/git")
        process.environment = home.environment
        process.currentDirectoryURL = repository
        process.arguments = ["-c", "user.name=SOS", "-c", "user.email=test@localhost"] + args
        try process.run()
        process.waitUntilExit()
        try #require(process.terminationStatus == 0)
    }
    try git("init", "-q", "--template=", "-b", "main")
    try git("commit", "-qm", "Baseline", "--allow-empty")
    let worker = Process(), input = Pipe()
    worker.executableURL = URL(filePath: ProcessInfo.processInfo.environment["SOS_TEST_PYTHON"] ?? "/opt/homebrew/bin/python3")
    worker.currentDirectoryURL = home.root
    worker.environment = home.environment
    worker.standardInput = input
    worker.arguments = ["-IB", "-c", walkthroughProvider]
    try worker.run()
    defer {
        try? input.fileHandleForWriting.close()
        worker.waitUntilExit()
        #expect(worker.terminationStatus == 0)
    }
    func calls() -> String { (try? String(contentsOf: home.root.appending(path: "calls"), encoding: .utf8)) ?? "" }
    try await waitFor("isolated provider") { FileManager.default.fileExists(atPath: home.root.appending(path: "ready").path) }
    let daemon = try LocalDaemon(arguments: ["SOS", "--socket", home.root.appending(path: "s").path], environment: home.environment)
    let model = WorkspaceModel(localDaemon: daemon)
    let pane = ReadingPane(), reader = pane.reader
    defer { reader.stop(); model.disconnect() }
    model.open(repository)
    try await waitFor("catalog") { model.catalog.ready }
    pane.bind(model)
    pane.newChat(model)
    try await waitFor("new chat") { reader.ready }
    reader.walkthroughs.load(reader)
    try await waitFor("repository before first message") { !reader.walkthroughs.busy }
    #expect(reader.walkthroughs.listing != nil && reader.page == nil && model.catalog.snapshot.sessions.isEmpty)
    reader.setSlop(true)
    try await waitFor("Slop") { reader.attachedInSlop }
    reader.position.draft = "Private request for a change"
    reader.sendDraft()
    try await waitFor("permission") { reader.decision != nil }
    let permission = try #require(reader.decision)
    reader.answer(permission.id, .allow)
    try await waitFor("saved turn") { reader.canChangeHistory && reader.page?.records.compactMap(\.explainableTurn).count == 1 }
    let page = try #require(reader.page)
    let turn = SlopTurn(session: page.session.id, id: try #require(page.records.compactMap(\.explainableTurn).first))
    let state = reader.walkthroughs
    reader.position.draft = "Keep typing"
    #expect(state.explanations.isEmpty && calls().isEmpty)
    state.explain(turn, in: reader)
    try await waitFor("explanation") { !state.busy }
    guard case .ready(let blocks) = state.explanations[turn], case .prose(let text, _) = blocks.first else {
        Issue.record("Missing explanation for the selected Slop answer")
        return
    }
    #expect(String(text.characters) == "Reader only")
    state.explain(turn, in: reader)
    #expect(!state.busy && calls() == "E")
    func received(_ description: String) async throws {
        try await waitFor(description) { !state.busy }
        try #require(state.error == nil, "\(description): \(state.error ?? "")")
    }
    state.load(reader)
    try await received("list")
    #expect(state.listing?.start == nil)
    state.select(.snapshot, in: reader)
    try await received("preview snapshot")
    try #require(state.preview?.canGenerate == true)
    let snapshot = try #require(state.graph)
    #expect(snapshot.points.count == 1 && snapshot.points.allSatisfy { !$0.canStart && !$0.canEnd })
    try "revision one\n".write(to: sample, atomically: true, encoding: .utf8)
    state.generate(reader)
    try await waitFor("stale preview rejected") { !state.busy }
    #expect(state.error != nil && state.document == nil && state.preview == nil && calls() == "E")
    try git("add", "feature.txt")
    try git("commit", "-qm", "First feature")
    state.load(reader)
    try await received("committed range")
    state.select(.range, in: reader)
    try await received("preview range")
    state.history(.start, in: reader, query: "Baseline")
    try await received("commit search")
    let start = try #require(state.commits.first)
    state.choose(start, in: reader)
    try await received("preview confirmed range")
    #expect(state.preview?.commits == 1 && state.preview?.files == 1)
    state.generate(reader)
    try await received("generate")
    let original = try #require(state.document)
    try "revision two\n".write(to: sample, atomically: true, encoding: .utf8)
    try git("commit", "-qam", "Extend feature")
    state.load(reader)
    try await received("list eligible revisions")
    let update = try #require(state.listing?.updates.first)
    state.select(.range, in: reader)
    try await received("preview latest commit")
    let base = try #require(state.graph?.points.first { $0.commit.hash == original.base })
    state.choose(base, for: .start, in: reader)
    #expect(state.preview == nil && state.graph == nil)
    try await received("preview earlier start from graph")
    #expect(state.preview?.base == original.base && state.preview?.commits == 2)
    let earlierEnd = try #require(state.graph?.points.first { $0.commit.hash == original.head })
    state.choose(earlierEnd, for: .end, in: reader)
    try await received("preview earlier end from graph")
    #expect(state.preview?.end == original.head && state.preview?.commits == 1)
    #expect(state.commits.isEmpty && calls() == "EW")
    state.select(.update(update), in: reader)
    try await received("preview extension")
    let prior = try #require(state.graph?.points.first { $0.commit.hash == original.head })
    let confirmed = try #require(state.preview?.confirmation)
    state.choose(prior, for: .end, in: reader)
    #expect(!state.busy && state.preview?.confirmation == confirmed)
    #expect(state.preview?.commits == 1 && state.preview?.base == original.base)
    #expect(state.selection?.fields["base"] == nil)
    state.generate(reader)
    try await received("update")
    #expect(state.document?.id == original.id && state.document?.version == 2)
    state.load(reader)
    try await received("saved versions")
    #expect(state.listing?.entries.map(\.version) == [2, 1] && state.listing?.updates.isEmpty == true)
    let older = try #require(state.listing?.entries.last)
    state.open(older, in: reader)
    try await received("open immutable version")
    let reopened = try #require(state.document)
    #expect(reopened.version == 1 && reopened.files == original.files)
    let output = home.root.appending(path: reopened.filename)
    try reopened.save(to: output)
    let html = try String(contentsOf: output, encoding: .utf8)
    #expect(html.contains("revision one") && !html.contains("revision two"))
    #expect(!html.contains("Private request") && !html.contains("Private source"))
    let attributes = try FileManager.default.attributesOfItem(atPath: output.path)
    #expect(attributes[.posixPermissions] as? Int == 0o600)
    #expect(calls() == "EWW")
    #expect(reader.position.draft == "Keep typing" && reader.page?.records.map(\.identity) == page.records.map(\.identity))
}

// Only the model is scripted. The bundled daemon owns capture, stale checks and saved versions.
private let walkthroughProvider = #"""
import json, sys, threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
class Provider(BaseHTTPRequestHandler):
    def respond(self, obj):
        body = json.dumps(obj).encode()
        self.send_response(200)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(body)))
        self.end_headers()
        self.wfile.write(body)
    def do_GET(self):
        self.respond({'data': [{'id': 'mock'}]})
    def do_POST(self):
        messages = json.loads(self.rfile.read(int(self.headers['Content-Length'])))['messages']
        prompt = str(messages[0]['content'])
        if 'Generate a short session title' in prompt:
            reply = 'Private source'
        elif 'single Slop turn' in prompt:
            with open('calls','a') as f: f.write('E')
            reply = '**Reader only**'
        elif 'English walkthrough' in prompt:
            with open('calls','a') as f: f.write('W')
            reply = json.dumps(dict(title='Feature', overview='Result', how='Details', decisions=[],
                blocks=[dict(kind='flow', items=['Input'], paths=['feature.txt'])],
                insights=[dict(path='feature.txt', text='Change', line=1)]))
        elif not any(m['role'] == 'tool' for m in messages):
            arguments = dict(filePath=str(Path.cwd() / 'repo/feature.txt'), content='Original')
            call = dict(type='function', id='fixture-write', function=dict(name='write', arguments=json.dumps(arguments)))
            return self.respond(dict(choices=[dict(message=dict(role='assistant', tool_calls=[call]), finish_reason='tool_calls')]))
        else: reply = 'Saved'
        self.respond(dict(choices=[dict(message=dict(role='assistant', content=reply), finish_reason='stop')]))
server = ThreadingHTTPServer(('127.0.0.1', 0), Provider)
threading.Thread(target=server.serve_forever, daemon=True).start()
config = Path('.config/sos/config.json')
config.parent.mkdir(parents=True, exist_ok=True)
provider = dict(name='Mock', base_url=f'http://127.0.0.1:{server.server_port}')
config.write_text(json.dumps(dict(provider='custom-test', model='mock', reasoning='none', custom_providers={'custom-test':provider})))
config.chmod(0o600)
Path('ready').touch()
sys.stdin.buffer.read(1)
server.shutdown()
"""#
