import Foundation
import Testing
@testable import SOS

@Test @MainActor func developmentHasNoUpdateController() {
    #expect(AppUpdater.shared == nil)
    #expect(Bundle.main.object(forInfoDictionaryKey: "SUFeedURL") == nil)
    #expect(Bundle.main.object(forInfoDictionaryKey: "SUPublicEDKey") == nil)
}

@Test func onlyAnIdleBundleCanUpdate() throws {
    let home = try TestHome()
    defer { try? FileManager.default.removeItem(at: home.root) }
    let rg = Bundle.main.bundleURL.appending(path: "Contents/Helpers/rg")
    // Use a separate directory so this test never locks the hosted tests' runtime.
    for name in ["sosd", "sos-voice", "git", "git-remote-http", "rg"] {
        try FileManager.default.copyItem(at: rg, to: home.root.appending(path: name))
    }
    let worker = Process(), input = Pipe()
    worker.executableURL = home.root.appending(path: "sosd")
    worker.arguments = ["pattern", "-"]
    worker.standardInput = input
    worker.environment = home.environment
    do {
        let lease = try RuntimeLease.forUpdate(in: home.root)
        #expect(throws: NSError.self) { try RuntimeLease.launch(worker) }
        #expect(lease.isIdle)
    }
    try RuntimeLease.launch(worker)
    defer { if worker.isRunning { worker.terminate() } }
    #expect(throws: NSError.self) { _ = try RuntimeLease.forUpdate(in: home.root) }
    #expect(worker.isRunning)
    try input.fileHandleForWriting.close()
    worker.waitUntilExit()
    let idle = try RuntimeLease.forUpdate(in: home.root)
    #expect(idle.isIdle)
}
