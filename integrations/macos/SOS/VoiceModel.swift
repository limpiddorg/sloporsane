import CryptoKit
import Foundation

struct WhisperCatalog: Decodable, Sendable {
    let source: URL
    let models: [WhisperModel]

    static func bundled() throws -> Self {
        guard let url = Bundle.main.url(forResource: "whisper", withExtension: "json"),
              let catalog = try? JSONDecoder().decode(Self.self, from: Data(contentsOf: url)),
              catalog.source.scheme == "https", catalog.source.host == "huggingface.co",
              !catalog.models.isEmpty, Set(catalog.models.map(\.id)).count == catalog.models.count,
              catalog.models.allSatisfy({ model in
                  model.file.hasSuffix(".bin") && !model.file.contains("/") && model.bytes > 0 &&
                  model.sha256.count == 64 && model.sha256.allSatisfy(\.isHexDigit)
              }) else { throw ConnectionIssue("Cannot load the bundled Whisper model catalog.") }
        return catalog
    }

    static func directory(environment: [String: String] = ProcessInfo.processInfo.environment) throws -> URL {
        let home = environment["HOME"] ?? FileManager.default.homeDirectoryForCurrentUser.path
        let override = environment["XDG_DATA_HOME"] ?? ""
        let base = override.hasPrefix("/") ? override : home + "/.local/share"
        guard base.hasPrefix("/") else { throw ConnectionIssue("Set an absolute HOME or XDG_DATA_HOME for dictation.") }
        return URL(filePath: base, directoryHint: .isDirectory).appending(path: "sos/macos/voice")
    }
}

struct WhisperModel: Decodable, Identifiable, Sendable {
    let id: String
    let name: String
    let file: String
    let bytes: Int
    let sha256: String

    func installed(at url: URL) -> Bool {
        let values = try? url.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey])
        return values?.isRegularFile == true && values?.isSymbolicLink == false && values?.fileSize == bytes
    }

    // Recheck local weights before each recording, not just after downloading.
    func verify(_ url: URL) async throws {
        let invalid = ConnectionIssue("Model verification failed. Download the model again.")
        guard installed(at: url) else { throw invalid }
        let input = try FileHandle(forReadingFrom: url)
        defer { try? input.close() }
        var hash = SHA256(), count = 0
        while let block = try input.read(upToCount: 512 * 1024), !block.isEmpty {
            try Task.checkCancellation()
            count += block.count
            guard count <= bytes else { throw invalid }
            hash.update(data: block)
        }
        guard count == bytes, hash.finalize().map({ String(format: "%02x", $0) }).joined() == sha256 else { throw invalid }
    }

    func download(from source: URL, to destination: URL) async throws {
        let session = URLSession(configuration: .ephemeral)
        defer { session.invalidateAndCancel() }
        let (temporary, response) = try await session.download(from: source.appending(component: file),
                                                               delegate: ModelDownload(limit: bytes))
        defer { try? FileManager.default.removeItem(at: temporary) }
        guard let http = response as? HTTPURLResponse, http.statusCode == 200, http.url?.scheme == "https" else {
            throw ConnectionIssue("Whisper download failed. Check your connection and try again.")
        }
        try await install(temporary, to: destination)
    }

    func install(_ temporary: URL, to destination: URL) async throws {
        let directory = destination.deletingLastPathComponent()
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true,
                                                 attributes: [.posixPermissions: 0o700])
        // Stage on the destination volume so cancellation or a failed verification
        // never replaces a usable model with a partial download.
        let staging = directory.appending(component: UUID().uuidString + ".part")
        try FileManager.default.moveItem(at: temporary, to: staging)
        defer { try? FileManager.default.removeItem(at: staging) }
        try await verify(staging)
        try Task.checkCancellation()
        guard rename(staging.path, destination.path) == 0 else { throw ConnectionIssue("Cannot install the Whisper model.") }
    }
}

private final class ModelDownload: NSObject, URLSessionDownloadDelegate {
    let limit: Int
    init(limit: Int) { self.limit = limit }

    func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask, didWriteData bytesWritten: Int64,
                    totalBytesWritten: Int64, totalBytesExpectedToWrite: Int64) {
        if totalBytesWritten > limit || totalBytesExpectedToWrite > limit { downloadTask.cancel() }
    }

    func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask, didFinishDownloadingTo location: URL) {}
}
