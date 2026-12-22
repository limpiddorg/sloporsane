import Foundation

// Keep heterogeneous decision, queue and implementation payloads intact in memory.
// Never treat a received tool payload as an instruction or reopen a checkout file.
enum WireValue: Codable, Sendable {
    case object([String: WireValue]), array([WireValue]), string(String), integer(Int64), number(Double), boolean(Bool), null

    init(from decoder: Decoder) throws {
        let value = try decoder.singleValueContainer()
        if value.decodeNil() { self = .null }
        else if let text = try? value.decode(String.self) { self = .string(text) }
        else if let flag = try? value.decode(Bool.self) { self = .boolean(flag) }
        else if let integer = try? value.decode(Int64.self) { self = .integer(integer) }
        else if let number = try? value.decode(Double.self) { self = .number(number) }
        else if let array = try? value.decode([WireValue].self) { self = .array(array) }
        else { self = .object(try value.decode([String: WireValue].self)) }
    }

    func encode(to encoder: Encoder) throws {
        var value = encoder.singleValueContainer()
        switch self {
        case .object(let object): try value.encode(object)
        case .array(let array): try value.encode(array)
        case .string(let text): try value.encode(text)
        case .integer(let integer): try value.encode(integer)
        case .number(let number): try value.encode(number)
        case .boolean(let flag): try value.encode(flag)
        case .null: try value.encodeNil()
        }
    }

    subscript(_ key: String) -> WireValue? {
        if case .object(let fields) = self, let value = fields[key] {
            if case .null = value { return nil }
            return value
        }
        return nil
    }
    var text: String? { if case .string(let text) = self { return text }; return nil }
    var flag: Bool { if case .boolean(let flag) = self { return flag }; return false }
    var integer: Int? { if case .integer(let number) = self { return Int(exactly: number) }; return nil }
    var items: [WireValue] { if case .array(let array) = self { return array }; return [] }
    var strings: [String] { items.compactMap(\.text) }
    func string(_ key: String) -> String { self[key]?.text ?? "" }
    func bool(_ key: String) -> Bool { self[key]?.flag == true }
}

struct ActivityItem: Decodable, Identifiable, Sendable {
    let activityIndex: Int
    let kind: String
    let toolName: String?
    let arguments: WireValue?
    let result: WireValue?
    let text: String?
    let user_skill: String?
    let skill_script: String?
    let skill_script_path: String?
    var formattedArguments: String?
    var id: Int { activityIndex }
    var refusal: WireValue? {
        result?["metadata"]?["permissions"]?.items.last { $0.string("decision") == "ai_refused" }
    }
    var refusalID: String? {
        guard refusal != nil, let id = result?["metadata"]?["refused_message_id"]?.text, !id.isEmpty else { return nil }
        return id
    }
    // The daemon authorizes the saved action, not the call displayed in History.
    var approvalTarget: WireValue? {
        guard refusalID != nil, let action = result?["metadata"]?["refused_action"],
              !action.string("tool").isEmpty, case .object = action["arguments"],
              action["working_directory"]?.text != nil, action["workspace"]?.text != nil else { return nil }
        return action
    }
    var refusalLabel: String {
        let score: Double
        switch refusal?["confidence"] {
        case .number(let value): score = value
        case .integer(let value): score = Double(value)
        default: score = -1
        }
        let percent = (0...1).contains(score) ? String(format: "%.12g%%", score * 100) : "unavailable"
        return "\(toolName ?? "Tool") • Confidence \(percent)"
    }
    var status: String {
        guard let result else { return "Pending" }
        let metadata = result["metadata"]
        if metadata?["background_job"]?.text?.isEmpty == false { return "Backgrounded" }
        if metadata?.bool("cancelled") == true { return metadata?.bool("started") == true ? "Cancelled" : "Not run" }
        if metadata?.bool("timedOut") == true { return "Timed out" }
        if let code = metadata?["exit"]?.integer { return "Exit \(code)" }
        return result.bool("isError") ? "Failed" : "Completed"
    }
    var title: String {
        if let name = user_skill { return "skill · \(name) · Triggered by user command" }
        if let skill = skill_script { return ["\(skill) script", skill_script_path].compactMap { $0 }.joined(separator: " · ") }
        let name = toolName ?? (kind == "reasoning" ? "Reasoning" : kind)
        let label = arguments?["mainCommand"] ?? arguments?["pattern"] ?? arguments?["filePath"]
        let files = arguments?["filePaths"]?.strings.joined(separator: ", ")
        return [name, label?.text ?? files].compactMap { $0 }.filter { !$0.isEmpty }.joined(separator: " · ")
    }
}

