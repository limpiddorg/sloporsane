#ifndef SOS_CONNECTION_SOCKET_HPP
#define SOS_CONNECTION_SOCKET_HPP

#include "message_channel.hpp"
#include <asio/local/stream_protocol.hpp>

class ConnectionSocket final : public MessageChannel {
public:
    explicit ConnectionSocket(asio::local::stream_protocol::socket socket);

    void close() override;
    bool isOpen() const;

    // Sole reader for now: discards incoming data until EOF or disconnection.
    // The connection must stay alive and must not be moved during this operation.
    asio::awaitable<void> waitForDisconnect();
    // One concurrent reader and one writer maximum. Frames are newline-delimited JSON.
    asio::awaitable<std::optional<nlohmann::json>> receive() override;
    asio::awaitable<void> send(nlohmann::json message) override;

private:
    asio::local::stream_protocol::socket socket;
    std::string readBuffer;
};

#endif // SOS_CONNECTION_SOCKET_HPP
