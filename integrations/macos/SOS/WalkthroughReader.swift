import ImageIO
import SwiftUI

struct WalkthroughReader: View {
    enum Section: String, CaseIterable { case overview = "Overview", insights = "Technical insights", decisions = "Decisions" }
    let document: WalkthroughDocument
    @State private var section = Section.overview
    @State private var selected: String?
    @State private var decision: Int?
    private var content: WalkthroughDocument.Content { document.content }

    var body: some View {
        HStack(spacing: 12) {
            let branch = document.branch.isEmpty ? "Detached HEAD" : document.branch
            Text(verbatim: branch).lineLimit(1).truncationMode(.middle).foregroundStyle(Color.seaGlass).help(branch)
            Spacer(minLength: 0)
            Picker("Walkthrough section", selection: $section) {
                ForEach(Section.allCases, id: \.self) { Text($0.rawValue).tag($0) }
            }.pickerStyle(.segmented).labelsHidden().fixedSize()
        }
        switch section {
        case .overview: overview
        case .insights: insights
        case .decisions: decisions
        }
    }

    private var overview: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                Text(verbatim: content.title).heroTitle(26)
                Text(verbatim: content.overview).font(.custom("DM Sans", size: 16)).lineSpacing(4)
                if document.truncated {
                    Text("The explanation uses a partial diff. The complete patch is in Technical insights.").foregroundStyle(.secondary)
                }
                blocks(diagrams: false)
                Text(verbatim: content.howTitle ?? "How it works").heroTitle().padding(.top, 8)
                Text(verbatim: content.how).lineSpacing(4)
                blocks(diagrams: true)
                if document.version > 1, let revision = content.revisionNote {
                    Divider()
                    Text("New in revision \(document.version)").bold().accessibilityAddTraits(.isHeader)
                    Text(verbatim: revision).lineSpacing(4)
                }
                if let changed = content.changedPaths, !changed.isEmpty {
                    DisclosureGroup("What changed between revisions?") {
                        VStack(alignment: .leading, spacing: 8) {
                            ForEach(changed.indices, id: \.self) { i in link(changed[i]) }
                        }.padding(.top, 8)
                    }
                }
                Divider()
                let count = document.files.count
                Button("View full diff · \(count) \(count == 1 ? "file" : "files")") { inspect(nil) }
                    .buttonStyle(.borderedProminent).tint(Color.sane).disabled(count == 0)
            }.textSelection(.enabled).frame(maxWidth: 760, alignment: .leading).padding(12)
                .frame(maxWidth: .infinity)
        }
    }

    @ViewBuilder private var insights: some View {
        if document.files.isEmpty {
            Text("No files in the cumulative diff.").foregroundStyle(.secondary).frame(maxWidth: .infinity, maxHeight: .infinity)
        } else {
            HSplitView {
                ScrollViewReader { proxy in
                    List(document.files.keys.sorted(), id: \.self, selection: $selected) { path in
                        Text(verbatim: path).lineLimit(2).truncationMode(.middle).help(path).padding(.vertical, 8)
                    }.listStyle(.inset).accessibilityLabel("Files in the cumulative diff")
                        .onAppear {
                            if selected == nil { selected = document.files.keys.min() }
                            if let selected { proxy.scrollTo(selected) }
                        }
                }.frame(minWidth: 144, idealWidth: 208, maxWidth: 320)
                VStack(alignment: .leading, spacing: 12) {
                    if let selected, let patch = document.files[selected] {
                        if let index = content.decisions.firstIndex(where: { $0.path == selected }) {
                            Button("Why this approach?") { decision = index; section = .decisions }
                                .buttonStyle(.link).tint(Color.sane)
                        }
                        WalkthroughPatch(path: selected, patch: patch, notes: content.insights.filter { $0.path == selected })
                            .id(selected)
                    } else { Text("Select a file to read its saved patch.").foregroundStyle(.secondary) }
                }.frame(minWidth: 304, maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading).padding(.leading, 12)
            }
        }
    }

    private var decisions: some View {
        ScrollViewReader { proxy in
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    if content.decisions.isEmpty { Text("No documented tradeoffs for this change.").foregroundStyle(.secondary) }
                    ForEach(content.decisions.indices, id: \.self) { i in
                        let note = content.decisions[i]
                        VStack(alignment: .leading, spacing: 12) {
                            if let title = note.title { Text(verbatim: title).bold().accessibilityAddTraits(.isHeader) }
                            Text(verbatim: note.text).lineSpacing(4)
                            link(note.path)
                            Divider()
                        }.id(i)
                    }
                }.textSelection(.enabled).frame(maxWidth: .infinity, alignment: .leading).padding(12)
            }.onAppear {
                if let decision { proxy.scrollTo(decision, anchor: .top); self.decision = nil }
            }
        }
    }

    @ViewBuilder private func blocks(diagrams: Bool) -> some View {
        ForEach(content.blocks.indices, id: \.self) { i in
            let block = content.blocks[i]
            if block.diagram == diagrams { WalkthroughBlock(block: block, files: document.files, inspect: inspect) }
        }
    }

    @ViewBuilder private func link(_ path: String) -> some View {
        if document.files[path] != nil {
            Button(path) { inspect(path) }.buttonStyle(.link).tint(Color.sane).lineLimit(2).truncationMode(.middle).help(path)
        }
        else { Text("\(path) · No longer in the cumulative diff").foregroundStyle(.secondary) }
    }

    private func inspect(_ path: String?) {
        selected = path ?? document.files.keys.min()
        section = .insights
    }
}

