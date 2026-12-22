import SwiftUI

struct SaneActivity: View {
    let item: WireValue
    let activeSince: ContinuousClock.Instant?
    private var records: [WireValue] { item["activity"]?.items ?? [] }

    // Keep prose and checkpoints in their original position between tool groups.
    // Message IDs may repeat across items.
    static func sections(_ records: [WireValue]) -> [Range<Int>] {
        var result: [Range<Int>] = []
        var start = 0
        var i = 0
        while i < records.count {
            guard isCheckpoint(records[i]) || hasText(records[i]) else { i += 1; continue }
            if i > start { result.append(start..<i) }
            let checkpoint = i
            i += 1
            if isCheckpoint(records[checkpoint]), records[checkpoint].saneMessageText.hasPrefix("started"),
               i < records.count, isCheckpoint(records[i]) { i += 1 }
            result.append(checkpoint..<i)
            start = i
        }
        if start < records.count { result.append(start..<records.count) }
        return result
    }

    private static func isCheckpoint(_ record: WireValue) -> Bool {
        record["compaction"] != nil || record.string("id").hasPrefix("compaction-status-")
    }

    private static func hasText(_ record: WireValue) -> Bool {
        record["content"]?.items.contains { part in
            part.string("type") == "text" && !part.string("text").trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        } == true
    }

    static func throughput(_ records: ArraySlice<WireValue>) -> String? {
        var tokens = 0.0, duration = 0.0
        for record in records {
            guard let call = record["model_call"], let count = call["output_tokens"]?.integer, count >= 0,
                  let elapsed = call["duration_ms"]?.integer, elapsed > 0 else { continue }
            tokens += Double(count)
            duration += Double(elapsed)
        }
        return duration > 0 ? String(format: "%.1f tok/s", tokens * 1_000 / duration) : nil
    }

    var body: some View {
        let groups = Self.sections(records)
        ForEach(groups, id: \.lowerBound) { group in
            let record = records[group.upperBound - 1]
            let active = activeSince != nil && group.upperBound == records.count
            if Self.isCheckpoint(record) {
                DisclosureGroup {
                    Text(verbatim: record.saneMessageText).textSelection(.enabled)
                } label: {
                    HStack {
                        Text("Compaction").foregroundStyle(Color.slop)
                        if active && record.saneMessageText.hasPrefix("started") { timer }
                    }
                }
            } else {
                let message = Self.hasText(record)
                if message { SaneDocument(text: record.saneMessageText) }
                if !message || record["content"]?.items.contains(where: { $0.string("type") != "text" }) == true {
                    DisclosureGroup {
                        LazyVStack(alignment: .leading, spacing: 8) {
                            ForEach(group, id: \.self) { i in
                                let parts = records[i]["content"]?.items ?? []
                                // Part indices restart at zero for each message.
                                VStack(alignment: .leading, spacing: 8) {
                                    ForEach(parts.indices, id: \.self) { part in evidence(parts[part]) }
                                }
                            }
                        }.padding(.vertical, 8)
                    } label: {
                        HStack(spacing: 8) {
                            Text("Activity · \(group.count)").foregroundStyle(.secondary)
                            if let rate = Self.throughput(records[group]) {
                                Text(rate).font(.caption).monospacedDigit().foregroundStyle(.secondary)
                            }
                            if active { timer }
                        }.frame(minHeight: 28)
                    }
                } else if active {
                    HStack { Text("Activity").foregroundStyle(.secondary); timer }
                }
            }
        }
        if activeSince != nil && (records.isEmpty || records.last?["compaction"] != nil) {
            HStack { Text("Activity").foregroundStyle(.secondary); timer }
        }
    }

    @ViewBuilder private var timer: some View {
        if let activeSince {
            ProgressView().controlSize(.small)
            TimelineView(.periodic(from: .now, by: 1)) { _ in
                Text("\(max(0, activeSince.duration(to: .now).components.seconds))s").monospacedDigit()
            }
        }
    }

    @ViewBuilder private func evidence(_ part: WireValue) -> some View {
        switch part.string("type") {
        case "reasoning":
            DisclosureGroup("Reasoning") { Text(verbatim: part.string("text")).textSelection(.enabled) }
        case "tool_call":
            let args = part["arguments"]
            let detail = args?["mainCommand"]?.text ?? args?["pattern"]?.text ?? args?["filePath"]?.text ?? args?["status"]?.text
            DisclosureGroup([part["toolName"]?.text, detail].compactMap { $0 }.joined(separator: " · ")) {
                if let args, let data = try? JSONEncoder().encode(args) {
                    Text(verbatim: String(decoding: data, as: UTF8.self)).font(.body.monospaced()).textSelection(.enabled)
                }
            }
        case "tool_result":
            DisclosureGroup(part.bool("isError") ? "Failed" : "Tool result") {
                Text(verbatim: part.string("output")).font(.body.monospaced()).textSelection(.enabled)
            }
        default: EmptyView()
        }
    }
}
