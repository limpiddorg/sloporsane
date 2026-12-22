#include "desktop.hpp"
#include "../mcp/fingerprint.hpp"
#include "../mcp/stdio_transport.hpp"
#include "../mcp/tool_adapter.hpp"
#include <agent-runtime/common/path_resolution.hpp>
#include <agent-runtime/tools/fs/common.hpp>
#include <atomic>
#include <cstdlib>
#include <fstream>
#include <mutex>
#include <unistd.h>

namespace {
using Json = nlohmann::json;
namespace fs = std::filesystem;
constexpr int START_TIMEOUT_MS = 10000;
constexpr int REQUEST_TIMEOUT_MS = 45000;
constexpr std::size_t FRAME_LIMIT = 8 * 1024 * 1024; // 5 MiB PNG plus base64 and metadata.
fs::path launcher() {
    return PathResolution::desktopController().parent_path() / "sos-desktop.sh";
}
std::unique_ptr<mcp::Client> connect(const mcp::Local& local, const fs::path& cwd, core::CancellationCheck cancelled) {
    auto transport = std::make_unique<mcp::StdioTransport>(local, cwd, mcp::Credentials{}, FRAME_LIMIT);
    auto client = std::make_unique<mcp::Client>(std::move(transport), REQUEST_TIMEOUT_MS);
    client->initialize(START_TIMEOUT_MS, cancelled);
    return client;
}
const Json& checked(const Json& response) {
    if (response.value("isError", false)) throw std::runtime_error(response.at("content").back().at("text").get<std::string>());
    return response.at("structuredContent");
}
}

std::shared_ptr<Desktop> Desktop::available() {
    return supported() ? std::make_shared<Desktop>() : nullptr;
}

bool Desktop::supported() {
#ifdef SOS_DESKTOP_ENABLED
    const auto controller = PathResolution::desktopController();
    if (controller.empty() || access(controller.c_str(), X_OK) || access(launcher().c_str(), R_OK)) return false;
    for (const auto* command : {"/usr/bin/Xtigervnc", "/usr/bin/xauth", "/usr/bin/mcookie", "/usr/bin/dbus-run-session",
                                "/usr/bin/dbus-update-activation-environment", "/usr/bin/xfce4-session", "/usr/bin/xfce4-terminal"})
        if (access(command, X_OK)) return false;
    return true;
#else
    return false;
#endif
}

struct Desktop::Screen {
    fs::path runtime, workspace;
    std::string id;
    std::unique_ptr<mcp::Client> client;
    std::mutex input;
    std::atomic_bool closed = false;

    void start(const ToolContext& context, const std::string& geometry) {
        const auto root = PathResolution::cacheDirectory() / "desktops";
        fs::create_directories(root);
        auto path = (root / "screen-XXXXXX").string();
        if (!mkdtemp(path.data())) throw std::runtime_error("Cannot create a private desktop directory");
        runtime = path;
        id = mcp::fingerprint("viewer:" + path);
        workspace = context.directory;
        mcp::Local local{{"/usr/bin/dbus-run-session", "--", "/bin/bash", launcher().string(),
                          runtime.string(), PathResolution::desktopController().string(), geometry}};
        client = connect(local, workspace, [&] {
            if (context.checkCancelled) context.checkCancelled();
            return false;
        });
    }

    ~Screen() {
        client.reset(); // Stop the whole stdio process group before removing its X authority.
        std::error_code ignored;
        if (!runtime.empty()) fs::remove_all(runtime, ignored);
    }

    bool live() const {
        return !closed && access((runtime / "display").c_str(), R_OK) == 0;
    }

