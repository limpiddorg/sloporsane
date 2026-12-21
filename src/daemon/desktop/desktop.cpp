#include "desktop.hpp"
#include "../mcp/fingerprint.hpp"
#include "../mcp/stdio_transport.hpp"
#include "../mcp/tool_adapter.hpp"
#include <agent-runtime/common/path_resolution.hpp>
#include <agent-runtime/tools/fs/common.hpp>
#include <cstdlib>
#include <unistd.h>

namespace {
constexpr int TIMEOUT_MS = 10000;
std::filesystem::path launcher() {
    return PathResolution::desktopController().parent_path() / "sos-desktop.sh";
}
}

std::shared_ptr<Desktop> Desktop::available() {
#ifdef SOS_DESKTOP_ENABLED
    const auto controller = PathResolution::desktopController();
    if (controller.empty() || access(controller.c_str(), X_OK) || access(launcher().c_str(), R_OK)) return {};
    for (const auto* command : {"/usr/bin/Xtigervnc", "/usr/bin/xauth", "/usr/bin/mcookie", "/usr/bin/dbus-run-session",
                                "/usr/bin/dbus-update-activation-environment", "/usr/bin/xfce4-session", "/usr/bin/xfce4-terminal"})
        if (access(command, X_OK)) return {};
    return std::make_shared<Desktop>();
#else
    return {};
#endif
}

struct Desktop::Screen {
    std::filesystem::path runtime;
    std::unique_ptr<mcp::Client> client;

    void start(const ToolContext& context) {
        const auto root = PathResolution::cacheDirectory() / "desktops";
        std::filesystem::create_directories(root);
        auto path = (root / "screen-XXXXXX").string();
        if (!mkdtemp(path.data())) throw std::runtime_error("Cannot create a private desktop directory");
        runtime = path;
        mcp::Local local{{"/usr/bin/dbus-run-session", "--", "/bin/bash", launcher().string(),
                          runtime.string(), PathResolution::desktopController().string()}};
        client = std::make_unique<mcp::Client>(std::make_unique<mcp::StdioTransport>(local, context.directory), TIMEOUT_MS);
        client->initialize(TIMEOUT_MS, [&] {
            if (context.checkCancelled) context.checkCancelled();
            return false;
        });
    }

    ~Screen() {
        client.reset(); // Stop the whole stdio process group before removing its X authority.
        std::error_code ignored;
        if (!runtime.empty()) std::filesystem::remove_all(runtime, ignored);
    }
};

class Desktop::Lifecycle final : public Tool {
public:
    explicit Lifecycle(std::shared_ptr<Desktop> owner) : owner(std::move(owner)) {}
    ToolDefinition getDefinition() const override {
        return {"desktop", "Start or stop your own temporary Linux desktop for GUI tests. Start only when needed. "
            "After start, use the desktop MCP tools in the next response. Inspect a screenshot before typing. "
            "The desktop shares your files and privileges. Never enter secrets. Stop closes apps and discards the desktop profile.",
            {{"type", "object"}, {"properties", {{"action", {{"type", "string"}, {"enum", {"start", "stop"}}}}}},
             {"required", {"action"}}, {"additionalProperties", false}}};
    }
    ToolResult execute(const nlohmann::json& args, const ToolContext& context) const override {
        const auto action = args.at("action").get<std::string>();
        if (args.size() != 1 || (action != "start" && action != "stop"))
            throw std::invalid_argument("Specify only start or stop");
        context.ask({"desktop", {action}, {}});
        if (context.checkCancelled) context.checkCancelled();
        if (action == "stop") {
            owner->screen.reset();
            return {"Desktop", "Desktop stopped. Its MCP controls are disconnected."};
        }
        if (!owner->screen) {
            auto next = std::make_shared<Screen>();
            fs_tools::mutate(context, {}, [&] { next->start(context); });
            owner->screen = std::move(next);
        }
        return {"Desktop", "Desktop running. The terminal starts in the launch workspace. Use the desktop MCP screenshot next."};
    }
private:
    std::shared_ptr<Desktop> owner;
};

void Desktop::appendTools(std::vector<std::unique_ptr<Tool>>& tools, core::CancellationCheck cancelled) {
    tools.push_back(std::make_unique<Lifecycle>(shared_from_this()));
    if (!screen) return;
    std::vector<mcp::ToolDefinition> controls;
    try {
        controls = screen->client->tools(cancelled);
    } catch (const core::Cancelled&) {
        screen.reset();
        throw;
    } catch (const std::exception&) {
        // A dead display must not break normal generations or reconnect by itself.
        screen.reset();
        return;
    }
    // Bind grants to one activation. A stop (even in this same response) invalidates
    // all adapters immediately, without waiting for the next catalogue refresh.
    const auto identity = mcp::fingerprint(screen->runtime.string());
    for (auto& control : controls) {
        tools.push_back(std::make_unique<mcp::ToolAdapter>("desktop", identity, std::move(control),
            [weak = std::weak_ptr(screen)](const mcp::ToolDefinition& tool, const auto& args, auto check) {
                auto active = weak.lock();
                if (!active) throw std::runtime_error("This desktop is no longer active");
                return active->client->call(tool.name, args, check);
            }));
    }
}
