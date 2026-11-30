#ifndef SOS_MESSAGE_CHANNEL_HPP
#define SOS_MESSAGE_CHANNEL_HPP

#include <asio/awaitable.hpp>
#include <nlohmann/json.hpp>
#include <optional>

class MessageChannel {
public:
    virtual ~MessageChannel() = default;
    virtual void close() = 0;
    // One concurrent reader and one writer; close interrupts both.
    virtual asio::awaitable<std::optional<nlohmann::json>> receive() = 0;
    virtual asio::awaitable<void> send(nlohmann::json message) = 0;
    virtual bool isRemote() const { return false; }
};

#endif // SOS_MESSAGE_CHANNEL_HPP
