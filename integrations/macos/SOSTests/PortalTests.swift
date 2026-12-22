import Foundation
import Testing
@testable import SOS

actor PortalFixture {
    static let origin = "https://portal.example.test"
    static let worker = "wss://worker.example.test/sos"
    static let token = String(repeating: "a", count: 64)
    static let device = "sosm_" + String(repeating: "d", count: 64)
    static let cookie = "__Host-sos=test==.signed"
    static let login = [(200, #"{"password":true}"#), (204, "")]
    static func dashboard(_ worker: String = worker, state: String = "Ready", vm: String = "Ready") -> (Int, String) {
        (200, """
        {"account":"alice","csrf":"test-csrf","status":"\(state)","vm_status":"\(vm)","endpoint":"\(worker)","webapp_enabled":true}
        """)
    }
    static let issue = (201, "{\"token\":\"\(token)\",\"device_key\":\"\(device)\"}")
    private var replies: [(Int, String)]
    private(set) var requests: [URLRequest] = []
    init(_ replies: [(Int, String)]) { self.replies = replies }
    nonisolated var client: PortalClient { PortalClient { try await self.respond($0) } }

    private func respond(_ request: URLRequest) throws -> (Data, HTTPURLResponse) {
        requests.append(request)
        guard !replies.isEmpty, let url = request.url else { throw URLError(.badServerResponse) }
        let (status, body) = replies.removeFirst()
        let headers = url.path == "/api/auth/login" ? ["Set-Cookie": Self.cookie + "; Path=/; Secure; HttpOnly"] : [:]
        let response = try #require(HTTPURLResponse(url: url, statusCode: status, httpVersion: nil, headerFields: headers))
        return (Data(body.utf8), response)
    }
}

private typealias Fixture = PortalFixture
private func form(_ request: URLRequest) -> String { String(decoding: request.httpBody ?? Data(), as: UTF8.self) }

@Test func issueRenewAndRevokeDevice() async throws {
    let next = String(repeating: "b", count: 64)
    let ready = "{\"status\":\"Ready\",\"token\":\"\(next)\",\"endpoint\":\"\(Fixture.worker)\"}"
    let fixture = Fixture(Fixture.login + [Fixture.dashboard(state: "Stopped"), (204, ""), Fixture.dashboard(),
                                          Fixture.issue, (200, ready), (204, "")])
    let client = fixture.client
    let pairing = try await client.pair(address: " Portal.Example.Test:443/ ", username: "Alice", password: "pass&word+")
    #expect(pairing.profile.portal?.username == "alice")
    #expect(pairing.access.token == Fixture.token && pairing.access.deviceKey == Fixture.device)
    let direct = try RemoteProfile(name: "Alice", address: Fixture.worker)
    #expect(direct.id != pairing.profile.id)
    let renewed = try await client.renew(pairing)
    #expect(renewed.token == next && renewed.deviceKey == Fixture.device)
    try await client.revoke(pairing)
    let requests = await fixture.requests
    try #require(requests.map { $0.url?.path } == ["/api/auth", "/api/auth/login", "/api/daemon", "/actions/start",
                                                   "/api/daemon", "/actions/issue", "/api/mobile/connect", "/api/mobile/revoke"])
    #expect(form(requests[1]).contains("password=pass%26word%2B"))
    #expect(form(requests[3]) == "csrf=test-csrf")
    #expect(form(requests[5]) == "csrf=test-csrf&expires_in=30&mobile=1&name=SOS%20Mac")
    for (index, request) in requests.enumerated() {
        #expect(request.value(forHTTPHeaderField: "Origin") == Fixture.origin)
        #expect(request.value(forHTTPHeaderField: "Cookie") == ((2...5).contains(index) ? Fixture.cookie : nil))
        #expect(request.value(forHTTPHeaderField: "Authorization") == (index >= 6 ? "Bearer " + Fixture.device : nil))
        if index >= 6 { #expect(form(request) == "username=alice") }
    }
    let metadata = String(decoding: try JSONEncoder().encode(pairing.profile), as: UTF8.self)
    for secret in [Fixture.token, Fixture.device, Fixture.cookie, "pass&word+", "test-csrf"] {
        #expect(!metadata.contains(secret))
    }
}

@Test func refuseRevokedChangedOrUnavailableWorker() async throws {
    let fixed = Fixture(Fixture.login + [Fixture.dashboard(), (201, "{\"token\":\"\(Fixture.token)\"}")])
    let legacy = try await fixed.client.pair(address: Fixture.origin, username: "alice", password: "fixture")
    #expect(legacy.profile.portal?.renewable == false && legacy.access.deviceKey == nil)
    await #expect(throws: ConnectionIssue.self) { _ = try await fixed.client.renew(legacy) }
    try await fixed.client.revoke(legacy)
    #expect(await fixed.requests.count == 4)

    let fixture = Fixture(Fixture.login + [Fixture.dashboard(), Fixture.issue, (401, ""),
        (200, "{\"status\":\"Ready\",\"token\":\"\(Fixture.token)\",\"endpoint\":\"wss://other.test/sos\"}")])
    let pairing = try await fixture.client.pair(address: Fixture.origin, username: "alice", password: "fixture")
    for _ in 0..<2 { await #expect(throws: ConnectionIssue.self) { _ = try await fixture.client.renew(pairing) } }
    #expect(await fixture.requests.count == 6)
    for reply in [Fixture.dashboard(state: "Stopped", vm: "Stopped"), (200, #"{"account":"bob","csrf":"t"}"#)] {
        let blocked = Fixture(Fixture.login + [reply])
        await #expect(throws: ConnectionIssue.self) {
            _ = try await blocked.client.pair(address: Fixture.origin, username: "alice", password: "fixture")
        }
        #expect(await blocked.requests.count == 3)
    }
}

@Test func portalDoesNotRedirectOrReplayLogin() async throws {
    for address in ["http://portal.test", "portal.test:0", "alice@portal.test", "portal.test/dashboard", "portal.test?token=x"] {
        #expect(throws: ConnectionIssue.self) { _ = try PortalAccount.origin(address) }
    }
    for code in [401, 307] {
        let fixture = Fixture([Fixture.login[0], (code, "sensitive response")])
        do {
            _ = try await fixture.client.pair(address: Fixture.origin, username: "alice", password: "fixture")
            Issue.record("Unexpected sign-in")
        } catch { #expect(!error.localizedDescription.contains("sensitive response")) }
        #expect(await fixture.requests.count == 2)
    }
}
