import Darwin
import Foundation

struct ConnectionIssue: LocalizedError {
    let message: String
    init(_ message: String) { self.message = message }
    var errorDescription: String? { message }

    static let disconnected = Self("The local daemon disconnected. Reconnect to continue.")
    static let invalidFrame = Self("The daemon sent invalid data. Check the socket and SOS version.")
    static let oversized = Self("A daemon message exceeds the 16 MiB protocol limit.")
}

struct JSONLines {
    static let limit = 16 * 1024 * 1024
    private var partial = Data()

    mutating func append(_ bytes: Data, receive: (Data) throws -> Void) throws {
        var start = bytes.startIndex
        while start < bytes.endIndex {
            let end = bytes[start...].firstIndex(of: 10) ?? bytes.endIndex
            // The daemon includes the delimiter in its frame limit.
            guard partial.count + end - start < Self.limit else { throw ConnectionIssue.oversized }
            partial.append(bytes[start..<end])
            if end != bytes.endIndex {
                try receive(partial)
                partial.removeAll(keepingCapacity: false)
            }
            start = end + 1
        }
    }
}

struct ConnectedWorkspace: Sendable {
    let path: String
    let capabilities: Set<String>
}

struct SessionRequest: Encodable, Sendable {
    let type: String
    var requestId = UUID().uuidString
    var sessionId: String?
    var watch: Bool?
    var attention: Bool?
    var catalogVersion: String?
    var title: String?
    var tags: [String]?
    var pinned: Bool?
    var direction: String?
    var anchor: String?
    var groupId: String?
    var activityIndex: Int?
    var ephemeral: Bool?
    var workspace: String?
    var mode: String?
    var text: String?
    var images: [MessageImage]?
    var skills: [SkillInput]?
    var retractable: Bool?
    var afterRequestId: String?
    var previousQueueId: String?
    var interpretCommands: Bool?
    var offset: Int?
    var branchId: String?
    var runId: String?

    var navigation: Bool { type == "session.undo" || type == "session.redo" }
}

private struct Envelope: Decodable {
    let type: String
    let protocolVersion: Int?
    let requestId: String?
    let pingId: String?
    let workspace: String?
    let mode: String?
    let error: String?
    let info: Info?

    struct Info: Decodable {
        let workspace: String?
        let session_watch: Bool?
        let session_attention: Bool?
        let provider_quota: Bool?
        let session_tags: Bool?
        let session_pins: Bool?
        let temporary_chats: Bool?
        let shared_sessions: Bool?
        let text_deltas: Bool?
        let agent_flows: Bool?

        var capabilities: Set<String> {
            var flags = Set<String>()
            if session_watch == true { flags.insert("session_watch") }
            if session_attention == true { flags.insert("session_attention") }
            if provider_quota == true { flags.insert("provider_quota") }
            if session_tags == true { flags.insert("session_tags") }
            if session_pins == true { flags.insert("session_pins") }
            if temporary_chats == true { flags.insert("temporary_chats") }
            if shared_sessions == true { flags.insert("shared_sessions") }
            if text_deltas == true { flags.insert("text_deltas") }
            if agent_flows == true { flags.insert("agent_flows") }
            return flags
        }
    }
}