private struct WalkthroughBlock: View {
    let block: WalkthroughDocument.Block
    let files: [String: String]
    let inspect: (String?) -> Void
    @State private var scenario = 0
    @State private var after = true

    var body: some View {
        GroupBox {
            VStack(alignment: .leading, spacing: 12) {
                Text(verbatim: block.title.flatMap { $0.isEmpty ? nil : $0 } ?? block.kind.capitalized)
                    .bold().accessibilityAddTraits(.isHeader)
                switch block.kind {
                case "demo": demo
                case "flow", "sequence":
                    let items = block.items ?? []
                    let paths = block.paths ?? []
                    ForEach(items.indices, id: \.self) { i in
                        HStack(alignment: .firstTextBaseline, spacing: 8) {
                            if block.kind == "sequence" { Text("\(i + 1).") }
                            else { Image(systemName: i == 0 ? "circle" : "arrow.down").foregroundStyle(Color.seaGlass).accessibilityHidden(true) }
                            if paths.indices.contains(i), files[paths[i]] != nil {
                                Button(items[i]) { inspect(paths[i]) }.buttonStyle(.link).tint(Color.sane)
                                    .multilineTextAlignment(.leading).help("Show changes in \(paths[i])")
                            } else { Text(verbatim: items[i]) }
                        }
                    }
                case "benchmark", "table":
                    let rows = block.rows ?? []
                    ScrollView(.horizontal) {
                        Grid(alignment: .leading, horizontalSpacing: 24, verticalSpacing: 12) {
                            ForEach(rows.indices, id: \.self) { i in
                                GridRow {
                                    ForEach(rows[i].indices, id: \.self) { j in
                                        Text(verbatim: rows[i][j]).fontWeight(i == 0 ? .bold : .regular)
                                    }
                                }
                            }
                        }
                    }
                case "image":
                    if let image = thumbnail() {
                        Image(image, scale: 1, label: Text(verbatim: block.path ?? "Saved image"))
                            .resizable().scaledToFit().frame(maxHeight: 360)
                    } else { Text("Preview unavailable: \(block.path ?? "")") }
                case "code", "command", "test":
                    ScrollView(.horizontal) {
                        Text(verbatim: block.text ?? "").font(.body.monospaced()).padding(.bottom, 8)
                    }
                    if block.kind != "code" { Text("Not run by Walkthrough").foregroundStyle(.secondary) }
                default: Text(verbatim: block.text ?? "")
                }
            }.frame(maxWidth: .infinity, alignment: .leading).padding(8)
        }
    }

