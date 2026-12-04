#ifndef SOS_WEB_RELAY_HPP
#define SOS_WEB_RELAY_HPP
#include "common.hpp"
namespace sos::web {
struct RelayConfig {
    std::filesystem::path credentials;
    std::string socket;
    std::filesystem::path daemon;
    std::string bind = "127.0.0.1";
    unsigned short port = 0;
};
class Relay {
public:
    Relay(net::io_context& io, RelayConfig config);
    net::awaitable<void> run();
    unsigned short port() const { return acceptor.local_endpoint().port(); }
private:
    net::io_context& io;
    RelayConfig config;
    ssl::context tls{ssl::context::tls_server};
    Tcp::acceptor acceptor;
    std::size_t active = 0;
};
}
#endif
