import Foundation
import Security

// Compare the authority as typed, not just the parts Foundation was able to parse.
func validatedAddress(_ input: String, scheme: String, paths: [String]) throws -> URLComponents {
    let value = input.trimmingCharacters(in: .whitespacesAndNewlines)
    let invalid = ConnectionIssue("Enter a valid \(scheme):// address without credentials, query or fragment.")
    guard !value.contains(where: { $0.isWhitespace || $0.isNewline || "@?#\\%|".contains($0) }),
          value.rangeOfCharacter(from: .controlCharacters) == nil,
          var parts = URLComponents(string: value, encodingInvalidCharacters: false),
          parts.scheme?.lowercased() == scheme, let host = parts.host?.lowercased(), !host.isEmpty,
          parts.user == nil, parts.password == nil, parts.query == nil, parts.fragment == nil,
          (1...65535).contains(parts.port ?? 443), paths.contains(parts.path) else { throw invalid }
    let authority = value.dropFirst(scheme.count + 3).prefix(while: { $0 != "/" }).lowercased()
    guard authority == host + (parts.port.map { ":\($0)" } ?? "") else { throw invalid }
    parts.scheme = scheme
    parts.host = host
    if scheme != "http", parts.port == 443 { parts.port = nil }
    return parts
}

struct PortalAccount: Codable, Equatable, Sendable {
    let origin: URL
    let username: String
    let renewable: Bool
    let webEnabled: Bool

    static func origin(_ address: String) throws -> URL {
        let value = address.trimmingCharacters(in: .whitespacesAndNewlines)
        var parts = try validatedAddress(value.contains("://") ? value : "https://" + value,
                                         scheme: "https", paths: ["", "/"])
        parts.path = ""
        guard let url = parts.url else { throw ConnectionIssue("Enter the portal's HTTPS origin.") }
        return url
    }

    var isValid: Bool {
        (try? Self.origin(origin.absoluteString)) == origin && !username.isEmpty &&
            username.rangeOfCharacter(from: .controlCharacters) == nil
    }
}

struct RemoteProfile: Identifiable, Codable, Equatable, Sendable {
    let name: String
    let endpoint: URL
    let portal: PortalAccount?
    var id: String {
        guard let portal else { return "direct:\(endpoint.absoluteString)" }
        return "managed:\(portal.origin.absoluteString)\n\(portal.username)\n\(endpoint.absoluteString)"
    }

    init(name: String, address: String, portal: PortalAccount? = nil) throws {
        guard portal?.isValid != false else { throw ConnectionIssue("Invalid portal account. Sign in again.") }
        self.portal = portal
        var parts = try validatedAddress(address, scheme: "wss", paths: ["", "/", "/sos"])
        parts.path = "/sos"
        guard let url = parts.url else { throw ConnectionIssue("Enter a wss:// daemon address ending in /sos.") }
        let label = name.trimmingCharacters(in: .whitespacesAndNewlines)
        self.name = label.isEmpty ? url.absoluteString : label
        endpoint = url
    }

    var isValid: Bool { (try? RemoteProfile(name: name, address: endpoint.absoluteString, portal: portal)) == self }
}

struct DaemonAccess: Codable, Sendable {
    let token: String
    let deviceKey: String?

    init(token: String, deviceKey: String? = nil) throws {
        func valid(_ text: String) -> Bool {
            text.utf8.count == 64 && text.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }
        }
        guard valid(token) else {
            throw ConnectionIssue("Enter the 64-character lowercase hexadecimal daemon token.")
        }
        if let deviceKey, !deviceKey.hasPrefix("sosm_") || !valid(String(deviceKey.dropFirst(5))) {
            throw ConnectionIssue("The portal returned an invalid device key. Sign in again.")
        }
        self.token = token
        self.deviceKey = deviceKey
    }
}

protocol AccessStore {
    func load(_ profile: RemoteProfile) throws -> DaemonAccess?
    func save(_ access: DaemonAccess, for profile: RemoteProfile) throws
    func remove(_ profile: RemoteProfile) throws
}

struct KeychainAccess: AccessStore {
    private func query(_ profile: RemoteProfile) -> [CFString: Any] {
        [kSecClass: kSecClassGenericPassword, kSecAttrService: "org.limpidd.sos.mac.connections",
         kSecAttrAccount: profile.id, kSecAttrSynchronizable: false]
    }

    private func check(_ status: OSStatus) throws {
        guard status == errSecSuccess else { throw ConnectionIssue("Cannot access the SOS Keychain entry. Unlock Keychain and retry.") }
    }

    func load(_ profile: RemoteProfile) throws -> DaemonAccess? {
        var request = query(profile)
        request[kSecReturnData] = true
        var result: CFTypeRef?
        let status = SecItemCopyMatching(request as CFDictionary, &result)
        if status == errSecItemNotFound { return nil }
        try check(status)
        guard let data = result as? Data, let saved = try? JSONDecoder().decode(DaemonAccess.self, from: data) else {
            throw ConnectionIssue("The saved credential is invalid. Add the connection again.")
        }
        return try DaemonAccess(token: saved.token, deviceKey: saved.deviceKey)
    }

    func save(_ access: DaemonAccess, for profile: RemoteProfile) throws {
        let key = query(profile)
        let value: [CFString: Any] = [kSecValueData: try JSONEncoder().encode(access),
                                      kSecAttrAccessible: kSecAttrAccessibleWhenUnlockedThisDeviceOnly]
        let status = SecItemUpdate(key as CFDictionary, value as CFDictionary)
        if status == errSecItemNotFound {
            try check(SecItemAdd(key.merging(value) { _, new in new } as CFDictionary, nil))
        } else { try check(status) }
    }

    func remove(_ profile: RemoteProfile) throws {
        let status = SecItemDelete(query(profile) as CFDictionary)
        if status != errSecItemNotFound { try check(status) }
    }
}

class NoRedirects: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping @Sendable (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}

func privateSession(delegate: NoRedirects = NoRedirects()) -> URLSession {
    let config = URLSessionConfiguration.ephemeral
    config.httpShouldSetCookies = false
    config.httpCookieStorage = nil
    config.urlCredentialStorage = nil
    config.urlCache = nil
    return URLSession(configuration: config, delegate: delegate, delegateQueue: nil)
}

enum WorkerError: LocalizedError {
    case rejected, unavailable, unsafe

    var errorDescription: String? {
        switch self {
        case .rejected: "The daemon rejected this token. Check its address and credentials."
        case .unavailable: "Cannot reach the remote daemon. Check its address and retry."
        case .unsafe: "Cannot verify this connection. Check the TLS certificate and use the final wss:// address."
        }
    }
}
