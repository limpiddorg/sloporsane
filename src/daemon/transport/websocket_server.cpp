#include "websocket_server.hpp"
#include "../config.hpp"

#include <asio/executor_work_guard.hpp>
#include <asio/post.hpp>
#include <asio/this_coro.hpp>
#include <asio/use_awaitable.hpp>
#include <boost/asio.hpp>
#include <boost/beast/core.hpp>
#include <boost/beast/http.hpp>
#include <boost/beast/websocket.hpp>
#include <thread>

namespace {
namespace net = boost::asio;
namespace beast = boost::beast;
namespace http = beast::http;
namespace ws = beast::websocket;
using net::ip::tcp;
using namespace std::chrono_literals;
constexpr auto HANDSHAKE_TIMEOUT = 5s;
constexpr auto WRITE_TIMEOUT = 15s;
constexpr std::size_t MAX_UPGRADE_BYTES = 8192;

// Only one operation per direction is posted by a channel. Results return to
// the daemon executor before touching application state.
template<typename T>
asio::awaitable<T> onNetwork(net::io_context& network, net::awaitable<T> operation) {
    auto executor = co_await asio::this_coro::executor;
    auto token = asio::use_awaitable;
    co_return co_await asio::async_initiate<decltype(token), void(std::exception_ptr, T)>(
        [executor, &network, operation = std::move(operation)](auto complete) mutable {
            net::co_spawn(network, std::move(operation),
                [work = asio::make_work_guard(executor), complete = std::move(complete)]
                (std::exception_ptr error, T result) mutable {
                    asio::post(work.get_executor(),
                        [complete = std::move(complete), error, result = std::move(result)]() mutable {
                            std::move(complete)(error, std::move(result));
                        });
                });
        }, token);
}

struct Peer {
    explicit Peer(net::io_context& network) : stream(network), writeTimer(network) {}

    void close() {
        boost::system::error_code ignored;
        stream.next_layer().socket().close(ignored);
    }

    ws::stream<beast::tcp_stream> stream;
    net::steady_timer writeTimer;
};

net::awaitable<std::optional<std::string>> readMessage(std::shared_ptr<Peer> peer) {
    if (!peer->stream.next_layer().socket().is_open()) co_return std::nullopt;
    beast::flat_buffer buffer(daemon_config::MAX_FRAME_BYTES);
    boost::system::error_code error;
    co_await peer->stream.async_read(buffer, net::redirect_error(net::use_awaitable, error));
    if (error || !peer->stream.got_text()) co_return std::nullopt;
    co_return beast::buffers_to_string(buffer.data());
}

net::awaitable<bool> writeMessage(std::shared_ptr<Peer> peer, std::string text) {
    if (!peer->stream.next_layer().socket().is_open()) co_return false;
    peer->writeTimer.expires_after(WRITE_TIMEOUT);
    peer->writeTimer.async_wait([peer](boost::system::error_code error) {
        if (!error) peer->close();
    });
    boost::system::error_code error;
    co_await peer->stream.async_write(net::buffer(text), net::redirect_error(net::use_awaitable, error));
    peer->writeTimer.cancel();
    co_return !error;
}

class WebSocketChannel final : public MessageChannel {
public:
    WebSocketChannel(net::io_context& network, std::shared_ptr<Peer> peer)
        : network(network), peer(std::move(peer)) {}

    bool isRemote() const override { return true; }

    void close() override {
        if (closed) return;
        closed = true;
        net::post(network, [peer = peer] { peer->close(); });
    }

    asio::awaitable<std::optional<nlohmann::json>> receive() override {
        if (closed) co_return std::nullopt;
        auto text = co_await onNetwork(network, readMessage(peer));
        if (!text) co_return std::nullopt;
        auto json = nlohmann::json::parse(*text, nullptr, false);
        if (!json.is_object()) co_return std::nullopt;
        co_return json;
    }

    asio::awaitable<void> send(nlohmann::json message) override {
        auto text = message.dump();
        if (text.size() > daemon_config::MAX_FRAME_BYTES)
            throw std::runtime_error("WebSocket response exceeds the message limit");
        if (closed || !co_await onNetwork(network, writeMessage(peer, std::move(text))))
            throw std::runtime_error("WebSocket connection closed during write");
    }

private:
    net::io_context& network;
    std::shared_ptr<Peer> peer;
    bool closed = false;
};
}

