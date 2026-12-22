import Foundation
import UserNotifications

struct NotificationLedger: Codable, Equatable {
    private var recent: [String] = []
    private(set) var active: Set<String> = []
    private var includedNames = false

    mutating func update(_ events: [MenuEvent], options: MenuOptions) -> (add: [UNNotificationRequest], remove: Set<String>) {
        let known = Set(recent)
        var current = Set<String>()
        var remove = active
        var add: [UNNotificationRequest] = []
        active = []
        for event in events {
            guard event.action != nil || known.contains(event.id), current.insert(event.id).inserted else { continue }
            guard options.notify, let category = event.category, options.categories.contains(category) else { continue }
            if !known.contains(event.id) {
                let content = UNMutableNotificationContent()
                content.title = event.status
                content.body = options.titles ? event.title : "Open SOS to view details."
                content.sound = .default
                add.append(UNNotificationRequest(identifier: event.id, content: content, trigger: nil))
                active.insert(event.id)
            } else if (!includedNames || options.titles), remove.remove(event.id) != nil {
                active.insert(event.id)
            }
        }
        // Keep muted events too: re-enabling a category or reconnecting must not replay old results.
        if !current.isEmpty {
            let previous = recent.filter { !current.contains($0) }.suffix(256)
            recent = previous + current.sorted()
        }
        includedNames = options.titles
        return (add, remove)
    }
}

@MainActor
final class NotificationAlerts: NSObject, UNUserNotificationCenterDelegate {
    private let center = UNUserNotificationCenter.current()
    private var ledger: NotificationLedger
    private let open: (String) -> Void

    init(open: @escaping (String) -> Void) {
        self.open = open
        let saved = UserDefaults.standard.data(forKey: "notificationLedger") ?? Data()
        ledger = (try? JSONDecoder().decode(NotificationLedger.self, from: saved)) ?? NotificationLedger()
        super.init()
        center.delegate = self
    }

    func update(_ events: [MenuEvent], options: MenuOptions) {
        let previous = ledger
        let changes = ledger.update(events, options: options)
        if ledger != previous {
            UserDefaults.standard.set(try? JSONEncoder().encode(ledger), forKey: "notificationLedger")
        }
        withdraw(Array(changes.remove))
        for request in changes.add {
            let id = request.identifier
            center.add(request) { [weak self] _ in
                Task { @MainActor in
                    // Another client may resolve a decision while the system is accepting the request.
                    if let self, !self.ledger.active.contains(id) { self.withdraw([id]) }
                }
            }
        }
    }

    private func withdraw(_ ids: [String]) {
        guard !ids.isEmpty else { return }
        center.removePendingNotificationRequests(withIdentifiers: ids)
        center.removeDeliveredNotifications(withIdentifiers: ids)
    }

    nonisolated func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse) async {
        guard response.actionIdentifier == UNNotificationDefaultActionIdentifier else { return }
        let id = response.notification.request.identifier
        await activate(id)
    }

    nonisolated func userNotificationCenter(_ center: UNUserNotificationCenter,
                                            willPresent notification: UNNotification) async -> UNNotificationPresentationOptions {
        let id = notification.request.identifier
        return await ledger.active.contains(id) ? [.banner, .list, .sound] : []
    }

    private func activate(_ id: String) { open(id) }
}
