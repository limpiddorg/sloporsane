#ifndef SOS_WEB_SERVER_HPP
#define SOS_WEB_SERVER_HPP
#include "bridge.hpp"
#include <map>
#include <set>
namespace sos::web {
class WebServer {
public:
    WebServer(net::io_context& io, WebConfig config);
    net::awaitable<void> run();
    void shutdown();
private:
    net::awaitable<void> handle(Tcp::socket socket);
    net::awaitable<void> workspaceFile(beast::tcp_stream& stream, const http::request<http::string_body>& request);
    net::awaitable<void> switchDaemon(beast::tcp_stream& stream, const http::request<http::string_body>& request);
    ssl::context& daemonTls(const std::optional<RemoteDaemon>& target);
    void releaseAfterUnload(const std::string& identity, const std::shared_ptr<BrowserIntegration>& integration);
    net::io_context& io;
    WebConfig config;
    ssl::context tls{ssl::context::tls_client};
    ssl::context remoteTls{ssl::context::tls_client};
    ssl::context devTls{ssl::context::tls_client};
    Tcp::acceptor acceptor;
    std::map<std::string, std::shared_ptr<BrowserIntegration>> clients;
    std::map<std::string, RemoteDaemon> remoteTargets;
    std::set<std::string> switching;
    bool remoteTrustReady = false;
    std::size_t active = 0;
};
}
#endif
