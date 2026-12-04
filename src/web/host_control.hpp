#ifndef SOS_HOST_CONTROL_HPP
#define SOS_HOST_CONTROL_HPP
#include "common.hpp"
#include <functional>
#include <sys/types.h>
namespace sos::web {
class HostControl {
public:
    HostControl(net::io_context& io, const std::string& bind, const std::filesystem::path& credentials,
        std::filesystem::path state, std::filesystem::path helper, std::string version,
        std::function<void()> stop);
    net::awaitable<void> run();
    void childExited(pid_t child, int status);
    unsigned short port() const { return acceptor.local_endpoint().port(); }
private:
    net::awaitable<void> handle(Tcp::socket socket);
    Json status() const;
    net::io_context& io;
    ssl::context tls{ssl::context::tls_server};
    Tcp::acceptor acceptor;
    std::filesystem::path state, helper;
    std::string version;
    std::function<void()> stop;
    bool started = false;
    pid_t updater = 0;
    std::chrono::steady_clock::time_point created = std::chrono::steady_clock::now();
    std::size_t active = 0;
};
net::awaitable<Json> controlRequest(ssl::context& tls, std::string host,
    unsigned short port, Json request);
bool shutdownWebLaunchers();
bool updateActivating();
// Names the marker so an interrupted installation can be recovered manually.
std::string updateActivatingMessage();
}
#endif