    Json agentCall(const std::string& tool, const Json& args, core::CancellationCheck cancelled) {
        std::lock_guard lock(input);
        if (closed) throw std::runtime_error("This desktop is no longer active");
        if (tool != "actions" && tool != "wait" && !args.value("waitForStableScreen", false))
            return client->call(tool, args, cancelled);
        // Drain this response before propagating cancellation. Closing the MCP
        // transport mid-wait would also destroy the user's entire desktop.
        core::checkCancellation(cancelled);
        bool interrupted = false;
        auto result = client->call(tool, args, [&] {
            if (!interrupted) {
                try { core::checkCancellation(cancelled); }
                catch (const core::Cancelled&) {
                    fs::create_directory(runtime / "interrupt");
                    interrupted = true;
                }
            }
            return false;
        });
        if (interrupted) {
            fs::remove(runtime / "interrupt");
            throw core::Cancelled();
        }
        return result;
    }

    // Sample on a separate, request-scoped channel. A spectator can neither
    // block the agent's input queue nor close its transport on failure.
    Json frame() {
        unsigned display;
        if (!(std::ifstream(runtime / "display") >> display)) return {{"active", false}};
        mcp::Local local{{PathResolution::desktopController().string()}, {},
            {{"DISPLAY", ":" + std::to_string(display)}, {"XAUTHORITY", (runtime / "Xauthority").string()},
             {"XDG_RUNTIME_DIR", runtime.string()}}};
        auto observer = connect(local, workspace, {});
        auto response = observer->call("screenshot", {{"showCursor", true}}, {});
        const auto& info = checked(response);
        Json result{{"active", true}, {"desktopId", id}, {"width", info.at("width")}, {"height", info.at("height")}};
        result["data"] = std::move(response.at("content").front().at("data"));
        return result;
    }
};

std::shared_ptr<Desktop::Screen> Desktop::currentScreen() {
    std::lock_guard lock(screenMutex);
    return screen;
}

void Desktop::setScreen(std::shared_ptr<Screen> next) {
    std::lock_guard lock(screenMutex);
    screen.swap(next); // Release the previous screen after unlocking.
}

std::string Desktop::activeId(const fs::path& workspace) {
    const auto active = currentScreen();
    return active && active->workspace == workspace && active->live() ? active->id : std::string{};
}

Json Desktop::frame(const std::string& id) {
    const auto active = currentScreen();
    if (!active || active->id != id || !active->live()) return {{"active", false}};
    auto result = active->frame();
    if (active != currentScreen() || !active->live()) return {{"active", false}};
    return result;
}

class Desktop::Lifecycle final : public Tool {
public:
    explicit Lifecycle(std::shared_ptr<Desktop> owner) : owner(std::move(owner)) {}
    ToolDefinition getDefinition() const override {
        return {"desktop", "Start or stop your own temporary Linux desktop for GUI tests. Default 1440x900. Start only when needed. "
            "After start use the desktop MCP tools in the next response. Inspect a screenshot before typing. "
            "Only share:true makes a screenshot visible in chat. The desktop shares your files and privileges. Never enter secrets. "
            "Stop closes apps and discards the desktop profile and unfinished recordings.",
            {{"type", "object"}, {"properties", {{"action", {{"type", "string"}, {"enum", {"start", "stop"}}}},
              {"width", {{"type", "integer"}, {"minimum", 800}, {"maximum", 1920}}},
              {"height", {{"type", "integer"}, {"minimum", 600}, {"maximum", 1200}}}}},
             {"required", {"action"}}, {"additionalProperties", false}}};
    }
    ToolResult execute(const Json& args, const ToolContext& context) const override {
        const auto action = args.at("action").get<std::string>();
        const bool custom = args.size() == 3 && args.contains("width") && args.contains("height");
        if ((args.size() != 1 && (!custom || action != "start")) || (action != "start" && action != "stop"))
            throw std::invalid_argument("Specify start (optional width and height together) or stop");
        const auto valid = [](const Json& n, int low, int high) {
            return n.is_number_integer() && (!n.is_number_unsigned() || n.get<uint64_t>() <= INT32_MAX) && n >= low && n <= high;
        };
        if (custom && (!valid(args.at("width"), 800, 1920) || !valid(args.at("height"), 600, 1200)))
            throw std::invalid_argument("Unsupported size. Try 1440x900 or 1280x960.");
        const auto geometry = std::to_string(args.value("width", 1440)) + "x" + std::to_string(args.value("height", 900));
        context.ask({"desktop", {action}, {}});
        if (context.checkCancelled) context.checkCancelled();
        auto active = owner->currentScreen();
        if (action == "stop") {
            if (active) {
                active->closed = true;
                owner->setScreen(nullptr);
            }
            return {"Desktop", "Desktop stopped. Its MCP controls are disconnected."};
        }
        if (!active) {
            active = std::make_shared<Screen>();
            fs_tools::mutate(context, {}, [&] { active->start(context, geometry); });
        }
        const auto status = checked(active->agentCall("status", Json::object(), {}));
        const auto actual = status.at("width").dump() + "x" + status.at("height").dump();
        owner->setScreen(active);
        return {"Desktop", "Desktop running at " + actual + (custom && geometry != actual ? "; requested mode not applied. Stop and start to change size." : ".") +
            " The terminal starts in the launch workspace. Use the desktop MCP screenshot next.", status};
    }
private:
    std::shared_ptr<Desktop> owner;
};