actor DaemonConnection {
    private enum Transport { case local(FileHandle), remote(URLSessionWebSocketTask) }
    private enum Phase { case greeting, configuring, connected, closed }
    private var phase = Phase.greeting
    private let transport: Transport
    private var expectedPath: String?
    private let configurationID = UUID().uuidString
    private var capabilities = Set<String>()
    private var timedOut = false
    private var controls: [String: CheckedContinuation<WireValue, Error>] = [:]

    init(socket: FileHandle) throws {
        transport = .local(socket)
        var enabled: Int32 = 1
        guard setsockopt(socket.fileDescriptor, SOL_SOCKET, SO_NOSIGPIPE, &enabled,
                         socklen_t(MemoryLayout.size(ofValue: enabled))) == 0 else {
            throw ConnectionIssue("Cannot configure the local socket.")
        }
    }

    init(profile: RemoteProfile, access: DaemonAccess, session: URLSession) throws {
        guard profile.isValid else { throw ConnectionIssue("Invalid saved connection. Add it again.") }
        var request = URLRequest(url: profile.endpoint)
        request.setValue("Bearer \(access.token)", forHTTPHeaderField: "Authorization")
        let worker = session.webSocketTask(with: request)
        worker.maximumMessageSize = JSONLines.limit
        transport = .remote(worker)
    }

    private typealias Output = AsyncThrowingStream<Data, Error>.Continuation

    private func localReader(_ socket: FileHandle, output: Output) -> DispatchSourceRead {
        let reader = DispatchSource.makeReadSource(fileDescriptor: socket.fileDescriptor,
                                                   queue: DispatchQueue(label: "org.limpidd.sos.socket"))
        reader.setEventHandler { [socket] in
            var buffer = [UInt8](repeating: 0, count: 65536)
            let count = recv(socket.fileDescriptor, &buffer, buffer.count, MSG_DONTWAIT)
            if count > 0 {
                if case .dropped = output.yield(Data(buffer.prefix(count))) {
                    output.finish(throwing: ConnectionIssue("The daemon sent more data than SOS could process. Reconnect."))
                }
            } else if count == 0 || (errno != EINTR && errno != EAGAIN) {
                output.finish(throwing: ConnectionIssue.disconnected)
            }
        }
        reader.setCancelHandler { [socket] in try? socket.close() }
        reader.activate()
        return reader
    }

    private func remoteReader(_ worker: URLSessionWebSocketTask, output: Output) -> Task<Void, Never> {
        worker.resume()
        return Task {
            do {
                while !Task.isCancelled {
                    guard case .string(let text) = try await worker.receive() else {
                        output.finish(throwing: ConnectionIssue.invalidFrame)
                        return
                    }
                    guard case .enqueued = output.yield(Data(text.utf8)) else {
                        output.finish(throwing: ConnectionIssue("The daemon sent too much data. Reconnect."))
                        return
                    }
                }
            } catch {
                let status = (worker.response as? HTTPURLResponse)?.statusCode ?? 0
                let code = (error as? URLError)?.code
                if status == 401 || status == 403 || code == .userAuthenticationRequired {
                    output.finish(throwing: WorkerError.rejected)
                } else if (300...399).contains(status) || (-1206 ... -1200).contains((error as NSError).code) {
                    output.finish(throwing: WorkerError.unsafe)
                } else {
                    output.finish(throwing: WorkerError.unavailable)
                }
            }
        }
    }

    func run(folder: URL? = nil, textDeltas: Bool = false, providerQuota: Bool = false,
             events: @Sendable (String, Data) async throws -> Void = { _, _ in },
             connected: @Sendable (ConnectedWorkspace) async throws -> Void) async throws {
        let (chunks, output) = AsyncThrowingStream<Data, Error>.makeStream(bufferingPolicy: .bufferingOldest(512))
        let stop: () -> Void
        switch transport {
        case .local(let socket):
            guard let folder else { throw ConnectionIssue("Choose a local folder.") }
            expectedPath = folder.path
            let reader = localReader(socket, output: output)
            stop = { reader.cancel() }
        case .remote(let worker):
            let reader = remoteReader(worker, output: output)
            stop = {
                reader.cancel()
                worker.cancel(with: .normalClosure, reason: nil)
            }
        }
        let timeout = Task {
            try await Task.sleep(for: .seconds(10))
            if phase == .greeting || phase == .configuring {
                timedOut = true
                output.finish(throwing: ConnectionIssue("The daemon did not respond. Check the connection and retry."))
            }
        }
        defer {
            timeout.cancel(); phase = .closed; stop()
            for pending in controls.values { pending.resume(throwing: ConnectionIssue("Connection closed. Recheck settings after reconnecting.")) }
            controls.removeAll()
        }
        var lines = JSONLines()
        do {
            for try await bytes in chunks {
                var frames: [Data] = []
                switch transport {
                case .local: try lines.append(bytes) { frames.append($0) }
                case .remote: frames = [bytes]
                }
                for frame in frames {
                    try Task.checkCancellation()
                    guard let event = try? JSONDecoder().decode(Envelope.self, from: frame) else {
                        throw ConnectionIssue.invalidFrame
                    }
                    if let workspace = try await handle(event, textDeltas: textDeltas, providerQuota: providerQuota) {
                        timeout.cancel()
                        try await connected(workspace)
                        if providerQuota { try await events(event.type, frame) }
                    } else if phase == .connected && event.type != "integration.ping" {
                        if event.type == "provider.text_delta" && (!textDeltas || !capabilities.contains("text_deltas")) { continue }
                        if let id = event.requestId, let pending = controls.removeValue(forKey: id) {
                            if event.type == "request.failed" {
                                pending.resume(throwing: ConnectionIssue(event.error ?? "The daemon refused this operation."))
                            } else {
                                pending.resume(with: Result { try JSONDecoder().decode(WireValue.self, from: frame) })
                            }
                            continue
                        }
                        try await events(event.type, frame)
                    }
                }
            }
        } catch {
            if Task.isCancelled { await closeIntegration() }
            throw error
        }
        await closeIntegration()
    }

    private func closeIntegration() async {
        if !timedOut && (phase == .connected || phase == .configuring) {
            try? await send(["type": "integration.close"])
        }
    }

    private func handle(_ event: Envelope, textDeltas: Bool, providerQuota: Bool) async throws -> ConnectedWorkspace? {
        if event.type == "daemon.unavailable" {
            throw ConnectionIssue("SOS is updating. Wait for installation to finish and retry.")
        }
        if phase == .greeting {
            guard event.type == "daemon.ready", event.protocolVersion == 7 else {
                throw ConnectionIssue("Expected SOS protocol 7. Check the socket and update SOS and its daemon together.")
            }
            capabilities = event.info?.capabilities ?? []
            if case .remote = transport { expectedPath = event.info?.workspace }
            guard let expectedPath, expectedPath.hasPrefix("/"), !expectedPath.utf8.contains(0) else {
                throw ConnectionIssue("The daemon did not supply a valid workspace. Check the server configuration.")
            }
            var configuration: [String: WireValue] = ["type": .string("integration.configure"), "kind": .string("macos"),
                "mode": .string("sane"), "requestId": .string(configurationID), "workspace": .string(expectedPath)]
            if textDeltas && capabilities.contains("text_deltas") { configuration["textDeltas"] = .boolean(true) }
            if textDeltas { configuration["implementationSummaries"] = .boolean(true) }
            if providerQuota && capabilities.contains("provider_quota") { configuration["providerQuota"] = .boolean(true) }
            try await send(configuration)
            phase = .configuring
        } else if event.type == "integration.ping" {
            guard let id = event.pingId else { throw ConnectionIssue.invalidFrame }
            try await send(["type": "integration.pong", "pingId": id])
        } else if phase == .configuring && event.requestId == configurationID {
            if event.type == "request.failed" {
                if case .remote = transport { throw ConnectionIssue("The daemon could not configure its workspace. Check the server.") }
                throw ConnectionIssue(event.error ?? "Cannot open the selected folder. Choose a different folder.")
            }
            guard event.type == "integration.configured", event.mode == "sane",
                  let path = event.workspace, path == expectedPath else { throw ConnectionIssue.invalidFrame }
            phase = .connected
            return ConnectedWorkspace(path: path, capabilities: capabilities)
        }
        return nil
    }

    func request(_ request: SessionRequest) async throws {
        try Task.checkCancellation()
        guard phase == .connected else { throw ConnectionIssue.disconnected }
        try await send(request)
    }

    // Multipart replies stay on the ordered event stream, unlike single-reply controls.
    func sendCommand(_ type: String, _ fields: [String: WireValue], requestId: String) async throws {
        try Task.checkCancellation()
        guard phase == .connected else { throw ConnectionIssue.disconnected }
        var payload = fields
        payload["requestId"] = .string(requestId)
        payload["type"] = .string(type)
        try await send(payload)
    }

    func control(_ type: String, _ fields: [String: WireValue] = [:]) async throws -> WireValue {
        try Task.checkCancellation()
        let id = UUID().uuidString
        let deadline = Task {
            try await Task.sleep(for: .seconds(120))
            controls.removeValue(forKey: id)?.resume(throwing: ConnectionIssue("No reply. Check the current state before trying again."))
        }
        defer { deadline.cancel() }
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { pending in
                controls[id] = pending
                Task {
                    guard controls[id] != nil else { return }
                    do { try await sendCommand(type, fields, requestId: id) }
                    catch { controls.removeValue(forKey: id)?.resume(throwing: error) }
                }
            }
        } onCancel: { Task { await self.abandon(id) } }
    }

    private func abandon(_ id: String) {
        controls.removeValue(forKey: id)?.resume(throwing: CancellationError())
    }

    private func send(_ fields: some Encodable) async throws {
        let encoder = JSONEncoder()
        encoder.outputFormatting = .withoutEscapingSlashes
        var bytes = try encoder.encode(fields)
        guard bytes.count < JSONLines.limit else { throw ConnectionIssue.oversized }
        let socket: FileHandle
        switch transport {
        case .remote(let worker):
            do { try await worker.send(.string(String(decoding: bytes, as: UTF8.self))) }
            catch { throw WorkerError.unavailable }
            return
        case .local(let handle): socket = handle
        }
        bytes.append(10)
        try bytes.withUnsafeBytes { buffer in
            var offset = 0
            let deadline = ContinuousClock.now + .seconds(10)
            while offset < buffer.count {
                let written = Darwin.send(socket.fileDescriptor, buffer.baseAddress! + offset,
                                          buffer.count - offset, MSG_DONTWAIT)
                if written < 0 && errno == EINTR { continue }
                if written < 0 && errno == EAGAIN && ContinuousClock.now < deadline {
                    var slot = pollfd(fd: socket.fileDescriptor, events: Int16(POLLOUT), revents: 0)
                    if poll(&slot, 1, 100) >= 0 || errno == EINTR { continue }
                }
                guard written > 0 else { throw ConnectionIssue.disconnected }
                offset += written
            }
        }
    }
}
