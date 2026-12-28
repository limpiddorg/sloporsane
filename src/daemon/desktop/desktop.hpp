#ifndef SOS_DESKTOP_HPP
#define SOS_DESKTOP_HPP

#include <agent-runtime/tools/tool.hpp>
#include "../mcp/client.hpp"
#include <asio/io_context.hpp>
#include <chrono>
#include <memory>
#include <mutex>

struct DesktopViewer;

// One binding per agent. A screen never outlives its owning turn.
class Desktop : public std::enable_shared_from_this<Desktop> {
public:
    static bool supported();
    static std::shared_ptr<Desktop> available(asio::io_context& io,
        std::chrono::milliseconds idleTimeout = std::chrono::minutes(10));
    enum class Channel { CONTROLLER, VIEWER };
    static std::unique_ptr<mcp::Client> connect(Channel channel, std::unique_ptr<mcp::Transport> transport,
                                                core::CancellationCheck cancelled, mcp::Client::Notification notification = {});
    void endTurn();
    void appendTools(std::vector<std::unique_ptr<Tool>>& tools, core::CancellationCheck cancelled);
    std::string activeId(const std::filesystem::path& workspace);
    std::shared_ptr<DesktopViewer> watch(const std::string& id, const std::string& requestId,
        const std::string& afterFrame, std::shared_ptr<DesktopViewer> previous);
    nlohmann::json frame(const std::string& id, const std::shared_ptr<DesktopViewer>& viewer = {});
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
