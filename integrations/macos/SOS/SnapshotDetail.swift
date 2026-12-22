import Foundation

// The same path may name several different intermediate files, even in one step.
struct SnapshotSelection: Hashable, Sendable {
    let session: String
    let revision: Int
    let step: Int
    let generation: Int
    let boundary: Int
    let substep: Int
    let path: String

    init?(session: String, implementation: WireValue, step: Int, substep: Int, path: String) {
        guard !session.isEmpty, !path.isEmpty, let revision = implementation["revision"]?.integer, revision >= 0,
              let steps = implementation["steps"]?.items, steps.indices.contains(step),
              let generation = steps[step]["generation"]?.integer, generation >= 0,
              let boundary = steps[step]["progress_boundary"]?.integer, boundary >= 0,
              let parts = steps[step]["substeps"]?.items, parts.indices.contains(substep),
              parts[substep]["diffs"]?.items.contains(where: { $0.string("path").utf8.elementsEqual(path.utf8) }) == true else { return nil }
        self.session = session
        self.revision = revision
        self.step = step
        self.generation = generation
        self.boundary = boundary
        self.substep = substep
        self.path = path
    }

    var fields: [String: WireValue] {
        ["sessionId": .string(session), "revision": .integer(Int64(revision)), "step": .integer(Int64(step)),
         "generation": .integer(Int64(generation)), "boundary": .integer(Int64(boundary)),
         "substep": .integer(Int64(substep)), "path": .string(path), "chunked": .boolean(true)]
    }

    // sosd checks these fields on every read. Replies carry the session and request ID,
    // not a new boundary. DaemonConnection.control correlates each individual request.
    func read(using request: @Sendable ([String: WireValue]) async throws -> WireValue) async throws -> SnapshotFile {
        func fetch(_ extra: [String: WireValue] = [:]) async throws -> WireValue {
            try Task.checkCancellation()
            let reply = try await request(fields.merging(extra) { _, value in value })
            try Task.checkCancellation()
            guard reply.string("type") == "implementation.diff", reply.string("sessionId") == session else {
                throw ConnectionIssue.invalidFrame
            }
            return reply
        }
        let reply = try await fetch()
        guard case var .object(metadata) = reply["diff"],
              metadata["path"]?.text?.utf8.elementsEqual(path.utf8) == true else { throw ConnectionIssue.invalidFrame }
        if let sizes = reply["sizes"] {
            let names = ["patch", "before", "after"]
            var remaining = 64 * 1024 * 1024
            let lengths = try names.map { name in
                guard let length = sizes[name]?.integer, (0...remaining).contains(length) else {
                    throw ConnectionIssue("Invalid or oversized saved diff.")
                }
                remaining -= length
                return length
            }
            for (name, length) in zip(names, lengths) {
                var text = ""
                text.reserveCapacity(length)
                while text.utf8.count < length {
                    let offset = text.utf8.count
                    let next = try await fetch(["field": .string(name), "offset": .integer(Int64(offset))])
                    guard let part = next["fragment"], part.string("field") == name, part["offset"]?.integer == offset,
                          let data = part["data"]?.text, !data.isEmpty,
                          data.utf8.count <= min(length - offset, 1024 * 1024) else {
                        throw ConnectionIssue("Incomplete or mismatched saved diff fragment.")
                    }
                    text += data
                }
                metadata[name] = .string(text)
            }
        }
        return try SnapshotFile(.object(metadata))
    }
}

struct SnapshotFile: Sendable {
    let path: String
    let before: String
    let after: String
    let patch: String
    let explanations: [String]
    var size: Int { before.utf8.count + after.utf8.count + patch.utf8.count + explanations.reduce(0) { $0 + $1.utf8.count } }

    init(_ diff: WireValue) throws {
        guard let path = diff["path"]?.text, !path.isEmpty, let patch = diff["patch"]?.text,
              let before = diff["before"]?.text, let after = diff["after"]?.text else {
            throw ConnectionIssue("The saved snapshot is incomplete. No checkout file was read.")
        }
        self.path = path
        self.before = before
        self.after = after
        self.patch = patch
        explanations = diff["hunk_explanations"]?.items.map { $0.text ?? "" } ?? []
    }
}

struct SnapshotCache {
    private var entries: [(selection: SnapshotSelection, file: SnapshotFile)] = []
    private let limit = 16 * 1024 * 1024

    subscript(_ selection: SnapshotSelection) -> SnapshotFile? {
        entries.first { $0.selection == selection && $0.file.path.utf8.elementsEqual(selection.path.utf8) }?.file
    }

    mutating func insert(_ file: SnapshotFile, for selection: SnapshotSelection) {
        guard file.size <= limit, file.path.utf8.elementsEqual(selection.path.utf8) else { return }
        entries.removeAll { $0.selection == selection }
        entries.append((selection, file))
        while entries.count > 8 || entries.reduce(0, { $0 + $1.file.size }) > limit { entries.removeFirst() }
    }
}
