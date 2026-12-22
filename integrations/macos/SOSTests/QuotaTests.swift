import Foundation
import Testing
@testable import SOS

private func quotaEvent(_ percent: Int64?, weekly: Int64? = nil, measured: Int64 = 10_000,
                        reset: Int64 = 10_060, account: String = "100") -> WireValue {
    var quota: [String: WireValue] = ["provider": .string("codex"), "account": .string(account),
                                      "measured_at": .integer(measured)]
    if let percent {
        quota["current"] = .object(["remaining_percent": .integer(percent), "reset_at": .integer(reset)])
    }
    if let weekly {
        quota["weekly"] = .object(["remaining_percent": .integer(weekly), "seconds": .integer(604800), "reset_at": .integer(20_000)])
    }
    return .object(["type": .string("session.updated"), "info": .object([
        "quota": .object(quota), "context_limit": .integer(32768), "codex_remaining_percent": .null
    ])])
}

@MainActor @Test func quotaIsNotContextAndMissingDoesNotMeanZero() throws {
    let store = QuotaStore(defaults: MemoryDefaults()) { Date(timeIntervalSince1970: 10_000) }
    store.receive(.object(["info": .object(["context_limit": .integer(32768), "codex_remaining_percent": .integer(0)])]))
    #expect(store.reading == nil && store.percent == nil)
    store.receive(quotaEvent(0))
    #expect(store.percent == 0 && store.lowAlert == nil)
    #expect(store.reading?.weekly == nil)
    store.pin = .weekly
    #expect(store.percent == nil)
    store.receive(quotaEvent(25, weekly: 0))
    #expect(store.percent == 0)
    store.receive(quotaEvent(25, weekly: 101))
    #expect(store.percent == nil)
    store.receive(.object(["info": .object(["quota": .null])]))
    #expect(store.reading == nil && store.lowAlert == nil)
    let raw = #"{"provider":"codex","account":"101","measured_at":10000,"credits":"0","spend":{"amount":"0.001","currency":"USD"}}"#
    let amounts = QuotaReading(try JSONDecoder().decode(WireValue.self, from: Data(raw.utf8)))
    #expect(amounts?.credits == "0" && amounts?.spentUSD == "0.001")
}

@MainActor @Test func quotaOnlyAlertsOncePerFreshCrossingAndResetWindow() throws {
    var time: TimeInterval = 10_000
    let store = QuotaStore(defaults: MemoryDefaults()) { Date(timeIntervalSince1970: time) }
    store.receive(quotaEvent(11))
    store.receive(quotaEvent(10))
    let first = try #require(store.lowAlert)
    store.receive(quotaEvent(0))
    #expect(store.lowAlert == first)
    store.receive(quotaEvent(12))
    store.receive(quotaEvent(9))
    #expect(store.lowAlert == nil)
    time = 10_060
    store.receive(quotaEvent(0))
    #expect(store.reading?.current?.remaining == 0 && store.percent == nil && store.lowAlert == nil)
    store.receive(quotaEvent(80, measured: 10_060, reset: 10_120))
    store.receive(quotaEvent(8, measured: 10_060, reset: 10_120))
    let second = try #require(store.lowAlert)
    #expect(second != first && store.percent == 8)
    store.receive(quotaEvent(90, measured: 10_060, reset: 10_120))
    store.receive(quotaEvent(0, measured: 10_060, reset: 10_120, account: "200"))
    #expect(store.lowAlert == nil)
    time = 10_200
    store.receive(quotaEvent(0, weekly: 0, measured: 10_060, reset: 11_000, account: "200"))
    #expect(store.percent == nil && store.lowAlert == nil)
    #expect(store.reading?.fresh(at: Date(timeIntervalSince1970: time)) == false)
}

@MainActor @Test func quotaPinAndAlertAreSharedButMeasurementsAreNeverRestored() throws {
    let defaults = MemoryDefaults()
    let store = QuotaStore(defaults: defaults) { Date(timeIntervalSince1970: 10_000) }
    let popover = UsageView(store: store)
    let main = UsageView(store: store)
    popover.store.pin = .weekly
    main.store.threshold = 20
    store.receive(quotaEvent(0, weekly: 21))
    store.receive(quotaEvent(70, weekly: 20))
    #expect(popover.store.percent == 20 && main.store.percent == 20)
    let alert = try #require(popover.store.lowAlert)
    #expect(main.store.lowAlert == alert)
    store.reset()
    #expect(main.store.percent == nil && popover.store.lowAlert == nil)
    let restored = QuotaStore(defaults: defaults)
    #expect(restored.pin == .weekly && restored.threshold == 20)
    #expect(restored.reading == nil && restored.lowAlert == nil)
}
