import Darwin
import Foundation
import Testing
@testable import SOS

@Test func boundedLinesSurviveReadBoundaries() throws {
    var lines = JSONLines()
    var result = [Data]()
    try lines.append(Data("{\"a\":".utf8)) { result.append($0) }
    try lines.append(Data("1}\n{}\n".utf8)) { result.append($0) }
    #expect(result == [Data("{\"a\":1}".utf8), Data("{}".utf8)])
    try lines.append(Data(repeating: 65, count: JSONLines.limit - 1)) { _ in Issue.record("Incomplete line") }
    #expect(throws: ConnectionIssue.self) {
        try lines.append(Data([65])) { _ in Issue.record("Oversized line") }
    }
}

private func pair() throws -> (DaemonConnection, FileHandle) {
    var sockets: [Int32] = [-1, -1]
    try #require(socketpair(AF_UNIX, SOCK_STREAM, 0, &sockets) == 0)
    var timeout = timeval(tv_sec: 5, tv_usec: 0)
    try #require(setsockopt(sockets[1], SOL_SOCKET, SO_RCVTIMEO, &timeout,
                            socklen_t(MemoryLayout<timeval>.size)) == 0)
    return try (DaemonConnection(socket: FileHandle(fileDescriptor: sockets[0], closeOnDealloc: true)),
                FileHandle(fileDescriptor: sockets[1], closeOnDealloc: true))
}

private func request(_ socket: FileHandle) throws -> [String: String] {
    var line = Data()
    while let byte = try socket.read(upToCount: 1)?.first, byte != 10 { line.append(byte) }
    return try JSONDecoder().decode([String: String].self, from: line)
}

@Test func configureAndAnswerHeartbeats() async throws {
    let (client, peer) = try pair()
    let (ready, output) = AsyncStream<ConnectedWorkspace>.makeStream()
    let session = Task {
        defer { output.finish() }
        try await client.run(folder: URL(filePath: "/workspace")) { output.yield($0) }
    }
    defer { session.cancel() }
    try peer.write(contentsOf: Data("""
        {"type":"daemon.ready","protocolVersion":7,"info":{"session_watch":true}}
        {"type":"integration.ping","pingId":"test"}

        """.utf8))
    let configure = try request(peer)
    #expect(configure["kind"] == "macos" && configure["mode"] == "sane")
    #expect(configure["workspace"] == "/workspace" && configure["type"] == "integration.configure")
    let id = try #require(configure["requestId"])
    #expect(try request(peer) == ["type": "integration.pong", "pingId": "test"])
    try peer.write(contentsOf: Data("""
        {"type":"request.failed","requestId":"unrelated"}
        {"type":"integration.configured","requestId":"\(id)","workspace":"/workspace","mode":"sane"}

        """.utf8))
    let workspace = await ready.first { _ in true }
    #expect(workspace?.capabilities == ["session_watch"])
    session.cancel()
    _ = await session.result
    #expect(try request(peer) == ["type": "integration.close"])
}

@Test(arguments: ["{\"type\":\"daemon.ready\",\"protocolVersion\":6}", "{\"type\":\"daemon.unavailable\"}"])
func rejectLiveDaemonBeforeSendingWorkspace(greeting: String) async throws {
    let (client, peer) = try pair()
    try peer.write(contentsOf: Data((greeting + "\n").utf8))
    await #expect(throws: ConnectionIssue.self) {
        try await client.run(folder: URL(filePath: "/workspace")) { _ in Issue.record("Unexpected connection") }
    }
    #expect(try peer.read(upToCount: 1) == nil)
}
