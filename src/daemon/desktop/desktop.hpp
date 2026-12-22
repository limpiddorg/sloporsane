#ifndef SOS_DESKTOP_HPP
#define SOS_DESKTOP_HPP

#include <agent-runtime/tools/tool.hpp>
#include "../mcp/client.hpp"
#include <asio/io_context.hpp>
#include <chrono>
#include <memory>
#include <mutex>

// One binding per agent. A screen never outlives its owning turn.
class Desktop : public std::enable_shared_from_this<Desktop> {
public:
    static std::shared_ptr<Desktop> available(asio::io_context& io,
        std::chrono::milliseconds idleTimeout = std::chrono::minutes(10));
    void endTurn();
    void appendTools(std::vector<std::unique_ptr<Tool>>& tools, core::CancellationCheck cancelled);
    nlohmann::json view(const std::shared_ptr<void>& peer, const std::string& action,
                        const std::string& tool = {}, const nlohmann::json& args = {});
private:
    Desktop(asio::io_context& io, std::chrono::milliseconds idleTimeout) : io(io), idleTimeout(idleTimeout) {}
    class Lifecycle;
    class Control;
    struct Screen;
    enum class CloseReason { STOP, IDLE, TURN_END, DISCONNECTED };
    std::shared_ptr<Screen> currentScreen();
    void close(const std::shared_ptr<Screen>& active, CloseReason reason);
    void armIdle(const std::shared_ptr<Screen>& active);
    asio::io_context& io;
    const std::chrono::milliseconds idleTimeout;
    std::mutex screenMutex;
    std::shared_ptr<Screen> screen;
};

#endif // SOS_DESKTOP_HPP
