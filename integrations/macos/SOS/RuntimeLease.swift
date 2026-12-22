import Darwin
import Foundation

// A daemon can outlive every window, and even a previous instance of SOS.app.
// Serialize the process scan with launches from this installation, across sockets.
final class RuntimeLease: Sendable {
    private let descriptor: Int32
    private let directory: URL

    private init(directory: URL, operation: Int32) throws {
        let fd = open(directory.path, O_RDONLY | O_CLOEXEC | O_DIRECTORY)
        guard fd >= 0, flock(fd, operation | LOCK_NB) == 0 else {
            if fd >= 0 { close(fd) }
            throw Self.busy
        }
        descriptor = fd
        self.directory = directory
    }

    deinit { close(descriptor) }

    static func launch(_ process: Process) throws {
        guard let executable = process.executableURL else { throw Self.busy }
        let lease = try RuntimeLease(directory: executable.deletingLastPathComponent(), operation: LOCK_SH)
        try withExtendedLifetime(lease) { try process.run() }
    }

    static func forUpdate(in directory: URL = Bundle.main.bundleURL.appending(path: "Contents/Helpers")) throws -> RuntimeLease {
        let lease = try RuntimeLease(directory: directory, operation: LOCK_EX)
        guard lease.isIdle else { throw Self.busy }
        return lease
    }

    var isIdle: Bool {
        // Match open files, including executable mappings, not process names.
        // A single match is enough to defer. A failed scan is not evidence of idleness.
        var pid: pid_t = 0
        for name in ["sosd", "sos-voice", "git", "git-remote-http", "rg"] {
            let path = directory.appending(path: name).path
            guard proc_listpidspath(UInt32(PROC_ALL_PIDS), 0, path, 0, &pid, Int32(MemoryLayout.size(ofValue: pid))) == 0 else {
                return false
            }
        }
        return true
    }

    private static var busy: NSError {
        NSError(domain: "org.limpidd.sos.mac.update", code: 1, userInfo: [
            NSLocalizedDescriptionKey: "SOS cannot safely update or start local tools right now.",
            NSLocalizedRecoverySuggestionErrorKey: "Finish dictation and local work, disconnect all clients using this app’s daemon, then try again. If an update is pending, finish it first."
        ])
    }
}
