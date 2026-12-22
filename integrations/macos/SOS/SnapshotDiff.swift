import SwiftUI

// Mount once per immutable file. Moving the hunk does not reload, remeasure or
// re-highlight the file, and colors never change the reading position.
struct SnapshotDiff: View {
    let file: SnapshotFile
    @Binding var hunk: Int
    @Binding var explain: Bool
    var showsPath = true
    @State private var document: SnapshotDocument?
    @State private var tokens: [Int: [SnapshotDocument.Token]] = [:]
    @State private var full = true
    @State private var error: String?

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            if showsPath {
                Text(verbatim: file.path).lineLimit(1).truncationMode(.middle).help(file.path).textSelection(.enabled)
            }
            if document?.lines.isEmpty == false {
                Picker("Code view", selection: $full) {
                    Text("Full file").tag(true)
                    Text("Patch").tag(false)
                }.pickerStyle(.segmented).labelsHidden().fixedSize()
            }
            explanation
            Divider()
            if let error { Text(verbatim: error).foregroundStyle(Color.slop).textSelection(.enabled) }
            else if let document {
                if document.lines.isEmpty {
                    Text("Full-file text is unavailable for this snapshot.").foregroundStyle(.secondary)
                }
                if document.patch.isEmpty { Text("No saved patch is available.").foregroundStyle(.secondary) }
                else { code(document) }
            } else { ProgressView("Preparing saved diff…") }
        }
        .task {
            do {
                let result = try await SnapshotDocument.prepare(file)
                try Task.checkCancellation()
                document = result
                tokens = (try? await result.highlights(path: file.path)) ?? [:]
            } catch { if !Task.isCancelled { self.error = error.localizedDescription } }
        }
    }

    @ViewBuilder private var explanation: some View {
        let text = file.explanations.indices.contains(hunk) ? file.explanations[hunk] : ""
        if text.isEmpty {
            Text("No explanation is available for this saved diff.").font(.callout).foregroundStyle(.secondary)
        } else {
            let label = explain ? "Collapse explanation" : "Expand explanation"
            Button { explain.toggle() } label: {
                HStack(spacing: 8) {
                    Text(verbatim: text).font(.callout).lineLimit(1)
                    Spacer(minLength: 0)
                    Image(systemName: explain ? "chevron.up" : "chevron.down").accessibilityHidden(true)
                }.padding(.horizontal, 8).frame(minHeight: 32).contentShape(Rectangle())
            }.buttonStyle(.plain).background(.primary.opacity(0.05), in: RoundedRectangle(cornerRadius: 8))
                .help(label).accessibilityLabel(label).accessibilityValue(text)
            if explain { SaneDocument(text: text).id(hunk) }
        }
    }

    private func code(_ doc: SnapshotDocument) -> some View {
        let whole = full && !doc.lines.isEmpty
        let indices = whole ? doc.lines.indices : doc.patch.indices
        let positions = whole ? doc.positions : doc.headers
        let anchor = positions.indices.contains(hunk) ? positions[hunk] : 0
        return ScrollViewReader { proxy in
            List(indices, id: \.self) { i in
                Group {
                    if whole { row(doc.lines[i], colors: tokens[i] ?? []) }
                    else {
                        let text = doc.patch[i]
                        Text(verbatim: String(text)).fixedSize(horizontal: false, vertical: true)
                            .frame(maxWidth: .infinity, minHeight: 18, alignment: .leading)
                            .background(text.hasPrefix("@@ ") && i == anchor ? Color.seaGlass.opacity(0.16) : tint(text.first))
                            .textSelection(.enabled)
                    }
                }.listRowInsets(EdgeInsets()).listRowSeparator(.hidden)
            }
            .listStyle(.plain).environment(\.defaultMinListRowHeight, 18).accessibilityLabel(whole ? "Historical file" : "Historical patch")
            .font(.system(.callout, design: .monospaced)).frame(height: 340)
            .onChange(of: anchor, initial: true) { _, value in proxy.scrollTo(value, anchor: .top) }
            .onChange(of: whole) { _, _ in proxy.scrollTo(anchor, anchor: .top) }
        }
    }

    private func tint(_ sign: Character?) -> Color {
        sign == "+" ? .sane.opacity(0.16) : sign == "-" ? .slop.opacity(0.16) : .clear
    }

    private func row(_ line: SnapshotDocument.Line, colors: [SnapshotDocument.Token]) -> some View {
        let active = line.sign != " " && line.hunk == hunk
        return HStack(alignment: .top, spacing: 0) {
            let number = Text(verbatim: "\(line.number) \(line.sign)")
                .frame(width: 72, alignment: .trailing).frame(minHeight: 18)
                .foregroundStyle(active ? Color.white : .secondary)
                .background(active ? Color(rgb: 0x3a4655) : .clear)
                .contentShape(Rectangle())
            if line.hunk >= 0 && line.sign != " " {
                Button { hunk = line.hunk } label: { number }.buttonStyle(.plain)
                    .accessibilityLabel("\(line.sign == "+" ? "Added" : "Removed") line \(line.number), select hunk \(line.hunk + 1)")
                    .accessibilityAddTraits(active ? .isSelected : []).help("Select hunk \(line.hunk + 1)")
            } else { number }
            Text(colored(String(line.text), tokens: colors)).textSelection(.enabled)
                .fixedSize(horizontal: false, vertical: true).padding(.leading, 14)
                .frame(maxWidth: .infinity, minHeight: 18, alignment: .leading).background(tint(line.sign))
        }
    }

    private func colored(_ text: String, tokens: [SnapshotDocument.Token]) -> AttributedString {
        guard !tokens.isEmpty else { return AttributedString(text) }
        var result = AttributedString()
        var start = text.startIndex
        for token in tokens {
            guard let range = Range(token.range, in: text), range.lowerBound >= start else { continue }
            result += AttributedString(String(text[start..<range.lowerBound]))
            var value = AttributedString(String(text[range]))
            switch token.kind {
            case .comment: value.foregroundColor = Color.secondary
            case .literal: value.foregroundColor = Color.orange
            case .keyword: value.foregroundColor = Color.purple
            }
            result += value
            start = range.upperBound
        }
        result += AttributedString(String(text[start...]))
        return result
    }
}
