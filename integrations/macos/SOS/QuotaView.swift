import SwiftUI

struct UsageView: View {
    @Bindable var store: QuotaStore
    var showSettings = false

    var body: some View {
        Section("Usage & Limits") {
            if let reading = store.reading {
                Text("Codex · Updated \(reading.measured.formatted(date: .abbreviated, time: .shortened))")
                    .font(.caption).foregroundStyle(.secondary)
                let deadlines = [reading.current?.reset, reading.weekly?.reset, reading.spendReset, nil]
                    .map { reading.expiry($0) }
                TimelineView(.explicit(([Date.now] + deadlines).sorted())) { tick in
                    VStack(alignment: .leading, spacing: 12) {
                        window(.current, reading, at: tick.date)
                        window(.weekly, reading, at: tick.date)
                        if let credits = reading.credits {
                            LabeledContent("Credits", value: reading.fresh(at: tick.date) ? credits : "Stale · \(credits)")
                        }
                        if let spend = reading.spentUSD {
                            let fresh = reading.fresh(at: tick.date, reset: reading.spendReset)
                            LabeledContent("Monthly spend", value: fresh ? "USD \(spend)" : "Stale · USD \(spend)")
                            if fresh, let reset = reading.spendReset { countdown(to: reset, from: tick.date) }
                        }
                    }
                }
            } else {
                Text("No Codex usage reported by the daemon.").foregroundStyle(.secondary)
            }
            if !showSettings {
                DisclosureGroup("Quota Settings") { settings }
            }
        }
        if showSettings { Section("Quota Settings") { settings } }
    }

    @ViewBuilder private var settings: some View {
        Picker("Pinned window", selection: $store.pin) {
            ForEach(QuotaPin.allCases, id: \.self) { pin in
                Text(pin == .none ? "None" : "Codex · \(pin.rawValue)").tag(pin)
            }
        }.help("Use this limit for the menu bar and low usage alerts.")
        Stepper("Alert at \(store.threshold)% remaining", value: $store.threshold, in: 0...99)
            .disabled(store.pin == .none)
        if store.pin == .none {
            Text("Pin a window to enable low usage alerts.").font(.caption).foregroundStyle(.secondary)
        }
    }

    @ViewBuilder private func window(_ pin: QuotaPin, _ reading: QuotaReading, at now: Date) -> some View {
        let window = reading[pin]
        let fresh = reading.fresh(at: now, reset: window?.reset)
        VStack(alignment: .leading, spacing: 4) {
            HStack(spacing: 8) {
                Text(pin.rawValue).font(.custom("DM Sans", size: 14).weight(.medium))
                if store.pin == pin {
                    Image(systemName: "pin.fill").font(.caption).foregroundStyle(Color.seaGlass).accessibilityLabel("Pinned")
                    if store.lowAlert != nil, fresh { Text("Low").foregroundStyle(Color.slop) }
                }
                Spacer(minLength: 0)
                if let window {
                    if !fresh { Text("Stale").foregroundStyle(.secondary) }
                    Text("\(window.remaining)% left").monospacedDigit().foregroundStyle(fresh ? Color.primary : .secondary)
                } else {
                    Text("Unavailable").foregroundStyle(.secondary)
                }
            }.accessibilityElement(children: .combine)
            if fresh, let reset = window?.reset { countdown(to: reset, from: now) }
        }
    }

    private func countdown(to reset: Date, from now: Date) -> some View {
        HStack(spacing: 8) {
            Text("Resets \(reset.formatted(date: .abbreviated, time: .shortened))")
            Spacer(minLength: 0)
            Text(timerInterval: now...reset, countsDown: true).monospacedDigit().multilineTextAlignment(.trailing)
        }.font(.caption).foregroundStyle(.secondary).accessibilityElement(children: .combine)
    }
}
