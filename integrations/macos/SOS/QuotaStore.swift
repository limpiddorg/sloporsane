import Foundation
import Observation

enum QuotaPin: String, CaseIterable, Codable {
    case current = "Current", weekly = "Weekly", none = "None"
}

private func quotaDate(_ value: WireValue?) -> Date? {
    guard let seconds = value?.integer, (1...253_402_300_799).contains(seconds) else { return nil }
    return Date(timeIntervalSince1970: TimeInterval(seconds))
}

private func amount(_ value: WireValue?) -> String? {
    guard let text = value?.text, text.utf8.count <= 32,
          text.wholeMatch(of: /[0-9]+(\.[0-9]+)?/) != nil else { return nil }
    return text
}

struct QuotaWindow: Equatable {
    let remaining: Int
    let reset: Date?

    init?(_ value: WireValue?) {
        guard let value, let percent = value["remaining_percent"]?.integer, (0...100).contains(percent) else { return nil }
        remaining = percent
        reset = quotaDate(value["reset_at"])
    }
}

struct QuotaReading: Equatable {
    let account: String
    let measured: Date
    let current, weekly: QuotaWindow?
    let credits, spentUSD: String?
    let spendReset: Date?

    init?(_ value: WireValue?) {
        guard let value, value.string("provider") == "codex", let date = quotaDate(value["measured_at"]),
              let tag = value["account"]?.text, !tag.isEmpty, tag.utf8.count <= 64 else { return nil }
        account = tag
        measured = date
        current = QuotaWindow(value["current"])
        weekly = QuotaWindow(value["weekly"])
        credits = amount(value["credits"])
        let spend = value["spend"]
        spentUSD = spend?.string("currency") == "USD" ? amount(spend?["amount"]) : nil
        spendReset = quotaDate(spend?["reset_at"])
    }

    subscript(_ pin: QuotaPin) -> QuotaWindow? {
        switch pin {
        case .current: current
        case .weekly: weekly
        case .none: nil
        }
    }

    // Two missed minute refreshes or the end of the actual window, whichever comes first.
    func expiry(_ reset: Date?) -> Date { min(reset ?? .distantFuture, measured.addingTimeInterval(120)) }

    func fresh(at time: Date, reset: Date? = nil) -> Bool {
        measured <= time && time < expiry(reset)
    }
}

@MainActor @Observable
final class QuotaStore {
    private struct Preferences: Codable {
        var pin: QuotaPin = .current
        var threshold = 10
    }

    private(set) var reading: QuotaReading?
    private(set) var percent: Int?
    private(set) var lowAlert: String?
    var pin: QuotaPin { didSet { savePreferences() } }
    var threshold: Int { didSet { savePreferences() } }

    private let defaults: UserDefaults
    private let clock: () -> Date
    private var expiry: Task<Void, Never>?
    private var alerted: [String: Date] = [:]

    init(defaults: UserDefaults = .standard, clock: @escaping () -> Date = Date.init) {
        self.defaults = defaults
        self.clock = clock
        let data = defaults.data(forKey: "quotaPreferences") ?? Data()
        let stored = (try? JSONDecoder().decode(Preferences.self, from: data)) ?? Preferences()
        pin = stored.pin
        threshold = min(99, max(0, stored.threshold))
    }

    private func savePreferences() {
        let settings = Preferences(pin: pin, threshold: threshold)
        defaults.set(try? JSONEncoder().encode(settings), forKey: "quotaPreferences")
        update()
    }

    func reset() {
        reading = nil
        update()
    }

    func receive(_ event: WireValue) {
        guard let info = event["info"] else { return }
        guard let next = QuotaReading(info["quota"]) else { reset(); return }
        let previous = reading
        if let previous, previous.account == next.account, previous.measured > next.measured { return }
        reading = next
        update(previous: previous)
    }

    private func update(previous: QuotaReading? = nil) {
        expiry?.cancel()
        let now = clock()
        guard let reading, let window = reading[pin], reading.fresh(at: now, reset: window.reset) else {
            percent = nil
            lowAlert = nil
            return
        }
        percent = window.remaining
        let id = "codex:\(reading.account):\(pin.rawValue):\(Int(window.reset?.timeIntervalSince1970 ?? 0)):\(threshold)"
        alerted = alerted.filter { $0.value > now }
        if lowAlert != id || window.remaining > threshold { lowAlert = nil }
        if window.remaining <= threshold, alerted[id] == nil,
           let previous, previous.account == reading.account, let before = previous[pin],
           before.reset == window.reset, previous.fresh(at: now, reset: before.reset), before.remaining > threshold {
            alerted[id] = window.reset ?? .distantFuture
            lowAlert = id
        }
        // Invalidate the status item even when no window or popover is visible. No provider polling.
        let delay = reading.expiry(window.reset).timeIntervalSince(now)
        expiry = Task { [weak self] in
            do { try await Task.sleep(for: .seconds(delay)) } catch { return }
            guard !Task.isCancelled else { return }
            self?.percent = nil
            self?.lowAlert = nil
        }
    }
}
