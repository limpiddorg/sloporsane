import Foundation

struct SkillInput: Encodable, Sendable, Equatable {
    let name: String
    let input: String
}

struct ComposerCommand: Identifiable {
    let name: String
    let help: String
    var skill: WireValue?
    var id: String { name }
    var hint: String { skill?.string("argument-hint") ?? "" }
    var arguments: [String] {
        guard let skill else { return [] }
        let aliases = skill["arguments"]?.strings ?? []
        let descriptions: [String: WireValue]
        if case .object(let map) = skill["argument-descriptions"] { descriptions = map } else { descriptions = [:] }
        return (aliases + descriptions.keys.filter { !aliases.contains($0) }.sorted()).enumerated().map { index, name in
            "\(index + 1). \(name)" + (descriptions[name]?.text.map { ": " + $0 } ?? "")
        }
    }
}

struct ComposerCommands {
    static let native = [
        "btw": "Ask a side question with /btw message, or continue a side conversation with /btw btw-1 message.",
        "compact": "Summarize the conversation to free up context. The visible history is kept.",
        "connect": "Connect a model provider or update its credentials.",
        "daemon": "Choose a local or remote daemon and manage connections.",
        "mcps": "Manage MCP servers, connections and credentials.",
        "model": "Choose a model, reasoning level and context limit.",
        "new": "Start a new chat. Reopen this one later with /resume.",
        "permissions": "Review and manage permissions for tool actions.",
        "recap": "Get a summary of the conversation to pick up where you left off.",
        "redo": "Review an undone turn and its recorded edits before restoring them.",
        "resume": "Browse saved conversations and reopen a chat.",
        "subsessions": "Configure delegation and maximum subsession depth.",
        "undo": "Review the last turn and its recorded edits before undoing them.",
        "voice": "Dictate into your draft. Audio stays on this Mac.",
        "walkthrough": "Create, update or open a walkthrough of changes in the current repository.",
        "worktree": "Choose a folder, switch Git worktrees or create one from committed HEAD."
    ]
    let skills: [ComposerCommand]
    let diagnostics: [String]
    let available: Set<String>

    init(info: WireValue, available: Set<String> = []) {
        self.available = available
        var errors = info["skill_errors"]?.strings ?? []
        var names = Set<String>()
        skills = (info["skills"]?.items ?? []).compactMap { item in
            let name = item.string("name")
            guard !name.isEmpty, names.insert(name).inserted else { return nil }
            guard Self.native[name] == nil else {
                errors.append("/\(name) is reserved for a native command.")
                return nil
            }
            return ComposerCommand(name: name, help: item.string("description"), skill: item)
        }.sorted { $0.name < $1.name }
        diagnostics = errors
    }

    struct Completion {
        let range: NSRange
        let options: [ComposerCommand]
    }

    private static let slash = try? NSRegularExpression(pattern: #"(?<![\w./\\-])(?<!\w:)/[\w-]*(?![\w/\\-]|\.\w)"#)

    // Ink is display-only: a reference in prose is never a skill invocation.
    func highlights(_ text: String) -> [(range: NSRange, skill: Bool)] {
        guard text.contains("/"), let regex = Self.slash else { return [] }
        let string = text as NSString
        let names = Set(skills.map(\.name))
        return regex.matches(in: text, range: NSRange(location: 0, length: string.length)).compactMap { match in
            let name = String(string.substring(with: match.range).dropFirst())
            if names.contains(name) { return (match.range, true) }
            if available.contains(name), string.substring(to: match.range.location).allSatisfy(\.isWhitespace) {
                return (match.range, false)
            }
            return nil
        }
    }

    func completion(_ text: String, selection: NSRange) -> Completion? {
        guard selection.length == 0, selection.location > 0, selection.location <= text.utf16.count,
              let regex = Self.slash else { return nil }
        let string = text as NSString
        guard let token = regex.matches(in: text, range: NSRange(location: 0, length: string.length)).first(where: {
            $0.range.location < selection.location && NSMaxRange($0.range) >= selection.location
        })?.range else { return nil }
        let prefix = string.substring(with: NSRange(location: token.location + 1, length: selection.location - token.location - 1))
        let natives = available.sorted().compactMap { name in Self.native[name].map { ComposerCommand(name: name, help: $0) } }
        let matches = (skills + natives).filter { $0.name.hasPrefix(prefix) }
        return matches.isEmpty ? nil : Completion(range: token, options: matches)
    }

    enum Intent: Equatable { case local(String, String), message([SkillInput]) }

    func parse(_ text: String) throws -> Intent {
        var rest = text.drop(while: \.isWhitespace)
        var names: [String] = []
        while rest.first == "/" {
            let name = String(rest.dropFirst().prefix { !$0.isWhitespace })
            if names.isEmpty && Self.native[name] != nil {
                guard available.contains(name) else { throw ConnectionIssue("/\(name) is unavailable here.") }
                let argument = rest.dropFirst(name.count + 1).trimmingCharacters(in: .whitespacesAndNewlines)
                guard argument.isEmpty || name == "btw" else { throw ConnectionIssue("/\(name) does not take arguments.") }
                return .local(name, argument)
            }
            guard skills.contains(where: { $0.name == name }) else {
                if names.isEmpty { throw ConnectionIssue("Unknown command or unavailable skill. Choose literal text to send it as written.") }
                break
            }
            guard names.count < 6 else { throw ConnectionIssue("Invoke at most six skills together.") }
            names.append(name)
            rest = rest.dropFirst(name.count + 1).drop(while: \.isWhitespace)
        }
        return .message(names.map { SkillInput(name: $0, input: String(rest)) })
    }
}

struct AsideCommand {
    let branch: String
    let text: String

