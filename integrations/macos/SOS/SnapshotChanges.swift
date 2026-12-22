import SwiftUI

struct SnapshotChange: Hashable {
    let path: String
    let substep: Int
    let hunks: Int
    let added: Bool
    let removed: Bool

    static func files(_ step: WireValue) -> [Self] {
        (step["substeps"]?.items ?? []).enumerated().flatMap { index, part in
            guard !part.bool("unnecessary") else { return [Self]() }
            return (part["diffs"]?.items ?? []).compactMap { diff -> Self? in
                let path = diff.string("path")
                guard !path.isEmpty else { return nil }
                return Self(path: path, substep: index, hunks: max(0, diff["hunk_count"]?.integer ?? 0),
                            added: diff.bool("added"), removed: diff.bool("removed"))
            }
        }
    }
}

struct SnapshotTree {
    struct Entry {
        let path: String
        let directory: Bool
        var change: SnapshotChange?
        var required = false
    }
    struct Row {
        let entry: Entry
        let label: String
        let depth: Int
        let opened: Bool
        var ellipsis = false
    }

    struct Browsing {
        var showAll = false
        var expanded: [String: Bool] = [:]
        var entries: [String: [Entry]] = [:]
        var failures: [String: String] = [:]

        func targets(in tree: SnapshotTree) -> Set<String> {
            tree.initialReads(showAll: showAll).union(expanded.compactMap { $1 ? $0 : nil })
        }

        func missing(_ targets: Set<String>) -> [String] {
            targets.filter { entries[$0] == nil && failures[$0] == nil }.sorted()
        }
    }

    private var required: [String: [String: Entry]] = [:]
    private var external: [Entry] = []
    private var terminal: Set<String> = []

    init(files: [SnapshotChange], root: String, selected: SnapshotChange? = nil) {
        let prefix = root.hasSuffix("/") ? root : root + "/"
        // A path may have a different intermediate snapshot in several substeps.
        // Prefer the inspected substep, otherwise open its first occurrence.
        var targets: [String: SnapshotChange] = [:]
        for file in files where targets[file.path] == nil || file.substep == selected?.substep { targets[file.path] = file }
        for file in files where targets[file.path] == file {
            let path = !root.isEmpty && file.path.hasPrefix(prefix) ? String(file.path.dropFirst(prefix.count)) : file.path
            let parts = path.components(separatedBy: "/")
            guard parts.allSatisfy(Self.component) else {
                external.append(Entry(path: file.path, directory: false, change: file))
                continue
            }
            var parent = ""
            for (index, name) in parts.enumerated() {
                let child = parent.isEmpty ? name : parent + "/" + name
                let folder = index + 1 < parts.count
                if !folder { terminal.insert(parent) }
                required[parent, default: [:]][child] = Entry(path: child, directory: folder,
                                                              change: folder ? nil : file, required: true)
                parent = child
            }
        }
    }

    private static func component(_ name: String) -> Bool {
        !name.isEmpty && name != "." && name != ".." && !name.contains("/") && !name.utf8.contains(0)
    }

    static func children(_ reply: WireValue, session: String, tree: String, path: String) throws -> [Entry] {
        guard reply.string("type") == "implementation.directory", reply.string("sessionId") == session,
              reply.string("tree") == tree, reply["path"]?.text == path,
              case let .array(entries) = reply["entries"] else { throw ConnectionIssue.invalidFrame }
        return try entries.map { child in
            let name = child.string("name")
            guard component(name), case let .boolean(folder) = child["directory"] else { throw ConnectionIssue.invalidFrame }
            return Entry(path: path.isEmpty ? name : path + "/" + name, directory: folder)
        }
    }

    func initialReads(showAll: Bool) -> Set<String> {
        (showAll ? Set(required.keys) : terminal).union([""])
    }

    func rows(entries: [String: [Entry]], expanded: [String: Bool], showAll: Bool) -> [Row] {
        var result: [Row] = []
        func append(_ path: String, depth: Int) {
            let fixed = required[path] ?? [:]
            let includeNeighbors = showAll || path.isEmpty || terminal.contains(path) || expanded[path] == true
            let neighbors = includeNeighbors ? (entries[path] ?? []).filter { fixed[$0.path] == nil } : []
            let count = !showAll && terminal.contains(path) ? max(0, 5 - fixed.count) : neighbors.count
            let visible = (Array(fixed.values) + Array(neighbors.prefix(count))).sorted {
                $0.directory == $1.directory ? $0.path < $1.path : $0.directory
            }
            for first in visible {
                var end = first
                while !showAll, end.directory, end.required, !terminal.contains(end.path), expanded[end.path] == nil,
                      let next = required[end.path], next.count == 1, let child = next.values.first, child.directory {
                    end = child
                }
                let label = path.isEmpty ? end.path : String(end.path.dropFirst(path.count + 1))
                let opened = end.directory && (expanded[end.path] ?? end.required)
                result.append(Row(entry: end, label: label, depth: depth, opened: opened))
                if opened { append(end.path, depth: depth + 1) }
            }
            if neighbors.count > count {
                result.append(Row(entry: Entry(path: path, directory: false), label: "… \(neighbors.count - count) hidden", depth: depth, opened: false, ellipsis: true))
            }
        }
        append("", depth: 0)
        result += external.map { Row(entry: $0, label: $0.path, depth: 0, opened: false) }
        return result
    }
}

