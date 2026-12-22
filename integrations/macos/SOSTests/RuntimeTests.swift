import Foundation
import Testing

struct TestHome {
    static let project = URL(filePath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
    let root: URL

    init() throws {
        // Keep fixtures on the same isolated volume when using a custom Xcode
        // products directory. Darwin's sockaddr_un has just 104 bytes in total.
        let build = Self.project.appending(path: "../../build-ai/macos").standardizedFileURL
        let products = Bundle.main.bundleURL.deletingLastPathComponent().deletingLastPathComponent()
        let isolated = products.path.hasPrefix(build.path + "/") && products.path.utf8.count < 90
        root = (isolated ? products : build).appending(path: String(UUID().uuidString.prefix(8)))
        try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
    }

    var environment: [String: String] {
        ["HOME": root.path, "PATH": "/usr/bin:/bin:/usr/sbin:/sbin", "TMPDIR": root.path]
    }

    // Let other hosted tests (including @MainActor clients) progress while a
    // separately launched interpreter imports modules or prepares certificates.
    static func waitForOutput(_ pipe: Pipe, from worker: Process) async throws {
        var pending = pollfd(fd: pipe.fileHandleForReading.fileDescriptor, events: Int16(POLLIN), revents: 0)
        let deadline = ContinuousClock.now + .seconds(20)
        while poll(&pending, 1, 0) == 0 && ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(20))
        }
        let readable = pending.revents & Int16(POLLIN) != 0
        if !readable && worker.isRunning { worker.terminate() }
        try #require(readable, "Fixture did not signal readiness")
    }
}

@Test func bundledToolsWorkWithoutDevelopmentPaths() async throws {
    let home = try TestHome()
    defer { try? FileManager.default.removeItem(at: home.root) }
    let tools = Bundle.main.bundleURL.appending(path: "Contents/Helpers")
    func run(_ tool: String, _ arguments: String...) async throws {
        let process = Process()
        process.executableURL = tools.appending(path: tool)
        process.arguments = arguments
        process.environment = home.environment.merging(["PATH": tools.path]) { _, new in new }
        process.currentDirectoryURL = home.root
        process.standardInput = FileHandle.nullDevice
        process.standardOutput = FileHandle.nullDevice
        try process.run()
        defer { if process.isRunning { process.terminate() } }
        let deadline = ContinuousClock.now + .seconds(10)
        while process.isRunning && ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(20))
        }
        try #require(!process.isRunning, "Timed out: \(tool) \(arguments)")
        process.waitUntilExit()
        try #require(process.terminationStatus == 0, "Failed: \(tool) \(arguments)")
    }
    try await run("git", "init", "--template=", "-q")
    try "searchable".write(to: home.root.appending(path: "sample"), atomically: true, encoding: .utf8)
    try await run("git", "add", "sample")
    try await run("git", "-c", "user.name=SOS", "-c", "user.email=test@localhost", "commit", "-qm", "Baseline")
    try await run("git", "worktree", "add", "--detach", "copy")
    // The parent checkout can point outside this isolated repository via .git.
    try await run("rg", "--no-ignore", "-q", "searchable", "copy")
}
