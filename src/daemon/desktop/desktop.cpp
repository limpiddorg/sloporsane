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
using Clock = std::chrono::steady_clock;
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
    fs::path runtime, workspace;
    std::unique_ptr<mcp::Client> client, observer;
    std::mutex input, viewing;
    std::atomic_bool paused = false, closed = false, recording = false;
    std::weak_ptr<void> owner;
    Json click;
    Clock::time_point clickUntil{};

    void start(const ToolContext& context, const std::string& geometry) {
        const auto root = PathResolution::cacheDirectory() / "desktops";
        fs::create_directories(root);
        auto path = (root / "screen-XXXXXX").string();
        if (!mkdtemp(path.data())) throw std::runtime_error("Cannot create a private desktop directory");
        runtime = path;
        workspace = context.directory;
        mcp::Local local{{"/usr/bin/dbus-run-session", "--", "/bin/bash", launcher().string(),
                          runtime.string(), PathResolution::desktopController().string(), geometry}};
        client = connect(local, workspace, [&] {
            if (context.checkCancelled) context.checkCancelled();
            return false;
        });
    }

    ~Screen() {
        observer.reset();
        client.reset(); // Stop the whole stdio process group before removing its X authority.
        std::error_code ignored;
        if (!runtime.empty()) fs::remove_all(runtime, ignored);
    }

    // Called with input held. Never retry even if the transport dies after injection.
    Json send(const std::string& tool, const Json& args, core::CancellationCheck cancelled) {
        auto response = client->call(tool, args, cancelled);
        if (response.contains("structuredContent")) {
            const auto& state = response.at("structuredContent");
            if (state.contains("recording")) recording = state.at("recording").get<bool>();
            if (state.contains("click")) {
                click = state.at("click");
                clickUntil = Clock::now() + std::chrono::milliseconds(900);
            }
        }
        return response;
    }

    Json agentCall(const std::string& tool, const Json& args, core::CancellationCheck cancelled) {
        std::lock_guard lock(input);
        if (closed) throw std::runtime_error("This desktop is no longer active");
        if (paused) throw std::runtime_error("Desktop paused by the user. Wait for explicit handback; do not retry inputs.");
        if (tool != "actions" && tool != "wait" && !args.value("waitForStableScreen", false))
            return send(tool, args, cancelled);
        // Drain this response before propagating cancellation. Closing the MCP
        // transport mid-wait would also destroy the user's entire desktop.
        core::checkCancellation(cancelled);
        bool interrupted = false;
        auto result = send(tool, args, [&] {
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

    // A long wait or sequence owns the stdio channel. A second private X client
    // can still sample the display, but is never used to inject input.
    Json frame() {
        std::unique_lock lock(input, std::try_to_lock);
        if (!lock && !observer) {
            unsigned display;
            if (!(std::ifstream(runtime / "display") >> display)) throw std::runtime_error("Desktop disconnected");
            mcp::Local local{{PathResolution::desktopController().string()}, {},
                {{"DISPLAY", ":" + std::to_string(display)}, {"XAUTHORITY", (runtime / "Xauthority").string()},
                 {"XDG_RUNTIME_DIR", runtime.string()}}};
            observer = connect(local, workspace, {});
        }
        Json response;
        try {
            response = (lock ? client : observer)->call("screenshot", {{"showCursor", true}}, {});
        } catch (...) {
            if (!lock) observer.reset();
            throw;
        }
        const auto& info = checked(response);
        if (lock) recording = info.at("recording").get<bool>();
        Json result{{"active", true}, {"width", info.at("width")}, {"height", info.at("height")},
                    {"recording", recording.load()}, {"data", std::move(response.at("content").front().at("data"))}};
        if (lock && Clock::now() < clickUntil) result["click"] = click;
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

Json Desktop::view(const std::shared_ptr<void>& peer, const std::string& action, const std::string& tool, const Json& args) {
    if (!peer) throw std::invalid_argument("No desktop viewer");
    const auto active = currentScreen();
    if (!active) return {{"active", false}};
    std::lock_guard viewing(active->viewing);
    if (active->closed) return {{"active", false}};
    const auto owner = active->owner.lock();
    if (action == "take") {
        if (owner && owner != peer) throw std::runtime_error("Another viewer controls this desktop");
        active->paused = true;
        fs::create_directory(active->runtime / "interrupt");
        // Drain in-flight input before granting control. A disconnected viewer
        // leaves the agent paused until a viewer takes and explicitly releases.
        std::lock_guard lock(active->input);
        fs::remove(active->runtime / "interrupt");
        active->owner = peer;
    } else if (action == "input" || action == "release") {
        if (owner != peer) throw std::runtime_error("Take control before sending desktop input or handing back");
        std::lock_guard lock(active->input);
        if (action == "release") {
            active->owner.reset();
            active->paused = false;
        } else {
            if (tool != "click" && tool != "drag" && tool != "move" && tool != "scroll" && tool != "type" && tool != "key")
                throw std::invalid_argument("Unsupported desktop input");
            if (args.contains("screenshot") || args.contains("waitForStableScreen")) throw std::invalid_argument("Unexpected viewer options");
            checked(active->send(tool, args, {}));
        }
    } else if (action != "frame") throw std::invalid_argument("Unknown desktop view action");
    auto result = active->frame();
    result["control"] = !active->paused ? "agent" : active->owner.expired() ? "paused" : active->owner.lock() == peer ? "mine" : "other";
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
                std::lock_guard guard(active->viewing);
                if (active->paused) throw std::runtime_error("Desktop paused by the user");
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
