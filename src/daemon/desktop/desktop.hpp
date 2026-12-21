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
    void appendTools(std::vector<std::unique_ptr<Tool>>& tools, core::CancellationCheck cancelled);
    nlohmann::json view(const std::shared_ptr<void>& peer, const std::string& action,
                        const std::string& tool = {}, const nlohmann::json& args = {});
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
