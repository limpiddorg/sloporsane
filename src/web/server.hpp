#ifndef SOS_WEB_SERVER_HPP
#define SOS_WEB_SERVER_HPP
#include "bridge.hpp"
#include <map>
namespace sos::web {
class WebServer {
public:
    WebServer(net::io_context& io, WebConfig config);
    net::awaitable<void> run();
    void shutdown();
private:
    net::awaitable<void> handle(Tcp::socket socket);
    void releaseAfterUnload(const std::string& identity, const std::shared_ptr<BrowserIntegration>& integration);
    net::io_context& io;
    WebConfig config;
    ssl::context tls{ssl::context::tls_client};
    Tcp::acceptor acceptor;
    std::map<std::string, std::shared_ptr<BrowserIntegration>> clients;
    std::size_t active = 0;
};
}
#endif