// Only this trusted, agent-private binding can publish a conversation image.
// A configured MCP named 'desktop' cannot manufacture attachment grants.
class Desktop::Control final : public Tool {
public:
    Control(const std::shared_ptr<Screen>& active, const std::string& identity, mcp::ToolDefinition definition)
        : workspace(active->workspace), screenshot(definition.name == "screenshot"),
          adapter("desktop", identity, std::move(definition),
            [weak = std::weak_ptr(active)](const mcp::ToolDefinition& tool, const Json& args, auto check) {
                auto screen = weak.lock();
                if (!screen) throw std::runtime_error("This desktop is no longer active");
                return screen->agentCall(tool.name, args, check);
            }) {}
    ToolDefinition getDefinition() const override { return adapter.getDefinition(); }
    ToolResult execute(const Json& args, const ToolContext& context) const override {
        if (workspace != context.directory) throw std::runtime_error("Desktop belongs to a different workspace; stop and restart it");
        const bool save = args.contains("savePath") || args.value("save", false);
        const bool share = screenshot && args.value("share", false);
        if (!screenshot || (!save && !share)) return adapter.execute(args, context);
        auto exporting = context;
        exporting.ask = [&](ToolPermissionRequest request) {
            request.readOnly = false;
            request.metadata["read_only_declared"] = false;
            if (share) request.metadata["desktop_share"] = true;
            // Never reuse an 'always allow' grant from a private screenshot.
            request.always.front() += share ? (save ? ":save+share" : ":share") : ":save";
            context.ask(request);
        };
        auto result = adapter.execute(args, exporting);
        result.metadata["read_only_declared"] = false;
        if (share) {
            if (result.images.size() != 1 || result.images.front().mime != "image/png")
                throw std::runtime_error("Screenshot not shared: missing PNG attachment");
            const auto& id = result.images.front().id;
            result.metadata["desktop_image"] = id;
            auto receipt = Json::parse(result.output);
            receipt.update({{"sharing", "shared"}, {"scope", "this conversation"}, {"imageId", id}});
            result.output = receipt.dump();
        }
        return result;
    }
private:
    fs::path workspace;
    bool screenshot;
    mcp::ToolAdapter adapter;
};

void Desktop::appendTools(std::vector<std::unique_ptr<Tool>>& tools, core::CancellationCheck cancelled) {
    tools.push_back(std::make_unique<Lifecycle>(shared_from_this()));
    const auto active = currentScreen();
    if (!active) return;
    std::vector<mcp::ToolDefinition> controls;
    try {
        controls = active->client->tools(cancelled);
    } catch (const core::Cancelled&) {
        setScreen(nullptr);
        throw;
    } catch (const std::exception&) {
        setScreen(nullptr);
        return;
    }
    const auto identity = mcp::fingerprint(active->runtime.string());
    for (auto& control : controls) tools.push_back(std::make_unique<Control>(active, identity, std::move(control)));
}