struct HistoryRecord: Decodable, Sendable {
    struct Part: Decodable, Sendable {
        let type: String
        let text: String?
        let toolName: String?
        let callId: String?
        let arguments: WireValue?
        let output: String?
        let isError: Bool?
    }
    let id: String
    let role: String
    let content: [Part]
    let textPart: Int?
    let count: Int?
    let kinds: [String]?
    let turn_outcome: WireValue?
    let implementation_plan: WireValue?
    let compaction: WireValue?
    let metadata: WireValue?
    let model_call: WireValue?
    let duration_ms: Int?
    let subsessions: WireValue?
    let recap: Bool?
    let images: [WireValue]?
    var activities: [ActivityItem]?
    var legacyPart: Int?
    var blocks: [MessageBlock] = []
    private enum CodingKeys: String, CodingKey {
        case id, role, content, textPart, count, kinds, turn_outcome, compaction, metadata, activities
        case subsessions, recap, images, implementation_plan, model_call, duration_ms
    }
    var identity: String { "\(id):\(textPart ?? legacyPart ?? 0)" }
    var showsActivity: Bool { role == "activity" && (count != 0 || activities?.isEmpty == false) }
    var footer: String {
        [metadata?["model"]?.text, metadata?["reasoning"]?.text, statistics]
            .compactMap { $0 }.filter { !$0.isEmpty }.joined(separator: " · ")
    }
    var statistics: String {
        var parts: [String] = []
        if let duration = duration_ms ?? metadata?["duration_ms"]?.integer, duration >= 0 {
            let seconds = duration / 1000
            parts.append(seconds < 60 ? "\(seconds)s" : "\(seconds / 60)m \(seconds % 60)s")
        }
        if let tokens = model_call?["output_tokens"]?.integer, tokens >= 0,
           let elapsed = model_call?["duration_ms"]?.integer, elapsed > 0 {
            parts.append(String(format: "%.1f tok/s", Double(tokens) * 1000 / Double(elapsed)))
        }
        return parts.joined(separator: " · ")
    }
    var text: String { content.filter { $0.type == "text" }.compactMap(\.text).joined(separator: "\n") }
}

struct HistoryBounds: Decodable, Sendable {
    let first: String
    let last: String
    let hasOlder: Bool
    let hasNewer: Bool
    let start: Int?
    let end: Int?
    let total: Int?
}

struct HistoryFrame: Decodable, Sendable {
    let type: String
    let requestId: String
    let sessionId: String
    let session: SessionSummary?
    let purpose: String?
    let groupId: String?
    let activityIndex: Int?
    let messageCount: Int?
    let page: HistoryBounds?
    let messageIndex: Int?
    let partIndex: Int?
    let last: Bool?
    let data: String?
    let live: WireValue?
    let info: WireValue?
    let navigationWarning: String?
}

struct HistoryPage: Sendable {
    var session: SessionSummary
    var bounds: HistoryBounds
    var records: [HistoryRecord]
    let live: WireValue?
    let info: WireValue?
    var restored: HistoryRecord?
    var warning: String?

    mutating func retainActivities(from previous: HistoryPage) {
        guard session.id == previous.session.id else { return }
        let prior = Dictionary(uniqueKeysWithValues: previous.records.map { ($0.identity, $0) })
        for i in records.indices where records[i].role == "activity" && records[i].activities == nil {
            guard let old = prior[records[i].identity], old.count == records[i].count else { continue }
            records[i].activities = old.activities
        }
    }
}

struct HistoryTransfer {
    let request: SessionRequest
    private var header: HistoryFrame?
    private var records: [HistoryRecord] = []
    private var identities = Set<String>()
    private var legacyParts: [String: Int] = [:]
    private var bytes = Data()
    private var part = 0
    private var received = 0
    private static let invalid = ConnectionIssue("Incomplete or mismatched history. Reconnect to restore the conversation.")

    init(_ request: SessionRequest) { self.request = request }

    private func matches(_ session: SessionSummary) -> Bool {
        guard let parent = request.sessionId, !parent.isEmpty else { return false }
        let child = session.id != parent && session.discussion_id == parent
        switch request.type {
        case "session.fork": return session.id != parent
        case "session.attach": return session.id == parent || child
        case "implementation.open": return child
        case "implementation.view":
            if let branch = request.branchId, !branch.isEmpty { return child && session.id == branch }
            return session.id == parent && (session.discussion_id ?? "").isEmpty
        case "implementation.close": return session.id == parent && (session.discussion_id ?? "").isEmpty
        default: return session.id == parent
        }
    }

