import ServiceManagement
import SwiftUI
import UserNotifications

enum BuoyStyle: String, Codable, CaseIterable {
    case icon = "Icon only"
    case count = "Attention count"
    case percent = "Pinned percentage"
    case ring = "Compact quota ring"
}

struct MenuOptions: Codable {
    var visible = true
    var keepRunning = true
    var style = BuoyStyle.icon
    var shortcut = MenuShortcut.off
    var dockBadge = false
    var notify = false
    var categories = Set(AlertCategory.allCases)
    var titles = false
}

@Observable @MainActor
final class MenuSettings {
    static let shared = MenuSettings()
    var conflict = false
    var options: MenuOptions {
        didSet { UserDefaults.standard.set(try? JSONEncoder().encode(options), forKey: "menuOptions") }
    }

    private init() {
        let saved = UserDefaults.standard.data(forKey: "menuOptions") ?? Data()
        options = (try? JSONDecoder().decode(MenuOptions.self, from: saved)) ?? MenuOptions()
    }
}

struct MenuPreferences: View {
    let model: WorkspaceModel
    @Bindable private var settings = MenuSettings.shared
    @State private var login = SMAppService.mainApp.status
    @State private var loginError: String?
    @State private var denied = false
    @State private var requesting = false

    var body: some View {
        Form {
            PanelTitle("Settings")
            Section("Menu Bar") {
                Toggle("Show SOS in the menu bar", isOn: $settings.options.visible)
                Picker("Menu bar display", selection: $settings.options.style) {
                    ForEach(BuoyStyle.allCases, id: \.self) { Text($0.rawValue) }
                }.disabled(!settings.options.visible)
                if settings.options.visible && (settings.options.style == .percent || settings.options.style == .ring) {
                    if model.quota.pin == .none {
                        Text("Choose a window in Quota Settings to show a limit in the menu bar.").foregroundStyle(.secondary)
                    } else if model.quota.percent == nil {
                        Text("The menu bar shows a dash until the daemon reports a fresh Codex limit.").foregroundStyle(.secondary)
                    }
                }
                Picker("Global shortcut", selection: $settings.options.shortcut) {
                    ForEach(MenuShortcut.allCases, id: \.self) { Text($0.rawValue) }
                }.disabled(!settings.options.visible)
                if !settings.options.visible {
                    Text("The global shortcut requires the menu bar icon.").foregroundStyle(.secondary)
                } else if settings.conflict {
                    Text("Shortcut unavailable. Choose a different shortcut or turn it off.").foregroundStyle(Color.slop)
                }
                Toggle("Keep SOS running when the last window closes", isOn: $settings.options.keepRunning)
                Toggle("Open at login", isOn: Binding(get: { login == .enabled || login == .requiresApproval }, set: { setLogin($0) }))
                if login == .requiresApproval {
                    Button("Approve SOS in Login Items…") { SMAppService.openSystemSettingsLoginItems() }
                }
                if let loginError { Text(loginError).foregroundStyle(Color.slop) }
            }
            Section("Notifications") {
                Toggle("Show attention count in the Dock", isOn: $settings.options.dockBadge)
                Toggle("Send notifications", isOn: Binding(get: { settings.options.notify }, set: { setNotifications($0) }))
                    .disabled(requesting)
                if requesting {
                    ProgressView("Waiting for notification permission…").controlSize(.small)
                } else if denied {
                    Text("Allow notifications for SOS in System Settings > Notifications.").foregroundStyle(.secondary)
                }
                if settings.options.notify {
                    ForEach(AlertCategory.allCases, id: \.self) { category in
                        Toggle(category.rawValue, isOn: Binding(get: { settings.options.categories.contains(category) }, set: {
                            if $0 { settings.options.categories.insert(category) }
                            else { settings.options.categories.remove(category) }
                        }))
                    }
                    if settings.options.categories.isEmpty {
                        Text("Choose at least one category to receive notifications.").foregroundStyle(.secondary)
                    }
                    Toggle("Include conversation and job names in notifications", isOn: $settings.options.titles)
                        .disabled(settings.options.categories.isEmpty)
                }
            }
            UsageView(store: model.quota, showSettings: true)
        }
        .formStyle(.grouped).frame(width: 520, height: 550)
        .onAppear(perform: refresh)
        .onReceive(NotificationCenter.default.publisher(for: NSApplication.didBecomeActiveNotification)) { _ in refresh() }
    }

    private func refresh() {
        login = SMAppService.mainApp.status
        Task { denied = await UNUserNotificationCenter.current().notificationSettings().authorizationStatus == .denied }
    }

    private func setLogin(_ enabled: Bool) {
        loginError = nil
        do {
            if enabled { try SMAppService.mainApp.register() }
            else { try SMAppService.mainApp.unregister() }
        } catch { loginError = "Could not change Login Items. Check SOS in System Settings." }
        login = SMAppService.mainApp.status
    }

    private func setNotifications(_ enabled: Bool) {
        guard enabled else { settings.options.notify = false; return }
        requesting = true
        Task {
            let granted = try? await UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound])
            denied = granted != true
            settings.options.notify = !denied
            requesting = false
        }
    }
}
