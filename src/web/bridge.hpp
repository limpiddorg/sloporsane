#ifndef SOS_WEB_BRIDGE_HPP
#define SOS_WEB_BRIDGE_HPP
#include "common.hpp"
#include <deque>
#include <map>
#include <optional>
#include <set>

namespace sos::web {
struct RemoteDaemon {
    std::string host;
    std::string port;
    std::string token;
};
struct DevRemoteRoute {
    std::string host;
    std::string port;
    std::string connectHost;
    std::string connectPort;
    std::filesystem::path certificate;
    bool matches(const RemoteDaemon& remote) const {
        return port == remote.port && (host.starts_with('.') ? remote.host.ends_with(host) : remote.host == host);
    }
};
struct WebConfig {
    std::filesystem::path credentials;
    std::filesystem::path assets;
    std::string origin;
    std::string workspace;
    std::string relayHost;
    unsigned short relayPort;
    std::string bind = "0.0.0.0";
    unsigned short port = 8000;
    unsigned short controlPort = 0;
    // A page unload may be a reload: keep its integration briefly for the same tab.
    std::chrono::milliseconds unloadGrace = 10s;
    std::string launchId = {};
    std::optional<DevRemoteRoute> devRemote{};
    std::filesystem::path managedSocket{};
};
// Typed projections of the protocol fields owned by the bridge. The remaining
// daemon document is retained verbatim for forwarding, never used as local state.
struct BridgeInfo {
    bool executing = false;
    bool autoPlanning = false;
    bool implementationView = false;
    std::string discussionId;
    std::string serialized = "{}";
    std::chrono::steady_clock::time_point sendDeadline{};
};
struct BridgeSession {
    std::string id;
    std::string serialized;
};
struct BridgePrompt {
    std::string id;
    std::string serialized;
};
struct BridgeImplementation {
    bool running;
    std::string serialized;
};
struct BridgeSummary {
    std::string kind, requestId;
    bool automatic;
    int attempt, limit;
};
struct BridgeRetry {
    int attempt, limit;
    std::int64_t until;
};
struct BridgeAuthorization {
    std::string id, url, instructions;
};
struct BridgeMcpAuthorization {
    std::string name, identity, url, instructions;
};
class Browser : public std::enable_shared_from_this<Browser> {
public:
    explicit Browser(Tcp::socket socket);
    net::awaitable<void> accept(const http::request<http::string_body>& request);
    net::awaitable<std::string> receive();
    void send(std::string text);
    void stop(std::string_view reason = "Browser disconnected");
    bool active() const { return websocket.is_open() && !stopped; }
private:
    net::awaitable<void> pump();
    ws::stream<beast::tcp_stream> websocket;
    net::steady_timer deadline;
    std::deque<std::string> queue;
    std::size_t bytes = 0;
    bool writing = false, stopped = false;
};
class BrowserIntegration : public std::enable_shared_from_this<BrowserIntegration> {
public:
    BrowserIntegration(net::io_context& io, ssl::context& tls, const WebConfig& config,
        std::optional<RemoteDaemon> remote = {});
    net::awaitable<void> start();
    void attach(std::shared_ptr<Browser> browser);
    void detach(const std::shared_ptr<Browser>& browser);
    void request(Json value);
    bool servesFiles(std::string_view key) const;
    net::awaitable<Json> fileChunk(const std::string& sessionId, const std::string& path, std::uint64_t offset);
    void release();
    void stop(std::string_view reason = "Daemon integration closed");
    bool closed = false, occupied = false;
    std::shared_ptr<net::steady_timer> pendingRelease;
private:
    net::awaitable<Json> receive();
    net::awaitable<void> listen();
    net::awaitable<void> write();
    void send(Json value);
    Json observe(Json event);
    bool obsoleteTransfer(const Json& event);
    void restore();
    Json live() const;
    // The local relay uses the underlying TLS stream directly for JSONL.
    ws::stream<Tls> daemon;
    Unix::socket local;
    const WebConfig& config;
    const std::optional<RemoteDaemon> remote;
    std::string buffer;
    std::deque<std::string> outgoing;
    std::size_t queuedBytes = 0;
    bool writing = false, releasing = false;
    std::shared_ptr<Browser> browser;
    BridgeInfo info;
    std::optional<BridgeSession> session;
    std::optional<BridgePrompt> permission, question;
    std::optional<BridgeImplementation> implementation;
    std::optional<BridgeSummary> summary;
    std::optional<BridgeRetry> retry;
    std::optional<BridgeAuthorization> providerAuthorization;
    std::optional<BridgeMcpAuthorization> mcpAuthorization;
    std::string mcpAuthorizationRequest, providerAuthorizationRequest;
    // Older daemons acknowledge questions by request identity only.
    std::optional<std::pair<std::string, std::string>> questionReply;
    std::set<std::string> transfers, obsoleteTransfers;
    std::string restoreRequest;
    std::string fileKey;
    struct FileRead { net::steady_timer timeout; Json result; };
    std::map<std::string, FileRead> fileReads;
    std::uint64_t nextRead = 0;
    // Daemon-reported idle workspace, such as a selected worktree; the launch workspace until reported.
    std::string workspace;
    std::uint64_t restores = 0;
    bool restorePending = false;
    bool running = false;
    bool hasQueuedMessage = false;
    std::int64_t startedAt = 0;
    std::string executionRequest;
};
}
#endif