struct WebSocketServer::Impl {
    Impl(std::uint16_t port, Authorize authorize)
        : authorize(std::move(authorize)), acceptor(network), work(net::make_work_guard(network)) {
        const auto address = tcp::endpoint(net::ip::address_v4::loopback(), port);
        acceptor.open(address.protocol());
        acceptor.set_option(tcp::acceptor::reuse_address(true));
        acceptor.bind(address);
        // One upgrade in flight, with the remaining upgrade attempts bounded by the listen backlog.
        acceptor.listen(16);
        thread = std::thread([this] { network.run(); });
    }

    ~Impl() {
        close();
        work.reset();
        thread.join();
    }

    void close() {
        net::post(network, [this] {
            boost::system::error_code ignored;
            acceptor.close(ignored);
            if (upgrading) upgrading->close();
        });
    }

    net::awaitable<bool> upgrade(const std::shared_ptr<Peer>& peer) {
        auto& stream = peer->stream;
        beast::flat_buffer buffer(MAX_UPGRADE_BYTES);
        http::request_parser<http::empty_body> parser;
        parser.header_limit(MAX_UPGRADE_BYTES);
        parser.body_limit(0);
        stream.next_layer().expires_after(HANDSHAKE_TIMEOUT);
        boost::system::error_code error;
        co_await http::async_read(stream.next_layer(), buffer, parser, net::redirect_error(net::use_awaitable, error));
        if (error || buffer.size() != 0) co_return false;

        const auto& request = parser.get();
        const auto credentials = request[http::field::authorization];
        constexpr std::string_view prefix = "Bearer ";
        const bool valid = request.count(http::field::authorization) == 1 && credentials.starts_with(prefix) &&
            authorize(std::string_view(credentials).substr(prefix.size()));
        if (!valid || request.target() != "/sos" || !ws::is_upgrade(request)) {
            http::response<http::empty_body> reply(valid ? http::status::bad_request : http::status::unauthorized,
                request.version());
            if (!valid) reply.set(http::field::www_authenticate, "Bearer");
            reply.keep_alive(false);
            reply.content_length(0);
            co_await http::async_write(stream.next_layer(), reply, net::redirect_error(net::use_awaitable, error));
            co_return false;
        }

        stream.next_layer().expires_never();
        stream.set_option(ws::stream_base::timeout{HANDSHAKE_TIMEOUT, ws::stream_base::none(), false});
        stream.read_message_max(daemon_config::MAX_FRAME_BYTES);
        stream.text(true);
        co_await stream.async_accept(request, net::redirect_error(net::use_awaitable, error));
        co_return !error;
    }

    net::awaitable<std::shared_ptr<Peer>> accept() {
        while (acceptor.is_open()) {
            auto peer = std::make_shared<Peer>(network);
            boost::system::error_code error;
            co_await acceptor.async_accept(peer->stream.next_layer().socket(), net::redirect_error(net::use_awaitable, error));
            if (!acceptor.is_open()) break;
            if (error) throw std::runtime_error("WebSocket listener failed to accept a connection");
            upgrading = peer;
            const bool accepted = co_await upgrade(peer);
            upgrading.reset();
            if (accepted && acceptor.is_open()) co_return peer;
        }
        co_return nullptr;
    }

    Authorize authorize;
    net::io_context network;
    tcp::acceptor acceptor;
    std::shared_ptr<Peer> upgrading;
    net::executor_work_guard<net::io_context::executor_type> work;
    std::thread thread;
};

WebSocketServer::WebSocketServer(std::uint16_t port, Authorize authorize)
    : impl(std::make_unique<Impl>(port, std::move(authorize))) {}

WebSocketServer::~WebSocketServer() = default;

asio::awaitable<std::unique_ptr<MessageChannel>> WebSocketServer::accept() {
    auto peer = co_await onNetwork(impl->network, impl->accept());
    if (!peer) co_return nullptr;
    co_return std::make_unique<WebSocketChannel>(impl->network, std::move(peer));
}

void WebSocketServer::close() { impl->close(); }
