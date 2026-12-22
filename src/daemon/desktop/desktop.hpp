#ifndef SOS_DESKTOP_HPP
#define SOS_DESKTOP_HPP

#include <agent-runtime/tools/tool.hpp>
#include "../mcp/client.hpp"
#include <memory>
#include <mutex>

// One lifetime per live Agent, independent of workspace MCP preferences.
class Desktop : public std::enable_shared_from_this<Desktop> {
public:
    static std::shared_ptr<Desktop> available();
    static bool supported();
    void appendTools(std::vector<std::unique_ptr<Tool>>& tools, core::CancellationCheck cancelled);
    std::string activeId(const std::filesystem::path& workspace);
    nlohmann::json frame(const std::string& id);
private:
    class Lifecycle;
    class Control;
    struct Screen;
    std::shared_ptr<Screen> currentScreen();
    void setScreen(std::shared_ptr<Screen> next);
    std::mutex screenMutex;
    std::shared_ptr<Screen> screen;
};

#endif // SOS_DESKTOP_HPP