    mutating func receive(_ data: Data) throws -> HistoryPage? {
        let event = try JSONDecoder().decode(HistoryFrame.self, from: data)
        guard event.requestId == request.requestId, !event.sessionId.isEmpty,
              data.count < (event.type == "session.attached" && event.live != nil ? JSONLines.limit : 256 * 1024)
        else { throw Self.invalid }
        if event.type == "session.attach_started" {
            let purpose: String = switch request.type {
            case "session.activities": "activities"
            case "session.activity_detail": "activity-detail"
            case "session.subsession": "subsession"
            case "session.undo", "session.redo": "navigation"
            default: "page"
            }
            guard header == nil, let session = event.session, session.id == event.sessionId, matches(session),
                  (event.purpose ?? "page") == purpose, (event.groupId ?? "") == (request.groupId ?? ""),
                  event.activityIndex == request.activityIndex, let count = event.messageCount, (0...4096).contains(count),
                  let page = event.page, !purpose.hasPrefix("activit") || count == 1 else { throw Self.invalid }
            if purpose == "page" || request.navigation, let start = page.start, let end = page.end, let total = page.total {
                guard start >= 0, end >= start, end <= total, end - start == count - (request.navigation ? 1 : 0) else { throw Self.invalid }
            }
            header = event
            return nil
        }
        guard let header, event.sessionId == header.sessionId, let session = header.session,
              let page = header.page, let count = header.messageCount else { throw Self.invalid }
        switch event.type {
        case "session.history_chunk":
            guard records.count < count, event.messageIndex == records.count, event.partIndex == part,
                  let fragment = event.data, !fragment.isEmpty, let last = event.last,
                  part < 4096, bytes.count + fragment.utf8.count <= JSONLines.limit,
                  received + fragment.utf8.count <= 48 * 1024 * 1024 else { throw Self.invalid }
            bytes.append(contentsOf: fragment.utf8)
            received += fragment.utf8.count
            part += 1
            if last {
                var record = try JSONDecoder().decode(HistoryRecord.self, from: bytes)
                guard !record.id.isEmpty, (record.textPart ?? 0) >= 0 else { throw Self.invalid }
                if record.textPart == nil && record.role == "assistant" {
                    record.legacyPart = legacyParts[record.id, default: 0]
                    legacyParts[record.id, default: 0] += 1
                }
                if request.navigation && records.isEmpty {
                    guard record.role == "user" else { throw Self.invalid }
                } else if request.type != "session.subsession" {
                    guard identities.insert(record.identity).inserted else { throw Self.invalid }
                }
                if let group = request.groupId, request.type != "session.subsession" {
                    guard record.id == group, record.role == "activity", let rows = record.activities else { throw Self.invalid }
                    if let index = request.activityIndex {
                        guard rows.count == 1, rows.first?.activityIndex == index else { throw Self.invalid }
                    }
                }
                if request.activityIndex == nil, let rows = record.activities {
                    guard rows.enumerated().allSatisfy({ $0.offset == $0.element.activityIndex }) else { throw Self.invalid }
                }
                if record.role == "assistant" { record.blocks = MessageBlock.parse(record.text) }
                if request.activityIndex != nil, let detail = record.activities?.first,
                   let arguments = detail.approvalTarget?["arguments"] ?? detail.arguments {
                    let encoder = JSONEncoder()
                    encoder.outputFormatting = [.prettyPrinted, .sortedKeys, .withoutEscapingSlashes]
                    record.activities?[0].formattedArguments = String(decoding: try encoder.encode(arguments), as: UTF8.self)
                }
                records.append(record)
                bytes.removeAll(keepingCapacity: false)
                part = 0
            }
            return nil
        case "session.attached":
            guard event.messageCount == count, records.count == count, part == 0 else { throw Self.invalid }
            guard !request.navigation || !records.isEmpty else { throw Self.invalid }
            let draft = request.navigation ? records.removeFirst() : nil
            return HistoryPage(session: session, bounds: page, records: records, live: event.live, info: event.info,
                               restored: draft, warning: event.navigationWarning)
        default: throw Self.invalid
        }
    }
}

// One read-only transfer per integration. A superseded reader drops this entire
// decoder, so fragments from two selections can never share staging buffers.
actor HistoryDecoder {
    private var transfer: HistoryTransfer?

    func begin(_ request: SessionRequest) throws {
        guard transfer == nil else { throw ConnectionIssue.invalidFrame }
        transfer = HistoryTransfer(request)
    }

    func receive(_ data: Data) throws -> HistoryPage? {
        guard transfer != nil else { throw ConnectionIssue.invalidFrame }
        let frame = macPerformance.beginInterval("History frame", id: macPerformance.makeSignpostID())
        defer { macPerformance.endInterval("History frame", frame) }
        do {
            let page = try transfer?.receive(data)
            if page != nil { transfer = nil }
            return page
        } catch {
            transfer = nil
            throw error
        }
    }

    func reject(_ id: String) { if transfer?.request.requestId == id { transfer = nil } }
}