struct SnapshotChanges: View {
    private struct DirectoryRead: Equatable {
        let paths: Set<String>
        let retry: Int
    }

    let reader: SessionReader
    let session: String
    let step: Int
    let tree: String
    let projection: SnapshotTree
    let selected: SnapshotChange?
    @Binding var browsing: SnapshotTree.Browsing
    let inspect: (SnapshotChange) -> Void
    @State private var loading: String?
    @State private var retry = 0

    var body: some View {
        let rows = projection.rows(entries: browsing.entries, expanded: browsing.expanded, showAll: browsing.showAll)
        let targets = browsing.targets(in: projection)
        ScrollViewReader { proxy in
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 4) {
                    if tree.isEmpty { Text("No saved directory baseline. Showing captured changes only.").foregroundStyle(.secondary) }
                    ForEach(rows.indices, id: \.self) { i in
                        row(rows[i]).padding(.leading, CGFloat(min(6, rows[i].depth) * 12)).id(i)
                    }
                    if loading != nil { ProgressView("Reading saved directory…").controlSize(.small) }
                    ForEach(browsing.failures.keys.sorted(), id: \.self) { path in
                        Text(verbatim: browsing.failures[path] ?? "").foregroundStyle(Color.slop)
                        Button("Retry directory") { browsing.failures[path] = nil; retry += 1 }.help(path.isEmpty ? "Retry root" : path)
                    }
                    if browsing.showAll || rows.contains(where: { $0.ellipsis || ($0.entry.directory && $0.label.contains("/")) }) {
                        Button(browsing.showAll ? "Compact" : "Show all") { browsing.expanded.removeAll(); browsing.showAll.toggle() }
                            .frame(maxWidth: .infinity).padding(.vertical, 8)
                    }
                }.frame(maxWidth: .infinity, alignment: .leading)
            }.accessibilityLabel("Historical changes")
                .onChange(of: selected.flatMap { file in rows.firstIndex { $0.entry.change == file } }, initial: true) { _, i in
                    if let i { proxy.scrollTo(i) }
                }
        }.frame(idealHeight: min(240, CGFloat(rows.count + browsing.failures.count + 2) * 32), maxHeight: 300)
        .task(id: DirectoryRead(paths: targets, retry: retry)) { await load(targets) }
    }

    @ViewBuilder private func row(_ row: SnapshotTree.Row) -> some View {
        let entry = row.entry
        if let file = entry.change {
            Button {
                inspect(file)
            } label: {
                HStack(spacing: 8) {
                    Image(systemName: file.added && !file.removed ? "plus" : file.removed && !file.added ? "minus" : "plusminus")
                        .foregroundStyle(file.added == file.removed ? Color.primary : file.added ? Color.sane : Color.slop)
                        .frame(width: 14).accessibilityHidden(true)
                    Text(verbatim: row.label).fixedSize(horizontal: false, vertical: true)
                }.padding(.horizontal, 4).frame(maxWidth: .infinity, minHeight: 28, alignment: .leading)
                    .background(file == selected ? Color.primary.opacity(0.08) : .clear, in: RoundedRectangle(cornerRadius: 6))
                    .contentShape(Rectangle())
            }.buttonStyle(.plain).help(file.path)
                .accessibilityLabel("Inspect \(file.path), substep \(file.substep + 1)")
                .accessibilityAddTraits(file == selected ? .isSelected : [])
        } else if entry.directory {
            Button {
                browsing.expanded[entry.path] = !row.opened
                if !row.opened, browsing.failures.removeValue(forKey: entry.path) != nil { retry += 1 }
            } label: {
                HStack(spacing: 8) {
                    Image(systemName: row.opened ? "chevron.down" : "chevron.right").frame(width: 14).accessibilityHidden(true)
                    Text(verbatim: row.label + "/").lineLimit(browsing.showAll ? nil : 1).truncationMode(.middle)
                }.padding(.horizontal, 4).frame(maxWidth: .infinity, minHeight: 28, alignment: .leading).contentShape(Rectangle())
            }.buttonStyle(.plain).help(entry.path).accessibilityLabel(entry.path)
                .accessibilityValue(row.opened ? "Expanded" : "Collapsed")
        } else { Text(verbatim: row.label).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true).padding(.leading, 26) }
    }

    private func load(_ targets: Set<String>) async {
        loading = nil
        guard !tree.isEmpty, let peer = reader.controlPeer, session == reader.page?.session.id else { return }
        for path in browsing.missing(targets) {
            guard !Task.isCancelled else { return }
            loading = path
            do {
                let reply = try await peer.control("implementation.directory", ["sessionId": .string(session),
                    "tree": .string(tree), "step": .integer(Int64(step)), "path": .string(path)])
                try Task.checkCancellation()
                browsing.entries[path] = try SnapshotTree.children(reply, session: session, tree: tree, path: path)
            } catch {
                guard !Task.isCancelled else { return }
                browsing.failures[path] = "\(path.isEmpty ? "Root" : path): \(error.localizedDescription)"
            }
            loading = nil
        }
    }
}
