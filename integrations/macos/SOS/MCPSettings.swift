import SwiftUI

struct MCPServer: Identifiable {
    let name: String
    let scope: String
    let id: String
    let trusted: Bool
    let state: String
    let config: WireValue
    let status: String
    var enabled: Bool { config.bool("enabled") }
    var connected: Bool { state == "connected" }
    var fields: [String: WireValue] { ["name": .string(name), "identity": .string(id)] }
    var stateLabel: String {
        switch state {
        case "needs_trust": "Needs approval"
        case "needs_auth": "Needs sign-in"
        case "connecting": "Connecting…"
        default: state.capitalized
        }
    }

    init?(_ row: WireValue) {
        guard let config = row["config"], !row.string("identity").isEmpty, !row.string("name").isEmpty else { return nil }
        name = row.string("name")
        scope = row.string("scope")
        id = row.string("identity")
        trusted = row.bool("trusted")
        state = row.string("state")
        self.config = config
        let count = row["tool_count"]?.integer ?? 0
        status = state == "connected" ? "\(count) \(count == 1 ? "tool" : "tools")" : row.string("error")
    }

    var review: String? {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.prettyPrinted, .sortedKeys, .withoutEscapingSlashes]
        guard let data = try? encoder.encode(config) else { return nil }
        return String(decoding: data, as: UTF8.self)
    }
}

enum MCPChallenge {
    case review(MCPServer), token(MCPServer)
}

extension EnvironmentControls {
    func loadMCPs() async throws {
        let response = try await ask("mcp.list")
        updateServers(response)
    }

    func observeMCPs() async {
        while !Task.isCancelled {
            do { try await Task.sleep(for: .milliseconds(1500)) } catch { return }
            guard NSApp.isActive, !busy, challenge == nil, section == .mcps else { continue }
            let revision = operationRevision
            do {
                let event = try await peer.control("mcp.list")
                guard !Task.isCancelled, revision == operationRevision, challenge == nil, section == .mcps else { continue }
                updateServers(event)
            } catch {
                if !Task.isCancelled, revision == operationRevision { self.error = error.localizedDescription }
                return
            }
        }
    }

    private func updateServers(_ event: WireValue) {
        servers = event["servers"]?.items.compactMap(MCPServer.init) ?? []
        let issues = event["issues"]?.items.map { $0.string("message") } ?? []
        notice = issues.isEmpty ? event["notice"]?.text : issues.joined(separator: "\n")
    }

    func reviewed(_ target: MCPServer) throws -> MCPServer {
        guard let server = servers.first(where: { $0.id == target.id && $0.scope == target.scope && $0.name == target.name })
        else { throw ConnectionIssue("MCP configuration changed. Review it again before connecting.") }
        return server
    }

    @discardableResult
    func changeServer(_ target: MCPServer, _ type: String, _ extra: [String: WireValue] = [:]) async throws -> MCPServer {
        _ = try reviewed(target)
        let event = try await ask(type, target.fields.merging(extra) { original, _ in original })
        updateServers(event)
        return try reviewed(target)
    }

    func connectServer(_ server: MCPServer, approved: Bool = false, token: String? = nil) {
        if !server.trusted && !approved { challenge = .review(server); return }
        challenge = nil
        run(cancelWith: "mcp.cancel") { [self] in
            if approved { try await changeServer(server, "mcp.trust", ["accepted": .boolean(true)]) }
            guard try reviewed(server).trusted else { throw ConnectionIssue("MCP configuration is not approved.") }
            if let token { try await changeServer(server, "mcp.token", ["token": .string(token)]) }
            let current = try await changeServer(server, "mcp.connect")
            guard current.state == "needs_auth", token == nil else { return }
            switch current.config.string("authentication") {
            case "token": challenge = .token(current)
            case "auto", "oauth", "":
                guard local else { throw ConnectionIssue("Authorize this MCP server on the daemon host.") }
                let start = try await ask("mcp.oauth_start", current.fields)
                do {
                    authorization = try AuthorizationPage(start)
                    let deadline = ContinuousClock.now + .seconds(600)
                    while true {
                        try await Task.sleep(for: .seconds(1))
                        guard ContinuousClock.now < deadline else { throw ConnectionIssue("MCP authorization expired.") }
                        let result = try await ask("mcp.oauth_poll")
                        if result.string("type") == "mcp.oauth_pending" { continue }
                        guard result.string("type") == "mcp.listed" else { throw ConnectionIssue.invalidFrame }
                        updateServers(result)
                        break
                    }
                } catch {
                    if !Task.isCancelled { _ = try? await peer.control("mcp.cancel") }
                    authorization = nil
                    throw error
                }
                authorization = nil
                try await changeServer(current, "mcp.connect")
            default: throw ConnectionIssue("Check the authentication method in mcps.json.")
            }
        }
    }
}

