// Ephemeral rendering only. Never merge partial text into HistoryPage or a draft.
struct ProvisionalOutput {
    struct Part: Hashable, Comparable {
        let output: Int
        let content: Int

        static func < (lhs: Self, rhs: Self) -> Bool {
            (lhs.output, lhs.content) < (rhs.output, rhs.content)
        }
    }

    private(set) var parts: [Part: String] = [:]
    private(set) var attempt = 0
    private(set) var bytes = 0
    private var next = 0
    private var retired = 0

    mutating func discard(through finished: Int? = nil) {
        retired = max(retired, attempt, finished ?? 0)
        bytes = 0
        parts.removeAll()
    }

    mutating func append(_ event: WireValue) {
        guard let generation = event["attempt"]?.integer, generation > retired, generation >= attempt,
              let sequence = event["sequence"]?.integer, sequence >= 0 else { return }
        if generation != attempt {
            discard()
            attempt = generation
            next = 0
        }
        guard sequence >= next else { return }
        // A newly attached reader may see only a suffix. Wait for the complete record.
        guard sequence == next, let batch = event["parts"]?.items, (1...64).contains(batch.count) else {
            discard(); return
        }
        for item in batch {
            guard let output = item["outputIndex"]?.integer, output >= 0,
                  let content = item["contentIndex"]?.integer, content >= 0,
                  let delta = item["delta"]?.text, !delta.isEmpty,
                  delta.utf8.count <= 256 * 1024 - bytes else { discard(); return }
            let key = Part(output: output, content: content)
            guard parts.count < 64 || parts[key] != nil else { discard(); return }
            parts[key, default: ""].append(delta)
            bytes += delta.utf8.count
        }
        next += 1
    }
}
