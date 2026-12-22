import Foundation

struct Pairing: Sendable {
    let profile: RemoteProfile
    let access: DaemonAccess
}

struct PortalClient: Sendable {
    typealias Progress = @Sendable (String) async -> Void
    typealias Send = @Sendable (URLRequest) async throws -> (Data, HTTPURLResponse)
    private let send: Send

    init(send: @escaping Send) { self.send = send }

    init(session: URLSession) {
        send = { request in
            let (data, response) = try await session.data(for: request)
            guard let http = response as? HTTPURLResponse, http.url == request.url else { throw URLError(.badServerResponse) }
            return (data, http)
        }
    }

    private struct Reply: Decodable {
        let password: Bool?
        let csrf: String?
        let account: String?
        let endpoint: String?
        let status: String?
        let vm_status: String?
        let webapp_enabled: Bool?
        let reset_pending: Bool?
        let volume: String?
        let token: String?
        let device_key: String?
        var cookie: String?
    }

    private func call(_ origin: URL, _ path: String, form: [String: String] = [:],
                      cookie: String? = nil, device: String? = nil) async throws -> Reply {
        var request = URLRequest(url: origin.appending(path: path), timeoutInterval: 15)
        request.setValue(origin.absoluteString, forHTTPHeaderField: "Origin")
        request.setValue(cookie, forHTTPHeaderField: "Cookie")
        if let device { request.setValue("Bearer \(device)", forHTTPHeaderField: "Authorization") }
        if !form.isEmpty {
            func escape(_ value: String) -> String {
                value.addingPercentEncoding(withAllowedCharacters: .alphanumerics.union(CharacterSet(charactersIn: "-._~"))) ?? ""
            }
            request.httpMethod = "POST"
            request.setValue("application/x-www-form-urlencoded", forHTTPHeaderField: "Content-Type")
            request.httpBody = Data(form.sorted { $0.key < $1.key }.map { "\($0.key)=\(escape($0.value))" }.joined(separator: "&").utf8)
        }
        let data: Data, response: HTTPURLResponse
        do { (data, response) = try await send(request) }
        catch {
            try Task.checkCancellation()
            throw ConnectionIssue("Cannot contact the portal. Check its address and TLS certificate.")
        }
        switch response.statusCode {
        case 200...299: break
        case 300...399: throw ConnectionIssue("Redirects are not allowed. Enter the final HTTPS portal address.")
        case 401 where path == "api/mobile/revoke": break // Already revoked.
        case 401, 403:
            if device != nil { throw ConnectionIssue("Device access expired or was revoked. Sign in again.") }
            throw ConnectionIssue(path == "api/auth/login" ? "Incorrect username or password." : "Portal session expired. Sign in again.")
        case 404: throw ConnectionIssue("Check the portal address and that password sign-in is enabled.")
        case 409: throw ConnectionIssue(path == "actions/issue" ? "Check the key limit in the portal." : "Check VM and daemon status in the portal, then retry.")
        case 429: throw ConnectionIssue("Too many requests. Try again later.")
        default: throw ConnectionIssue("The portal could not complete this request. Try again later.")
        }
        let empty = response.statusCode == 204 || path == "api/mobile/revoke"
        guard var reply = try? JSONDecoder().decode(Reply.self, from: empty ? Data("{}".utf8) : data) else {
            throw ConnectionIssue("Unexpected portal response. Check its address and version.")
        }
        reply.cookie = nil
        if path == "api/auth/login", let header = response.value(forHTTPHeaderField: "Set-Cookie") {
            let cookies = HTTPCookie.cookies(withResponseHeaderFields: ["Set-Cookie": header], for: origin)
                .filter { $0.name == "__Host-sos" && $0.isSecure && $0.path == "/" && !$0.value.isEmpty }
            if cookies.count == 1 { reply.cookie = "__Host-sos=" + cookies[0].value }
        }
        return reply
    }

