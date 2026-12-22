import Darwin
import Foundation

struct LocalDaemon: Sendable {
    let socketPath: String
    let log: URL
    private let helper: URL
    private let activation: URL
    private let environment: [String: String]

    init(arguments: [String] = CommandLine.arguments,
         environment: [String: String] = ProcessInfo.processInfo.environment,
         bundle: URL = Bundle.main.bundleURL) throws {
        if let index = arguments.firstIndex(of: "--socket") {
            guard arguments.indices.contains(index + 1), arguments[index + 1].hasPrefix("/") else {
                throw ConnectionIssue("Supply an absolute path after --socket.")
            }
            socketPath = arguments[index + 1]
        } else {
            socketPath = "/tmp/sosd.sock"
        }
        guard socketPath.utf8.count < MemoryLayout.size(ofValue: sockaddr_un().sun_path),
              !socketPath.utf8.contains(0) else {
            throw ConnectionIssue("Choose a shorter Unix socket path without null characters.")
        }

        let home = environment["HOME"] ?? FileManager.default.homeDirectoryForCurrentUser.path
        guard home.hasPrefix("/") else { throw ConnectionIssue("HOME must be an absolute path.") }
        var child = environment
        child["HOME"] = home
        // Match PathResolution: relative XDG roots are ignored, never resolved against a workspace.
        func xdg(_ key: String, _ fallback: String) -> URL {
            let base = environment[key] ?? ""
            let root = base.hasPrefix("/") ? base : home + "/" + fallback
            child[key] = root
            return URL(filePath: root, directoryHint: .isDirectory).appending(path: "sos")
        }
        log = xdg("XDG_STATE_HOME", ".local/state").appending(path: "sosd.log")
        let data = xdg("XDG_DATA_HOME", ".local/share")
        activation = data.appending(path: "app/.install.lock/activating")
        _ = xdg("XDG_CONFIG_HOME", ".config")
        _ = xdg("XDG_CACHE_HOME", ".cache")
        let tools = bundle.appending(path: "Contents/Helpers")
        helper = tools.appending(path: "sosd")
        let inherited = environment["PATH"] ?? "/usr/bin:/bin:/usr/sbin:/sbin"
        var directories = [tools.path, inherited]
        for path in [home + "/.local/bin", data.appending(path: "bin").path] where FileManager.default.fileExists(atPath: path) {
            directories.append(path)
        }
        child["PATH"] = directories.joined(separator: ":")
        self.environment = child
    }

    func connect() async throws -> FileHandle {
        try Task.checkCancellation()
        if let existing = try connectExisting() { return existing }

        // Never unlink the lock: another launcher may already have the inode open.
        let lock = try privateFile(socketPath + ".lock", flags: O_RDWR)
        defer { close(lock) }
        let deadline = ContinuousClock.now + .seconds(10)
        while flock(lock, LOCK_EX | LOCK_NB) != 0 {
            guard errno == EWOULDBLOCK, ContinuousClock.now < deadline else {
                throw ConnectionIssue("Cannot acquire the SOS startup lock. Wait for the other launcher and retry.")
            }
            try await Task.sleep(for: .milliseconds(50))
        }
        try Task.checkCancellation()
        if let existing = try connectExisting(removeStale: true) { return existing }
        let process = try launch()
        // Keep the lock until the helper listens, even if the opening view goes
        // away. The next launcher must not race a daemon that is still starting.
        return try await Task.detached { try await waitForLaunch(process, until: deadline) }.value
    }

    private func waitForLaunch(_ process: Process, until deadline: ContinuousClock.Instant) async throws -> FileHandle {
        while ContinuousClock.now < deadline {
            if let socket = try connectExisting() { return socket }
            if !process.isRunning {
                if process.terminationStatus == 75 { throw Self.updating }
                throw ConnectionIssue("SOS daemon exited during startup. Check \(log.path) and retry.")
            }
            try await Task.sleep(for: .milliseconds(50))
        }
        throw ConnectionIssue("Timed out waiting for SOS. Check \(log.path) and retry.")
    }

