import AppKit
import Observation

enum BrowserAction { case webApp, portal }

extension Destination {
    var account: PortalAccount? {
        if case .remote(let profile) = self { return profile.portal }
        return nil
    }
}

@MainActor @Observable
final class BrowserLinks {
    private let defaults: UserDefaults
    private let openURL: (URL) -> Bool
    private let socket: String?
    private var associations: [String: String]
    private(set) var errorMessage: String?

    init(defaults: UserDefaults, socket: String? = try? LocalDaemon().socketPath,
         open: @escaping (URL) -> Bool = { NSWorkspace.shared.open($0) }) {
        self.defaults = defaults
        self.socket = socket
        self.openURL = open
        let data = defaults.data(forKey: "webAssociations") ?? Data()
        associations = (try? JSONDecoder().decode([String: String].self, from: data)) ?? [:]
    }

    private func key(for target: Destination) -> String? {
        switch target {
        case .local(let folder): socket.map { "local:\($0.utf8.count):\($0):\(folder.path)" }
        case .remote(let profile): profile.portal == nil ? profile.id : nil
        }
    }

    func instructions(for current: ActiveWorkspace) -> String {
        let daemon: String
        switch current.target {
        case .local: daemon = "Local (\(socket ?? "check the configured socket"))"
        case .remote(let profile): daemon = profile.endpoint.absoluteString
        }
        let account = current.target.account.map { "Sign in as \($0.username). " } ?? ""
        return "\(account)In the browser, verify the daemon and workspace independently:\n\(daemon)\n\(current.workspace.path)"
    }

    private func standalone(_ address: String) throws -> URL {
        let isHTTP = address.trimmingCharacters(in: .whitespacesAndNewlines).lowercased().hasPrefix("http://")
        var parts = try validatedAddress(address, scheme: isHTTP ? "http" : "https", paths: ["", "/"])
        if isHTTP && (parts.host != "127.0.0.1" || parts.port == nil) {
            throw ConnectionIssue("Use the exact http://127.0.0.1:port address printed by SOS Web, or an HTTPS origin.")
        }
        parts.path = "/"
        guard let url = parts.url else { throw ConnectionIssue("Enter the web app's origin without a path.") }
        return url
    }

    func destination(_ action: BrowserAction, for target: Destination) -> URL? {
        if let account = target.account {
            guard account.isValid else { return nil }
            switch action {
            case .portal: return account.origin
            case .webApp: return account.webEnabled ? account.origin.appending(path: "webapp", directoryHint: .isDirectory) : nil
            }
        }
        guard action == .webApp, let key = key(for: target), let saved = associations[key] else { return nil }
        return try? standalone(saved)
    }

    func associate(_ address: String?, with target: Destination) {
        guard let key = key(for: target) else { return }
        do {
            associations[key] = try address.map { try standalone($0).absoluteString }
            defaults.set(try JSONEncoder().encode(associations), forKey: "webAssociations")
            errorMessage = nil
        } catch { errorMessage = error.localizedDescription }
    }

    func open(_ action: BrowserAction, for target: Destination) {
        guard let url = destination(action, for: target) else {
            errorMessage = target.account == nil ? "Pair a web app in Connections first." : "Web access is not enabled. Check the portal."
            return
        }
        launch(url)
    }

    func openPortal(address: String) {
        do { launch(try PortalAccount.origin(address)) }
        catch { errorMessage = error.localizedDescription }
    }

    private func launch(_ url: URL) {
        errorMessage = openURL(url) ? nil : "Could not open the default browser. Check the address and try again."
    }
}
