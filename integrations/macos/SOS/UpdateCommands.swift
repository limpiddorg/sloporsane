import Security
import Sparkle
import SwiftUI

struct UpdateCommands: Commands {
    var body: some Commands {
        CommandGroup(after: .appInfo) {
            if let updates = AppUpdater.shared {
                Button("Check for Updates…") { Task { await updates.check() } }
            }
        }
    }
}

@MainActor
final class AppUpdater: NSObject, SPUUpdaterDelegate {
    static let shared: AppUpdater? = {
        #if DEBUG
        return nil
        #else
        let info = Bundle.main.infoDictionary
        guard info?["SUFeedURL"] as? String == feed,
              let key = info?["SUPublicEDKey"] as? String, Data(base64Encoded: key)?.count == 32,
              hasDeveloperID else { return nil }
        return AppUpdater()
        #endif
    }()

    private static let feed = "https://github.com/limpiddorg/sloporsane/releases/latest/download/sos-macos-appcast.xml"
    private static var hasDeveloperID: Bool {
        var code: SecCode?
        var requirement: SecRequirement?
        let rule = """
            identifier "org.limpidd.sos.mac" and anchor apple generic and
            certificate 1[field.1.2.840.113635.100.6.2.6] exists and
            certificate leaf[field.1.2.840.113635.100.6.1.13] exists
            """
        guard SecCodeCopySelf([], &code) == errSecSuccess, let code,
              SecRequirementCreateWithString(rule as CFString, [], &requirement) == errSecSuccess,
              let requirement else { return false }
        return SecCodeCheckValidity(code, [], requirement) == errSecSuccess
    }

    private lazy var controller = SPUStandardUpdaterController(startingUpdater: true, updaterDelegate: self, userDriverDelegate: nil)
    private var lease: RuntimeLease?
    private var checkingRuntime = false
    private var installerStarted = false

    func check() async {
        guard !checkingRuntime, controller.updater.canCheckForUpdates else { return }
        checkingRuntime = true
        defer { checkingRuntime = false }
        do {
            // Darwin may inspect hundreds of processes. Keep that off the UI thread.
            if lease == nil { lease = try await Task.detached { try RuntimeLease.forUpdate() }.value }
            controller.checkForUpdates(nil)
        } catch {
            NSAlert(error: error).runModal()
        }
    }

    func updater(_ updater: SPUUpdater, mayPerform updateCheck: SPUUpdateCheck) throws {
        guard updateCheck == .updates, lease != nil else { throw CancellationError() }
    }

    func feedURLString(for updater: SPUUpdater) -> String? { Self.feed }

    func updater(_ updater: SPUUpdater, willExtractUpdate item: SUAppcastItem) {
        // Once Sparkle launches the installer, dismissing its final prompt may
        // still install on quit. Keep new launches blocked until then.
        installerStarted = true
    }

    func updaterShouldRelaunchApplication(_ updater: SPUUpdater) -> Bool {
        // The exclusive lease continuously blocks new launches through handoff.
        lease != nil
    }

    func updater(_ updater: SPUUpdater, didFinishUpdateCycleFor updateCheck: SPUUpdateCheck, error: Error?) {
        if !installerStarted || error != nil {
            installerStarted = false
            lease = nil
        }
    }
}