    @ViewBuilder private var demo: some View {
        let examples = block.cases ?? []
        let current = examples.indices.contains(scenario) ? examples[scenario] : nil
        if examples.count > 1 {
            Picker("Scenario", selection: $scenario) {
                ForEach(examples.indices, id: \.self) { Text(verbatim: examples[$0].label).tag($0) }
            }
        } else if let current { Text(verbatim: current.label).foregroundStyle(.secondary) }
        Text(verbatim: after ? current?.after ?? block.after ?? "" : current?.before ?? block.before ?? "")
            .font(.custom("DM Sans", size: 15).weight(.medium)).padding(16).frame(maxWidth: .infinity, alignment: .leading)
            .background(Color.readingSurface, in: RoundedRectangle(cornerRadius: 8))
        HStack(spacing: 12) {
            Text("Illustrative example").font(.custom("DM Sans", size: 13)).foregroundStyle(.secondary)
            Spacer(minLength: 0)
            Picker("Example", selection: $after) {
                Text("Before").tag(false)
                Text("After").tag(true)
            }.pickerStyle(.segmented).fixedSize()
        }
    }

    private func thumbnail() -> CGImage? {
        guard let url = block.data, let comma = url.firstIndex(of: ","),
              ["data:image/png;base64", "data:image/jpeg;base64"].contains(String(url[..<comma])),
              let data = Data(base64Encoded: String(url[url.index(after: comma)...])), data.count <= 512 * 1024,
              let source = CGImageSourceCreateWithData(data as CFData, nil), let type = CGImageSourceGetType(source),
              ["public.png", "public.jpeg"].contains(type as String) else { return nil }
        return CGImageSourceCreateThumbnailAtIndex(source, 0, [kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceThumbnailMaxPixelSize: 1024] as CFDictionary)
    }
}

private struct WalkthroughPatch: View {
    let path, patch: String
    let notes: [WalkthroughDocument.Note]
    @State private var file: SnapshotFile?
    @State private var hunk = 0
    @State private var explain = false
    @State private var targets = [Int]()
    @State private var failure: String?

    var body: some View {
        ScrollViewReader { proxy in
            ScrollView {
                VStack(alignment: .leading, spacing: 12) {
                    ForEach(notes.indices, id: \.self) { i in
                        let note = notes[i]
                        if let title = note.title { Text(verbatim: title).bold().accessibilityAddTraits(.isHeader) }
                        Text(verbatim: note.text).lineSpacing(4).textSelection(.enabled)
                        if let line = note.line, line > 0, targets.indices.contains(i), targets[i] >= 0 {
                            Button("Show change at line \(line)") {
                                hunk = targets[i]
                                proxy.scrollTo("saved-patch", anchor: .top)
                            }.buttonStyle(.link).tint(Color.sane)
                        }
                    }
                    if let file { SnapshotDiff(file: file, hunk: $hunk, explain: $explain).id("saved-patch") }
                    else if let failure { Text(failure).foregroundStyle(Color.slop) }
                    else { ProgressView("Preparing saved patch…").controlSize(.small) }
                }.frame(maxWidth: .infinity, alignment: .leading)
            }
        }.task {
            // Walkthroughs store only patches. Empty sides select the snapshot
            // reader's patch fallback without loading any checkout files.
            let ranges = await Self.hunkRanges(patch)
            guard !Task.isCancelled else { return }
            let positions = notes.map { note in ranges.firstIndex { $0.contains(note.line ?? 0) } ?? -1 }
            let explanations = ranges.indices.map { index in
                notes.indices.filter { positions[$0] == index }.map { notes[$0].text }.joined(separator: "\n\n")
            }
            targets = positions
            hunk = positions.first(where: { $0 >= 0 }) ?? 0
            do {
                file = try SnapshotFile(.object(["path": .string(path), "patch": .string(patch), "before": .string(""),
                    "after": .string(""), "hunk_explanations": .array(explanations.map(WireValue.string))]))
            } catch { failure = error.localizedDescription }
        }
    }

    nonisolated static func hunkRanges(_ patch: String) async -> [Range<Int>] {
        patch.split(whereSeparator: { $0 == "\n" || $0 == "\r\n" }).filter { $0.hasPrefix("@@ ") }.map { header in
            let fields = header.split(separator: " ")
            guard fields.count >= 4, fields[2].first == "+" else { return 0..<0 }
            let pair = fields[2].dropFirst().split(separator: ",")
            guard let first = pair.first.flatMap({ Int($0) }), first > 0,
                  let count = pair.count == 2 ? Int(pair[1]) : 1, count >= 0, count <= Int.max - first else { return 0..<0 }
            return first..<(first + count)
        }
    }
}