struct MCPSettings: View {
    let controls: EnvironmentControls
    @State private var selection: String?

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("Edit servers in .sos/mcps.json or $XDG_CONFIG_HOME/sos/mcps.json.")
                .foregroundStyle(.secondary).textSelection(.enabled)
            List(controls.servers, selection: $selection) { server in
                VStack(alignment: .leading, spacing: 8) {
                    HStack(spacing: 12) {
                        Text(server.name).bold().lineLimit(2).truncationMode(.middle).help(server.name)
                        Spacer()
                        Text(server.stateLabel).frame(width: 128, alignment: .leading)
                        Text(server.enabled ? "Enabled" : "Disabled").frame(width: 72, alignment: .trailing)
                    }
                    HStack(spacing: 8) {
                        Text(server.scope.capitalized).foregroundStyle(.secondary)
                        if !server.status.isEmpty {
                            Text(server.status).foregroundStyle(server.state == "failed" ? Color.slop : Color.secondary)
                                .lineLimit(server.id == selection ? nil : 1).help(server.status)
                        }
                    }
                }.padding(.vertical, 8).tag(server.id)
            }
            .accessibilityLabel("MCP servers").frame(minHeight: 80)
            .overlay {
                if controls.servers.isEmpty && !controls.busy { Text("No configured servers").foregroundStyle(.secondary) }
            }
            .onChange(of: controls.servers.map(\.id), initial: true) { _, ids in
                if !ids.contains(selection ?? "") { selection = ids.first }
            }
            if let server = controls.servers.first(where: { $0.id == selection }) {
                HStack(spacing: 12) {
                    Button(server.connected ? "Disconnect" : "Connect") {
                        if server.connected { controls.run { try await controls.changeServer(server, "mcp.disconnect") } }
                        else { controls.connectServer(server) }
                    }.disabled(server.state == "connecting").keyboardShortcut(.defaultAction)
                    Button(server.enabled ? "Disable" : "Enable") {
                        controls.run { try await controls.changeServer(server, "mcp.enable", ["enabled": .boolean(!server.enabled)]) }
                    }
                }
            }
            Text("Choices apply globally by server name. Disable hides tools without disconnecting or stopping active calls.")
                .foregroundStyle(.secondary)
        }
        .task { await controls.observeMCPs() }
        .sheet(isPresented: Binding(get: { controls.challenge != nil }, set: { if !$0 { controls.challenge = nil } })) {
            if let challenge = controls.challenge { MCPReview(controls: controls, challenge: challenge) }
        }
    }
}

private struct MCPReview: View {
    let controls: EnvironmentControls
    let challenge: MCPChallenge
    @State private var token = ""

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            switch challenge {
            case .review(let server):
                let config = server.review
                PanelTitle("Approve MCP configuration")
                Text("Review this exact configuration before connecting. Local programs run with your privileges.")
                ScrollView {
                    VStack(alignment: .leading, spacing: 12) {
                        Text("\(server.scope.capitalized) / \(server.name)").bold()
                        if let config { Text(verbatim: config).font(.system(.body, design: .monospaced)) }
                        else { Text("Cannot display this configuration. Cancel and check mcps.json.").foregroundStyle(Color.slop) }
                    }.textSelection(.enabled).frame(maxWidth: .infinity, alignment: .leading).padding(12)
                }.background(Color.readingSurface, in: RoundedRectangle(cornerRadius: 8))
                HStack {
                    cancel
                    Spacer()
                    Button("Approve and Connect") { controls.connectServer(server, approved: true) }
                        .buttonStyle(.borderedProminent).disabled(config == nil)
                }
            case .token(let server):
                PanelTitle("MCP bearer token")
                ScrollView {
                    VStack(alignment: .leading, spacing: 8) {
                        Text("\(server.scope.capitalized) / \(server.name)").bold()
                        Text(server.config.string("url")).foregroundStyle(.secondary)
                    }.textSelection(.enabled).frame(maxWidth: .infinity, alignment: .leading)
                }
                SecureField("Bearer token", text: $token)
                Text("The token stays on the daemon host, separate from the server configuration.").foregroundStyle(.secondary)
                HStack {
                    cancel
                    Spacer()
                    Button("Save Token and Connect") {
                        controls.connectServer(server, token: token)
                        token = ""
                    }.buttonStyle(.borderedProminent).disabled(token.isEmpty)
                }
            }
        }.settingsPanel(width: 520, height: 420).onDisappear { token = "" }
    }

    private var cancel: some View {
        Button("Cancel", role: .cancel) { controls.challenge = nil }.keyboardShortcut(.cancelAction)
    }
}
