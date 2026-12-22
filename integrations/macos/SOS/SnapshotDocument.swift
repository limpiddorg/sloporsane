import Foundation

struct SnapshotDocument: Sendable {
    struct Line: Sendable {
        let text: Substring
        let sign: Character
        let number: Int
        let hunk: Int
    }

    let lines: [Line]
    let positions: [Int]
    let patch: [Substring]
    let headers: [Int]

    static func prepare(_ file: SnapshotFile) async throws -> Self {
        let reconstruction = macPerformance.beginInterval("Snapshot reconstruction", id: macPerformance.makeSignpostID())
        defer { macPerformance.endInterval("Snapshot reconstruction", reconstruction) }
        let patch = try split(file.patch)
        let headers = patch.indices.filter { patch[$0].hasPrefix("@@ ") }
        if !headers.isEmpty, let full = try reconstruct(file, patch: patch, headers: headers) { return full }
        // Metadata and binary changes have no text hunk. Never guess missing context.
        return Self(lines: [], positions: [], patch: patch, headers: headers)
    }

    private static func split(_ text: String) throws -> [Substring] {
        // Bound row metadata too: a file consisting solely of newlines can otherwise
        // expand a small wire response into several gigabytes of line objects.
        let limit = 1_000_000
        var rows = text.split(maxSplits: limit, omittingEmptySubsequences: false) { $0 == "\n" || $0 == "\r\n" }
        if rows.last?.isEmpty == true { rows.removeLast() }
        guard rows.count <= limit else { throw ConnectionIssue("Saved file exceeds the one million line display limit.") }
        try Task.checkCancellation()
        return rows
    }

    private static func extent(_ value: Substring, limit: Int) -> Range<Int>? {
        let pair = value.dropFirst().split(separator: ",", omittingEmptySubsequences: false)
        guard (1...2).contains(pair.count), let first = Int(pair[0]), first >= 0,
              let count = pair.count == 2 ? Int(pair[1]) : 1, count >= 0 else { return nil }
        let start = count == 0 ? first : first - 1
        guard (0...limit).contains(start), count <= limit - start else { return nil }
        return start..<(start + count)
    }

    private static func reconstruct(_ file: SnapshotFile, patch: [Substring], headers: [Int]) throws -> Self? {
        let before = try split(file.before), after = try split(file.after)
        var lines: [Line] = [], positions: [Int] = []
        var old = 0, new = 0
        func context(to end: Int) -> Bool {
            while new < end {
                guard old < before.count, before[old].utf8.elementsEqual(after[new].utf8) else { return false }
                lines.append(Line(text: after[new], sign: " ", number: new + 1, hunk: -1))
                new += 1
                old += 1
            }
            return true
        }
        for (hunk, index) in headers.enumerated() {
            try Task.checkCancellation()
            let fields = patch[index].split(separator: " ")
            guard fields.count >= 4, fields[1].first == "-", fields[2].first == "+", fields[3] == "@@",
                  let deleted = extent(fields[1], limit: before.count), let added = extent(fields[2], limit: after.count),
                  new <= added.lowerBound, context(to: added.lowerBound), old == deleted.lowerBound else { return nil }
            positions.append(lines.count)
            let end = hunk + 1 < headers.count ? headers[hunk + 1] : patch.count
            for row in patch[(index + 1)..<end] {
                guard let sign = row.first, sign == " " || sign == "-" || sign == "+" else { continue }
                let content = row.dropFirst()
                if sign != "+" {
                    guard deleted.contains(old), before[old].utf8.elementsEqual(content.utf8) else { return nil }
                    old += 1
                }
                if sign != "-" {
                    guard added.contains(new), after[new].utf8.elementsEqual(content.utf8) else { return nil }
                    new += 1
                }
                lines.append(Line(text: content, sign: sign, number: sign == "-" ? old : new, hunk: hunk))
            }
            guard old == deleted.upperBound, new == added.upperBound else { return nil }
        }
        guard context(to: after.count), old == before.count else { return nil }
        return Self(lines: lines, positions: positions, patch: patch, headers: headers)
    }

    struct Token: Sendable {
        enum Kind: Sendable { case comment, literal, keyword }
        let kind: Kind
        let range: NSRange
    }

    // Walk both versions independently, including unchanged context outside every
    // hunk. Deleting a block-comment opener must not recolor the resulting file.
    func highlights(path: String) async throws -> [Int: [Token]] {
        let highlighting = macPerformance.beginInterval("Snapshot highlighting", id: macPerformance.makeSignpostID())
        defer { macPerformance.endInterval("Snapshot highlighting", highlighting) }
        let hash = ["py", "rb", "sh", "yml", "yaml", "toml"].contains(String(path.split(separator: ".").last ?? ""))
        let comment = hash ? "#.*" : #"//.*|/\*"#
        let literals = #""(?:[^"\\]++|\\.)*"|'(?:[^'\\]++|\\.)*'|\b[0-9]+\b"#
        let keywords = #"\b(?:as|async|await|break|case|catch|class|const|continue|def|else|enum|export|false|for|func|function|guard|if|import|in|let|nil|null|private|public|return|static|struct|switch|throw|throws|true|try|var|void|while)\b"#
        let pattern = try NSRegularExpression(pattern: "(\(comment))|(\(literals))|\(keywords)")
        var output: [Int: [Token]] = [:], oldBlock = false, newBlock = false, budget = 300_000
        func scan(_ line: String, block: inout Bool) -> [Token] {
            var tokens: [Token] = [], offset = 0
            let source = line as NSString
            while offset < source.length && budget > 0 {
                let range = NSRange(location: offset, length: source.length - offset)
                if block {
                    let close = source.range(of: "*/", options: [], range: range)
                    block = close.location == NSNotFound
                    let end = block ? source.length : NSMaxRange(close)
                    tokens.append(Token(kind: .comment, range: NSRange(location: offset, length: end - offset)))
                    offset = end
                } else if let match = pattern.firstMatch(in: line, range: range) {
                    if match.range(at: 1).location != NSNotFound, source.substring(with: match.range) == "/*" {
                        block = true
                        offset = match.range.location
                        continue
                    }
                    let kind: Token.Kind = match.range(at: 1).location != NSNotFound ? .comment :
                        match.range(at: 2).location != NSNotFound ? .literal : .keyword
                    tokens.append(Token(kind: kind, range: match.range))
                    offset = NSMaxRange(match.range)
                } else { break }
                budget -= 1
            }
            return tokens
        }
        for (index, line) in lines.enumerated() {
            try Task.checkCancellation()
            if budget <= 0 { break }
            let text = String(line.text)
            let tokens: [Token]
            if line.sign == "-" { tokens = scan(text, block: &oldBlock) }
            else {
                let shared = oldBlock == newBlock
                if line.sign == " " && !shared { _ = scan(text, block: &oldBlock) }
                tokens = scan(text, block: &newBlock)
                if line.sign == " " && shared { oldBlock = newBlock }
            }
            if !tokens.isEmpty { output[index] = tokens }
        }
        return output
    }
}