    private func checkState(_ reply: Reply) throws -> Bool {
        guard reply.reset_pending != true, reply.volume != "Deleting" else {
            throw ConnectionIssue("The daemon volume is being deleted. Check the portal.")
        }
        if reply.vm_status == "Starting" { return false }
        guard reply.vm_status == nil || reply.vm_status == "Ready" else {
            throw ConnectionIssue("The VM is not running. Check or start it in the portal.")
        }
        switch reply.status {
        case "Ready": return true
        case "Starting", "Stopping", "Stopped": return false
        default: throw ConnectionIssue("The daemon is unavailable. Check the portal.")
        }
    }

    private func waitForWorker(until deadline: ContinuousClock.Instant, progress: Progress) async throws {
        guard ContinuousClock.now < deadline else { throw ConnectionIssue("The daemon is still starting. Retry shortly.") }
        await progress("Waiting for the daemon…")
        try await Task.sleep(for: .seconds(2))
    }

    func pair(address: String, username: String, password: String, progress: Progress = { _ in }) async throws -> Pairing {
        let origin = try PortalAccount.origin(address)
        let name = username.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !name.isEmpty, !password.isEmpty else { throw ConnectionIssue("Enter your username and password.") }
        guard try await call(origin, "api/auth").password == true else {
            throw ConnectionIssue("This portal does not support password sign-in.")
        }
        let login = try await call(origin, "api/auth/login", form: ["username": name, "password": password])
        guard let cookie = login.cookie else { throw ConnectionIssue("The portal did not return a secure sign-in session.") }
        let deadline = ContinuousClock.now + .seconds(120)
        var started = false
        while true {
            try Task.checkCancellation()
            let dashboard = try await call(origin, "api/daemon", cookie: cookie)
            guard let account = dashboard.account, account.caseInsensitiveCompare(name) == .orderedSame,
                  let csrf = dashboard.csrf, !csrf.isEmpty else { throw ConnectionIssue("The portal returned an invalid account or session.") }
            let profile = try RemoteProfile(name: "\(account) (\(origin.host() ?? "portal"))", address: dashboard.endpoint ?? "")
            if try checkState(dashboard) {
                await progress("Pairing this Mac…")
                try Task.checkCancellation()
                // Let an in-flight issuance finish even on cancellation so the caller
                // can revoke the unused key. Never retry this mutation or the login.
                let issued = try await Task {
                    try await call(origin, "actions/issue", form: ["name": "SOS Mac", "csrf": csrf,
                        "mobile": "1", "expires_in": "30"], cookie: cookie)
                }.value
                let access = try DaemonAccess(token: issued.token ?? "", deviceKey: issued.device_key)
                let portal = PortalAccount(origin: origin, username: account, renewable: access.deviceKey != nil,
                                           webEnabled: dashboard.webapp_enabled == true)
                return try Pairing(profile: RemoteProfile(name: profile.name, address: profile.endpoint.absoluteString, portal: portal),
                                   access: access)
            }
            if dashboard.status == "Stopped", dashboard.vm_status != "Starting" {
                guard !started else { throw ConnectionIssue("The daemon did not start. Check the portal.") }
                started = true
                _ = try await call(origin, "actions/start", form: ["csrf": csrf], cookie: cookie)
            }
            try await waitForWorker(until: deadline, progress: progress)
        }
    }

    func renew(_ pairing: Pairing, progress: Progress = { _ in }) async throws -> DaemonAccess {
        guard let portal = pairing.profile.portal, let device = pairing.access.deviceKey else {
            throw ConnectionIssue("This key cannot renew. Sign in again.")
        }
        let deadline = ContinuousClock.now + .seconds(120)
        while true {
            try Task.checkCancellation()
            let reply = try await call(portal.origin, "api/mobile/connect", form: ["username": portal.username], device: device)
            guard reply.endpoint == pairing.profile.endpoint.absoluteString,
                  reply.account == nil || reply.account == portal.username else {
                throw ConnectionIssue("The portal's account or daemon changed. Pair again.")
            }
            if try checkState(reply) { return try DaemonAccess(token: reply.token ?? "", deviceKey: device) }
            try await waitForWorker(until: deadline, progress: progress)
        }
    }

    func revoke(_ pairing: Pairing) async throws {
        guard let portal = pairing.profile.portal, let device = pairing.access.deviceKey else { return }
        _ = try await call(portal.origin, "api/mobile/revoke", form: ["username": portal.username], device: device)
    }
}
