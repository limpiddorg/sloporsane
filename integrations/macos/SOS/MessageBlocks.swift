import SwiftUI

enum MessageBlock: Sendable {
    case prose(AttributedString, heading: Int)
    case code(String, language: String)
    case table(MessageTable)

    private static func inline(_ raw: String) -> AttributedString {
        let options = AttributedString.MarkdownParsingOptions(interpretedSyntax: .inlineOnlyPreservingWhitespace)
        guard var value = try? AttributedString(markdown: raw, options: options) else { return AttributedString(raw) }
        // Rendering saved text must never load an image or open a checkout path.
        value.imageURL = nil
        for run in value.runs {
            if let url = run.link {
                let scheme = url.scheme?.lowercased()
                if (scheme == "https" || scheme == "http"), url.host?.isEmpty == false,
                   url.user == nil, url.password == nil {
                    value[run.range].foregroundColor = Color.seaGlass
                } else { value[run.range].link = nil }
            }
            if run.inlinePresentationIntent?.contains(.code) == true {
                value[run.range].font = Font.system(size: 14, design: .monospaced)
                value[run.range].backgroundColor = Color.primary.opacity(0.08)
            }
        }
        return value
    }

    static func parse(_ text: String) -> [Self] {
        var result: [Self] = []
        var lines: [String] = []
        var fence: (delimiter: String, indent: Int, language: String)?
        func flush(heading: Int = 0) {
            guard !lines.isEmpty else { return }
            let raw = lines.joined(separator: "\n")
            lines.removeAll(keepingCapacity: true)
            if let fence {
                result.append(.code(raw, language: fence.language))
            } else {
                result.append(.prose(inline(raw), heading: heading))
            }
        }
        let parts = text.split(omittingEmptySubsequences: false, whereSeparator: \.isNewline)
        var index = 0
        while index < parts.count {
            let part = parts[index]
            index += 1
            let indent = part.prefix(3).prefix { $0 == " " }
            let line = part.dropFirst(indent.count)
            if let open = fence {
                if line.hasPrefix(open.delimiter), line.drop(while: { $0 == line.first }).allSatisfy(\.isWhitespace) {
                    flush()
                    fence = nil
                } else { lines.append(String(part.dropFirst(min(indent.count, open.indent)))) }
                continue
            }
            if line.hasPrefix("```") || line.hasPrefix("~~~") {
                let delimiter = line.prefix { $0 == line.first }
                let info = line.dropFirst(delimiter.count)
                if line.first == "`", info.contains("`") { lines.append(String(part)); continue }
                flush()
                let language = info.split(whereSeparator: \.isWhitespace).first.map(String.init) ?? ""
                fence = (String(delimiter), indent.count, language)
            } else if line.allSatisfy(\.isWhitespace) {
                flush()
            } else if line.contains("|"), let table = parseTable(header: line, remaining: parts[index...]) {
                flush()
                result.append(.table(table))
                index += table.rows.count // Separator plus body; the header was consumed above.
            } else {
                let level = line.prefix { $0 == "#" }.count
                if (1...6).contains(level), line.dropFirst(level).first?.isWhitespace == true {
                    flush()
                    let heading = line.dropFirst(level).trimmingCharacters(in: .whitespaces)
                    lines.append(heading.replacing(/\s+#+$/, with: ""))
                    flush(heading: level)
                } else if line.hasPrefix("- ") || line.hasPrefix("* ") || line.hasPrefix("+ ") {
                    let item = line.dropFirst(2)
                    let marker: String
                    if item.hasPrefix("[ ] ") { marker = "☐ " }
                    else if item.hasPrefix("[x] ") || item.hasPrefix("[X] ") { marker = "☑︎ " }
                    else { marker = "• " }
                    lines.append(String(indent) + marker + item.dropFirst(marker == "• " ? 0 : 4))
                } else if line.hasPrefix("> ") {
                    lines.append("│ " + line.dropFirst(2))
                } else { lines.append(String(part)) }
            }
        }
        flush()
        return result
    }

    private static func parseTable(header: Substring, remaining: ArraySlice<Substring>) -> MessageTable? {
        guard let separator = remaining.first, separator.contains("-"), separator.contains("|") else { return nil }
        let markers = cells(separator)
        guard !markers.isEmpty, markers.allSatisfy({ $0.wholeMatch(of: /:?-+:?/) != nil }) else { return nil }
        let titles = cells(header)
        guard titles.count == markers.count else { return nil }
        let columns = markers.map { marker -> MessageTable.Column in
            guard marker.hasSuffix(":") else { return .leading }
            return marker.hasPrefix(":") ? .center : .trailing
        }
        var rows = [titles.map(inline)]
        // Grid measures every cell. Leave oversized or malformed rows in the transcript.
        for line in remaining.dropFirst() {
            guard (rows.count + 1) * columns.count <= MessageTable.maxCells else { break }
            let content = line.drop(while: \.isWhitespace)
            guard line.contains("|"), !content.hasPrefix("```"), !content.hasPrefix("~~~") else { break }
            let row = cells(line)
            guard row.count == columns.count else { break }
            rows.append(row.map(inline))
        }
        return MessageTable(columns: columns, rows: rows)
    }

    private static func cells(_ source: Substring) -> [String] {
        let line = source.trimmingCharacters(in: .whitespaces)
        var cells: [String] = []
        var cell = ""
        var escaped = false
        for character in line {
            if character == "|" && !escaped {
                guard cells.count <= MessageTable.maxColumns else { return [] }
                cells.append(cell.trimmingCharacters(in: .whitespaces))
                cell = ""
            } else {
                if character == "|" { cell.removeLast() }
                cell.append(character)
            }
            escaped = character == "\\" && !escaped
        }
        guard !cells.isEmpty else { return [] }
        if line.first == "|" { cells.removeFirst() }
        if !cell.isEmpty { cells.append(cell.trimmingCharacters(in: .whitespaces)) }
        return cells.count <= MessageTable.maxColumns ? cells : []
    }
}

struct MessageTable: Sendable {
    static let maxCells = 4096
    static let maxColumns = 64
    enum Column: Equatable, Sendable { case leading, center, trailing }
    let columns: [Column]
    let rows: [[AttributedString]]
}

struct MessageTableView: View {
    let table: MessageTable

    var body: some View {
        ScrollView(.horizontal) {
            Grid(horizontalSpacing: 0, verticalSpacing: 0) {
                ForEach(table.rows.indices, id: \.self) { row in
                    GridRow {
                        ForEach(table.columns.indices, id: \.self) { column in
                            let alignment: Alignment = switch table.columns[column] {
                            case .leading: .leading
                            case .center: .center
                            case .trailing: .trailing
                            }
                            Text(table.rows[row][column])
                                .fontWeight(row == 0 ? .semibold : .regular)
                                .accessibilityAddTraits(row == 0 ? .isHeader : [])
                                .fixedSize(horizontal: false, vertical: true)
                                .frame(maxWidth: 320, maxHeight: .infinity, alignment: alignment)
                                .padding(.horizontal, 16).padding(.vertical, 12)
                                .background(Color.primary.opacity(row == 0 ? 0.05 : 0))
                                .border(Color.primary.opacity(0.12), width: 0.5)
                        }
                    }
                }
            }.font(.custom("DM Sans", size: 15)).textSelection(.enabled)
        }
    }
}