    init(_ input: String) throws {
        let body = input.drop(while: \.isWhitespace)
        let first = body.prefix { !$0.isWhitespace }
        guard !first.isEmpty else { throw ConnectionIssue("Enter a BTW message.") }
        if first.wholeMatch(of: /btw-[1-9][0-9]*/) != nil {
            let rest = body.dropFirst(first.count).drop(while: \.isWhitespace)
            guard !rest.isEmpty else { throw ConnectionIssue("Add a message after the BTW branch ID.") }
            branch = String(first)
            text = String(rest)
        } else {
            branch = ""
            text = input
        }
    }
}

struct DraftSuggestion {
    let range: NSRange
    let title: String
    let command: ComposerCommand?

    var insertion: String {
        if command != nil { return title + " " }
        return title.components(separatedBy: "\n").map { "> " + $0 }.joined(separator: "\n") + "\n"
    }

    static func choices(_ text: String, selection: NSRange, commands: ComposerCommands?, records: [HistoryRecord]) -> [Self] {
        guard selection.length == 0, selection.location > 0, selection.location <= text.utf16.count else { return [] }
        if text.contains("/"), let completion = commands?.completion(text, selection: selection) {
            var range = completion.range
            let end = NSMaxRange(range)
            if end < text.utf16.count, (text as NSString).character(at: end) == 32 { range.length += 1 }
            return completion.options.map { Self(range: range, title: "/" + $0.name, command: $0) }
        }
        guard text.contains(">"), let caret = Range(selection, in: text)?.lowerBound else { return [] }
        let start = text[..<caret].lastIndex(of: "\n").map { text.index(after: $0) } ?? text.startIndex
        let line = text[start..<caret]
        guard line.first == ">" else { return [] }
        let query = String(line.dropFirst().drop(while: \.isWhitespace))
        let range = NSRange(start..<caret, in: text)
        var quotes: [Self] = []
        for record in records.reversed() where record.role == "user" || record.role == "assistant" {
            let value = record.text
            guard !value.isEmpty, query.isEmpty || value.localizedCaseInsensitiveContains(query) else { continue }
            quotes.append(Self(range: range, title: value, command: nil))
            if quotes.count == 8 { break }
        }
        return quotes
    }
}

extension SessionReader {
    var composerCommands: ComposerCommands {
        var local: Set<String> = []
        if discussion && !turn.busy {
            local = ["connect", "daemon", "model", "mcps", "permissions", "subsessions", "worktree", "new", "resume", "voice"]
            if page != nil { local.insert("btw") }
            if canChangeHistory && !walkthroughs.busy { local.insert("walkthrough") }
            if page != nil && canChangeHistory {
                local.formUnion(["compact", "recap"])
                if lastTurn != nil { local.insert("undo") }
                if turn.info.bool("can_redo") { local.insert("redo") }
            }
        }
        return ComposerCommands(info: turn.info, available: local)
    }

    var lastTurn: String? {
        guard let page, !page.bounds.hasNewer else { return nil }
        return page.records.last { $0.role == "user" && !$0.id.hasPrefix("steer_") }?.id
    }
}
