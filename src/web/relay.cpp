#include "relay.hpp"
#include "credentials.hpp"
#include "launch.hpp"
#include <agent-runtime/common/path_resolution.hpp>
#include <array>
#include <cerrno>
#include <csignal>
#include <fcntl.h>
#include <sys/file.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

namespace sos::web {
namespace {
struct Descriptor {
    int value;
    ~Descriptor() { if (value >= 0) ::close(value); }
};
net::awaitable<void> pause() {
    net::steady_timer timer(co_await net::this_coro::executor, 50ms);
    co_await timer.async_wait(net::use_awaitable);
}
net::awaitable<bool> tryConnect(Unix::socket& socket, const std::string& path) {
    boost::system::error_code error;
    if (socket.is_open()) socket.close(error);
    co_await socket.async_connect(Unix::endpoint(path), net::redirect_error(net::use_awaitable, error));
    if (!error) co_return true;
    if (error != net::error::connection_refused && error != net::error::not_found &&
        error.value() != ENOENT) throw boost::system::system_error(error);
    co_return false;
}
net::awaitable<void> connectDaemon(Unix::socket& socket, const RelayConfig& config) {
    // sosd enforces the update activation marker for existing and new daemons.
    if (co_await tryConnect(socket, config.socket)) co_return;
    if (config.daemon.empty()) throw std::runtime_error("Daemon is unavailable");
    const auto deadline = std::chrono::steady_clock::now() + 10s;
    Descriptor lock{open((config.socket + ".lock").c_str(), O_CREAT | O_RDWR | O_CLOEXEC | O_NOFOLLOW, 0600)};
    if (lock.value < 0) throw std::runtime_error("Cannot lock daemon startup");
    while (flock(lock.value, LOCK_EX | LOCK_NB) != 0) {
        if (errno != EWOULDBLOCK || std::chrono::steady_clock::now() > deadline)
            throw std::runtime_error("Daemon startup lock unavailable");
        co_await pause();
    }
    if (co_await tryConnect(socket, config.socket)) co_return;
    struct stat status{};
    if (lstat(config.socket.c_str(), &status) == 0) {
        if (!S_ISSOCK(status.st_mode)) throw std::runtime_error("Daemon path is not a socket");
        if (unlink(config.socket.c_str()) != 0) throw std::runtime_error("Cannot remove stale daemon socket");
    } else if (errno != ENOENT) throw std::runtime_error("Cannot inspect daemon socket");
    if (access(config.daemon.c_str(), X_OK) != 0) throw std::runtime_error("Bundled sosd is not executable");
    const auto logPath = PathResolution::daemonLog();
    std::filesystem::create_directories(logPath.parent_path());
    Descriptor log{open(logPath.c_str(), O_CREAT | O_APPEND | O_WRONLY | O_CLOEXEC | O_NOFOLLOW, 0600)};
    if (log.value < 0) throw std::runtime_error("Cannot open daemon log");
    const auto daemon = spawnProcess({config.daemon.string(), config.socket}, log.value, true);
    // The launcher reaps exited children. A live daemon belongs to all integrations,
    // not to this relay; relay shutdown must never terminate a shared daemon.
    while (std::chrono::steady_clock::now() < deadline) {
        if (co_await tryConnect(socket, config.socket)) co_return;
        if (kill(daemon, 0) != 0 && errno == ESRCH)
            throw std::runtime_error("Bundled sosd exited during startup; see " + logPath.string());
        co_await pause();
    }
    throw std::runtime_error("Timed out waiting for the bundled daemon");
}
struct Pipe : std::enable_shared_from_this<Pipe> {
    Tls network;
    Unix::socket local;
    explicit Pipe(Tcp::socket socket, ssl::context& tls)
        : network(std::move(socket), tls), local(network.get_executor()) {}
    void stop() {
        close(network);
        boost::system::error_code ignored;
        local.close(ignored);
    }
    net::awaitable<void> toDaemon() {
        std::array<char, 65536> bytes{};
        for (;;) {
            auto size = co_await network.async_read_some(net::buffer(bytes), net::use_awaitable);
            co_await net::async_write(local, net::buffer(bytes.data(), size), net::use_awaitable);
        }
    }
    net::awaitable<void> toBrowser() {
        std::array<char, 65536> bytes{};
        for (;;) {
            auto size = co_await local.async_read_some(net::buffer(bytes), net::use_awaitable);
            co_await net::async_write(network, net::buffer(bytes.data(), size), net::use_awaitable);
        }
    }
};
}
Relay::Relay(net::io_context& io, RelayConfig config)
    : io(io), config(std::move(config)), acceptor(io) {
    configureTls(tls, this->config.credentials, true);
    const Tcp::endpoint endpoint(net::ip::make_address(this->config.bind), this->config.port);
    acceptor.open(endpoint.protocol());
    acceptor.set_option(Tcp::acceptor::reuse_address(true));
    acceptor.bind(endpoint);
    acceptor.listen(16);
}
net::awaitable<void> Relay::run() {
    for (;;) {
        auto socket = co_await acceptor.async_accept(net::use_awaitable);
        if (active >= MAX_INTEGRATIONS) { socket.close(); continue; }
        ++active;
        auto pipe = std::make_shared<Pipe>(std::move(socket), tls);
        net::co_spawn(io, [this, pipe]() -> net::awaitable<void> {
            beast::get_lowest_layer(pipe->network).expires_after(IO_TIMEOUT);
            co_await pipe->network.async_handshake(ssl::stream_base::server, net::use_awaitable);
            beast::get_lowest_layer(pipe->network).expires_never();
            // Authentication precedes any daemon connection or startup.
            co_await connectDaemon(pipe->local, config);
            net::co_spawn(io, pipe->toBrowser(), [pipe](std::exception_ptr) { pipe->stop(); });
            co_await pipe->toDaemon();
        }, [this, pipe](std::exception_ptr) { pipe->stop(); --active; });
    }
}
}