    private static let updating = ConnectionIssue("SOS is updating. Wait for installation to finish and retry.")

    private func connectExisting(removeStale: Bool = false) throws -> FileHandle? {
        var before = stat()
        guard lstat(socketPath, &before) == 0 else {
            if errno == ENOENT { return nil }
            throw ConnectionIssue("Cannot inspect \(socketPath). Check its permissions.")
        }
        guard before.st_mode & S_IFMT == S_IFSOCK, before.st_uid == geteuid() else {
            throw ConnectionIssue("\(socketPath) is not a socket owned by your account. Choose a different socket.")
        }
        let fd = socket(AF_UNIX, SOCK_STREAM, 0)
        guard fd >= 0 else { throw ConnectionIssue("Cannot create a local socket.") }
        let handle = FileHandle(fileDescriptor: fd, closeOnDealloc: true)
        guard fcntl(fd, F_SETFD, FD_CLOEXEC) == 0, fcntl(fd, F_SETFL, O_NONBLOCK) == 0 else {
            throw ConnectionIssue("Cannot configure the local socket.")
        }
        var address = sockaddr_un()
        address.sun_family = sa_family_t(AF_UNIX)
        address.sun_len = UInt8(MemoryLayout<sockaddr_un>.size)
        withUnsafeMutableBytes(of: &address.sun_path) { $0.copyBytes(from: socketPath.utf8) }
        let result = withUnsafePointer(to: &address) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                Darwin.connect(fd, $0, socklen_t(MemoryLayout<sockaddr_un>.size))
            }
        }
        guard result == 0 else {
            if errno == ENOENT { return nil }
            guard errno == ECONNREFUSED else {
                throw ConnectionIssue("Cannot reach \(socketPath). Check the local daemon and its permissions.")
            }
            if removeStale {
                guard !FileManager.default.fileExists(atPath: activation.path) else { throw Self.updating }
                var current = stat()
                guard lstat(socketPath, &current) == 0, current.st_dev == before.st_dev,
                      current.st_ino == before.st_ino, current.st_mode & S_IFMT == S_IFSOCK,
                      current.st_uid == geteuid(), unlink(socketPath) == 0 else {
                    throw ConnectionIssue("The stale socket changed or cannot be removed. Check \(socketPath).")
                }
            }
            return nil
        }
        var user = uid_t(), group = gid_t()
        guard getpeereid(fd, &user, &group) == 0, user == geteuid() else {
            throw ConnectionIssue("The daemon does not belong to your account. Check \(socketPath).")
        }
        return handle
    }

    private func privateFile(_ path: String, flags: Int32) throws -> Int32 {
        let fd = open(path, flags | O_CREAT | O_NOFOLLOW | O_CLOEXEC | O_NONBLOCK, 0o600)
        var file = stat()
        guard fd >= 0, fstat(fd, &file) == 0, file.st_mode & S_IFMT == S_IFREG,
              file.st_nlink == 1, file.st_uid == geteuid() else {
            if fd >= 0 { close(fd) }
            throw ConnectionIssue("Cannot safely open \(path). Check its type, ownership and permissions.")
        }
        return fd
    }

    private func launch() throws -> Process {
        guard !FileManager.default.fileExists(atPath: activation.path) else { throw Self.updating }
        guard FileManager.default.isExecutableFile(atPath: helper.path) else {
            throw ConnectionIssue("The bundled SOS daemon is missing or not executable. Reinstall SOS.app.")
        }
        try FileManager.default.createDirectory(at: log.deletingLastPathComponent(), withIntermediateDirectories: true)
        let output = FileHandle(fileDescriptor: try privateFile(log.path, flags: O_WRONLY | O_APPEND), closeOnDealloc: true)
        let process = Process()
        process.executableURL = helper
        process.arguments = [socketPath]
        process.environment = environment
        process.currentDirectoryURL = URL(filePath: "/")
        process.standardInput = FileHandle.nullDevice
        process.standardOutput = output
        process.standardError = output
        // No pipe or termination tied to the client. sosd owns its idle exit.
        try RuntimeLease.launch(process)
        return process
    }
}
