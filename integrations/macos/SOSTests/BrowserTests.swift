import Foundation
import Testing
@testable import SOS

@Test @MainActor func onlyExplicitStandaloneWebLinksOpen() throws {
    let defaults = MemoryDefaults()
    var opened: [URL] = []
    let links = BrowserLinks(defaults: defaults, socket: "/tmp/sosd.sock") { opened.append($0); return true }
    let local = Destination.local(URL(filePath: "/workspace"))
    let remote = Destination.remote(try RemoteProfile(name: "Work", address: PortalFixture.worker))
    links.open(.webApp, for: local)
    links.open(.portal, for: remote)
    #expect(opened.isEmpty && links.errorMessage != nil)
    for input in ["file:///tmp", "wss://host/sos", "http://example.test:8000", "http://127.0.0.1.evil.test:8000",
                  "https://user:secret@web.test/", "https://web.test/?token=abc", "https://web.test/#secret", "https://web.test/key"] {
        links.associate(input, with: local)
        #expect(links.destination(.webApp, for: local) == nil)
    }
    links.associate("http://127.0.0.1:8000", with: local)
    links.associate("https://web.test/", with: remote)
    let restored = BrowserLinks(defaults: defaults, socket: "/tmp/another.sock") { opened.append($0); return true }
    #expect(restored.destination(.webApp, for: local) == nil)
    #expect(links.destination(.webApp, for: .local(URL(filePath: "/other"))) == nil)
    links.open(.webApp, for: local)
    restored.open(.webApp, for: remote)
    #expect(opened.map(\.absoluteString) == ["http://127.0.0.1:8000/", "https://web.test/"])
    links.associate(nil, with: local)
    #expect(links.destination(.webApp, for: local) == nil)
}

@Test @MainActor func managedHandoffUsesOnlyPortalRoutes() async throws {
    let fixture = PortalFixture(PortalFixture.login + [PortalFixture.dashboard(), PortalFixture.issue])
    let pair = try await fixture.client.pair(address: PortalFixture.origin, username: "alice", password: "fixture")
    var opened: [String] = []
    let links = BrowserLinks(defaults: MemoryDefaults()) { opened.append($0.absoluteString); return opened.count > 1 }
    let target = Destination.remote(pair.profile)
    let current = ActiveWorkspace(id: UUID(), target: target, workspace: ConnectedWorkspace(path: "/work/secret", capabilities: []))
    let instructions = links.instructions(for: current)
    #expect(instructions.contains(PortalFixture.worker) && instructions.contains("/work/secret") && instructions.contains("alice"))
    links.associate("https://other.test", with: target)
    links.open(.webApp, for: target)
    #expect(links.errorMessage != nil)
    links.open(.webApp, for: target)
    #expect(links.errorMessage == nil)
    links.open(.portal, for: target)
    let origin = PortalFixture.origin
    #expect(opened == [origin + "/webapp/", origin + "/webapp/", origin])
    let account = PortalAccount(origin: try PortalAccount.origin(origin), username: "alice", renewable: true, webEnabled: false)
    let disabled = try RemoteProfile(name: "Managed", address: PortalFixture.worker, portal: account)
    links.open(.webApp, for: .remote(disabled))
    links.openPortal(address: "https://user:secret@portal.test")
    #expect(opened.count == 3 && links.errorMessage != nil)
}
