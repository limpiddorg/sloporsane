import Foundation
import Testing
@testable import SOS

private func selectedDiff(boundary: Int64 = 14, revision: Int64 = 6, generation: Int64 = 3) throws -> SnapshotSelection {
    let run: WireValue = .object(["revision": .integer(revision), "steps": .array([.object([
        "generation": .integer(generation), "progress_boundary": .integer(boundary),
        "substeps": .array([.object(["diffs": .array([.object(["path": .string("src/text.swift"), "lazy": .boolean(true)])])])])])])])
    return try #require(SnapshotSelection(session: "impl", implementation: run, step: 0, substep: 0, path: "src/text.swift"))
}

private func diffReply(_ fields: [String: WireValue]) -> WireValue {
    var result: [String: WireValue] = ["sessionId": .string("impl"), "type": .string("implementation.diff")]
    result.merge(fields) { _, value in value }
    return .object(result)
}

@Test func fragmentOffsetsAreUTF8BytesAndAlwaysKeepTheHistoricalSelection() async throws {
    let selection = try selectedDiff()
    let file = try await selection.read { fields in
        #expect(fields["revision"]?.integer == 6 && fields["generation"]?.integer == 3 && fields["boundary"]?.integer == 14)
        #expect(fields["sessionId"]?.text == "impl" && fields["step"]?.integer == 0 && fields["substep"]?.integer == 0)
        #expect(fields["chunked"]?.flag == true && fields["path"]?.text == "src/text.swift")
        guard let field = fields["field"]?.text else {
            return diffReply(["diff": .object(["path": .string("src/text.swift"), "hunk_explanations": .array([.string("Fresh text")])]),
                              "sizes": .object(["before": .integer(0), "patch": .integer(4), "after": .integer(3)])])
        }
        let offset = try #require(fields["offset"]?.integer)
        let value: String
        switch (field, offset) {
        case ("patch", 0): value = "+é"
        case ("patch", 3): value = "!"
        case ("after", 0): value = "é"
        case ("after", 2): value = "!"
        default: throw ConnectionIssue.invalidFrame
        }
        return diffReply(["fragment": .object(["field": .string(field), "offset": .integer(Int64(offset)), "data": .string(value)])])
    }
    #expect(file.patch == "+é!" && file.before.isEmpty && file.after == "é!")
    #expect(file.explanations == ["Fresh text"])
    var cache = SnapshotCache()
    cache.insert(file, for: selection)
    #expect(cache[selection]?.after == "é!")
    let stale = try [selectedDiff(boundary: 15), selectedDiff(revision: 7), selectedDiff(generation: 4)]
    for key in stale { #expect(cache[key] == nil) }
}

@Test func mismatchedOrOversizedFragmentsDoNotPublishPartialDiffs() async throws {
    let selection = try selectedDiff()
    let metadata: WireValue = .object(["path": .string("src/text.swift")])
    for (name, offset, data) in [("patch", 1, "a"), ("before", 0, "x"), ("patch", 0, ""), ("patch", 0, "é")] {
        await #expect(throws: ConnectionIssue.self) {
            try await selection.read { fields in
                if fields["field"] == nil {
                    return diffReply(["diff": metadata, "sizes": .object(["patch": .integer(1), "before": .integer(0), "after": .integer(0)])])
                }
                return diffReply(["fragment": .object(["field": .string(name), "offset": .integer(Int64(offset)), "data": .string(data)])])
            }
        }
    }
    await #expect(throws: ConnectionIssue.self) {
        try await selection.read { _ in
            diffReply(["diff": metadata, "sizes": .object(["patch": .integer(1), "before": .integer(67_108_864), "after": .integer(0)])])
        }
    }
}

@Test func fullFileUsesSavedContextAndFileLocalHunkPositions() async throws {
    let file = try SnapshotFile(.object(["path": .string("example.swift"),
        "before": .string("/*\nold\n*/\ncontext\nlast\n"), "after": .string("/*\nnew\n*/\ncontext\n"),
        "patch": .string("--- example.swift\n+++ example.swift\n@@ -2 +2 @@\n-old\n+new\n@@ -5 +4,0 @@\n-last\n")]))
    let doc = try await SnapshotDocument.prepare(file)
    #expect(doc.positions == [1, 5])
    #expect(doc.lines.map(\.sign) == [" ", "-", "+", " ", " ", "-"])
    #expect(doc.lines.map(\.number) == [1, 2, 2, 3, 4, 5])
    #expect(doc.lines[4].text == "context")
    let colors = try await doc.highlights(path: file.path)
    #expect(colors[2]?.first?.kind == .comment)
    #expect(colors[4] == nil)
    let incomplete = try SnapshotFile(.object(["path": .string(file.path), "patch": .string(file.patch),
                                              "before": .string(""), "after": .string("")]))
    let fallback = try await SnapshotDocument.prepare(incomplete)
    #expect(fallback.lines.isEmpty && fallback.headers == [2, 5])
}

