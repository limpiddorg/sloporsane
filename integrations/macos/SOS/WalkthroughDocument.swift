import Darwin
import Foundation

// Decode a saved revision, never the surrounding reply or its private preview.
// This also whitelists the fields that can leave the app in an offline copy.
struct WalkthroughDocument: Codable, Sendable {
    struct Content: Codable {
        let title, overview, how: String
        let howTitle, revisionNote: String?
        let changedPaths: [String]?
        let blocks: [Block]
        let insights, decisions: [Note]
    }
    struct Note: Codable {
        let title: String?
        let path, text: String
        let line: Int?
    }
    struct Block: Codable {
        struct Example: Codable {
            let label, before, after: String
        }
        let kind: String
        let title, text, before, after, data, path: String?
        let items, paths: [String]?
        let rows: [[String]]?
        let cases: [Example]?
        var diagram: Bool { ["flow", "sequence", "code"].contains(kind) }
    }

    let id, version: Int64
    let base, head, branch: String
    let scope, tree: String?
    let created: Int64?
    let files: [String: String]
    let truncated: Bool
    let content: Content

    var revision: WalkthroughRevision {
        WalkthroughRevision(id: id, version: version, scope: scope ?? "legacy", base: base, head: head,
                            created: created ?? 0, compatible: false)
    }

    var filename: String { "walkthrough-\(id)-v\(version).html" }

    func html() throws -> String {
        guard let source = Bundle.main.url(forResource: "viewer", withExtension: "js") else {
            throw ConnectionIssue("The bundled offline reader is missing. Reinstall SOS.")
        }
        let viewer = try String(contentsOf: source, encoding: .utf8)
        // Keep even HTML patches inside the JSON script. Only the bundled module runs.
        let data = String(decoding: try JSONEncoder().encode(self), as: UTF8.self)
            .replacingOccurrences(of: "<", with: "\\u003c", options: .literal)
        return """
        <!doctype html><html lang="en"><meta charset="utf-8">
        <meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data:; base-uri 'none'; form-action 'none'">
        <meta name="viewport" content="width=device-width, initial-scale=1"><title>Walkthrough</title>
        <body style="margin:0"><div id="viewer"></div>
        <script type="application/json" id="doc">\(data)</script>
        <script type="module">\(viewer)
        renderWalkthrough(document.getElementById('viewer'), JSON.parse(document.getElementById('doc').textContent));
        </script></body></html>
        """
    }

    func save(to destination: URL) throws {
        let bytes = Data(try html().utf8)
        let staging = destination.deletingLastPathComponent().appending(path: ".\(UUID().uuidString)")
        let fd = Darwin.open(staging.path, O_WRONLY | O_CREAT | O_EXCL, 0o600)
        guard fd >= 0 else { throw CocoaError(.fileWriteUnknown) }
        defer { try? FileManager.default.removeItem(at: staging) }
        let output = FileHandle(fileDescriptor: fd, closeOnDealloc: true)
        try output.write(contentsOf: bytes)
        try output.close()
        guard rename(staging.path, destination.path) == 0 else { throw CocoaError(.fileWriteUnknown) }
    }
}
