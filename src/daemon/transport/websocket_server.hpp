#ifndef SOS_WEBSOCKET_SERVER_HPP
#define SOS_WEBSOCKET_SERVER_HPP

#include "message_channel.hpp"
#include <cstdint>
#include <functional>
#include <memory>
#include <string_view>

class WebSocketServer {
public:
    using Authorize = std::function<bool(std::string_view bearerToken)>;

    WebSocketServer(std::uint16_t port, Authorize authorize);
    ~WebSocketServer();
    asio::awaitable<std::unique_ptr<MessageChannel>> accept();
    void close();

private:
    struct Impl;
    std::unique_ptr<Impl> impl;
};

#endif // SOS_WEBSOCKET_SERVER_HPP