@Test func changesReadOnlyDirectSnapshotChildrenAndKeepRequiredBranches() throws {
    let files = ["src/lib/nested/one.swift", "src/lib/nested/two.swift", "src/lib/nested/tests/test.swift"].map {
        SnapshotChange(path: "/saved/" + $0, substep: 0, hunks: 1, added: true, removed: false)
    }
    let projection = SnapshotTree(files: files, root: "/saved")
    #expect(projection.initialReads(showAll: false) == ["", "src/lib/nested", "src/lib/nested/tests"])
    #expect(projection.initialReads(showAll: true) == ["", "src", "src/lib", "src/lib/nested", "src/lib/nested/tests"])
    let reply: WireValue = .object(["type": .string("implementation.directory"), "sessionId": .string("impl"),
        "tree": .string("tree"), "path": .string("src/lib/nested"),
        "entries": .array((0..<8).map { .object(["name": .string("neighbor-\($0)"), "directory": .boolean(false)]) })])
    let listing = try SnapshotTree.children(reply, session: "impl", tree: "tree", path: "src/lib/nested")
    let compact = projection.rows(entries: ["src/lib/nested": listing], expanded: [:], showAll: false)
    #expect(compact.first?.label == "src/lib/nested")
    #expect(compact.filter { $0.depth == 1 && !$0.ellipsis }.count == 5)
    #expect(compact.compactMap { $0.entry.change }.count == 3)
    #expect(compact.filter(\.ellipsis).count == 1)
    let all = projection.rows(entries: ["src/lib/nested": listing], expanded: [:], showAll: true)
    #expect(all.first?.label == "src" && all.filter { $0.label.hasPrefix("neighbor-") }.count == 8)
    #expect(throws: ConnectionIssue.self) {
        try SnapshotTree.children(reply, session: "impl", tree: "other", path: "src/lib/nested")
    }
}

@Test func treeKeepsTheInspectedSubstepWhenAFileChangesTwice() {
    let first = SnapshotChange(path: "src/state.swift", substep: 0, hunks: 1, added: true, removed: false)
    let second = SnapshotChange(path: first.path, substep: 1, hunks: 3, added: true, removed: true)
    let sibling = SnapshotChange(path: "src/other.swift", substep: 1, hunks: 2, added: true, removed: false)
    func targets(_ selected: SnapshotChange?) -> [SnapshotChange] {
        SnapshotTree(files: [first, second, sibling], root: "", selected: selected)
            .rows(entries: [:], expanded: [:], showAll: false).compactMap { $0.entry.change }
    }
    #expect(targets(nil) == [sibling, first])
    #expect(targets(sibling) == [sibling, second])
    #expect(targets(second) == [sibling, second])
}

@Test func reopeningChangesReusesOnlyTheCurrentSnapshotsDirectoryReads() {
    let file = SnapshotChange(path: "src/lib/file.swift", substep: 0, hunks: 1, added: true, removed: false)
    let tree = SnapshotTree(files: [file], root: "")
    var browsing = SnapshotTree.Browsing()
    #expect(browsing.targets(in: tree) == ["", "src/lib"])
    browsing.entries[""] = [.init(path: "docs", directory: true), .init(path: "tests", directory: true)]
    browsing.entries["src/lib"] = []
    browsing.showAll = true
    browsing.expanded["docs"] = true
    #expect(browsing.missing(browsing.targets(in: tree)) == ["docs", "src"])
    browsing.entries["docs"] = []
    browsing.failures["src"] = "Unavailable"

    let reopened = SnapshotTree(files: [file], root: "", selected: file)
    #expect(browsing.missing(browsing.targets(in: reopened)).isEmpty)
    let rows = reopened.rows(entries: browsing.entries, expanded: browsing.expanded, showAll: browsing.showAll)
    #expect(rows.filter(\.opened).map(\.label) == ["docs", "src", "lib"])
    let next = SnapshotTree.Browsing()
    #expect(next.missing(next.targets(in: reopened)) == ["", "src/lib"])
}
