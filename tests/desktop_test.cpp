#include <daemon/desktop/desktop.hpp>
#include <daemon/mcp/connections.hpp>
#include <daemon/permissions/permission_manager.hpp>
#include <daemon/session/session_journal.hpp>
#include <agent-runtime/common/path_resolution.hpp>
#include <asio/io_context.hpp>
#include <gtest/gtest.h>
#include <algorithm>
#include <cstdlib>
#include <fstream>
#include <future>
#include <thread>

namespace {
using namespace std::chrono_literals;
using Json = nlohmann::json;
using Tools = std::vector<std::unique_ptr<Tool>>;
namespace fs = std::filesystem;

Tools catalogue(const std::shared_ptr<Desktop>& desktop) {
    Tools tools;
    desktop->appendTools(tools, {});
    return tools;
}

const Tool& control(const Tools& tools, const std::string& name) {
    for (const auto& tool : tools)
        if (tool->getDefinition().id.starts_with("mcp_desktop_" + name + "_")) return *tool;
    throw std::runtime_error("Missing control: " + name);
}

class DesktopTest : public testing::Test {
protected:
    PermissionManager permissions{[](auto) { ADD_FAILURE() << "Unexpected prompt"; }};
    ToolContext context;
    asio::io_context io;
    std::shared_ptr<Desktop> agent;
    fs::path home;
    void SetUp() override {
        agent = Desktop::available(io);
        if (!agent) GTEST_SKIP() << "Requires the Linux desktop runtime";
        auto path = (fs::current_path() / "desktop-test-XXXXXX").string();
        ASSERT_TRUE(mkdtemp(path.data()));
        home = path;
        // Each test runs in its own CTest process, with no user profile or workspace.
        setenv("HOME", home.c_str(), 1);
        setenv("XDG_CACHE_HOME", home.c_str(), 1);
        setenv("XDG_CONFIG_HOME", home.c_str(), 1);
        setenv("XDG_DATA_HOME", home.c_str(), 1);
        context.directory = context.worktree = home;
        permissions.configure(home, ExecutionMode::SLOP);
        permissions.setPermissionMode(PermissionMode::DANGER);
        context.ask = [&](const auto& request) { permissions.ask(request, [] {}); };
    }
    void TearDown() override {
        agent.reset();
        if (!home.empty()) fs::remove_all(home);
    }
    ToolResult power(const std::string& action) {
        return catalogue(agent).front()->execute({{"action", action}}, context);
    }
};

TEST(HeadlessDesktopTest, OnlyControllerInitializationGetsOneMinute) {
    using Clock = std::chrono::steady_clock;
    // Compare simulated reply times with the actual deadline sent by the MCP client.
    class Peer final : public mcp::Transport {
    public:
        Peer(std::chrono::seconds budget, std::chrono::seconds delay) : budget(budget), delay(delay) {}
        void send(const Json& message, mcp::Deadline deadline, core::CancellationCheck) override {
            if (message.at("method") == "notifications/initialized") {
                EXPECT_EQ(deadline, initialization);
                return;
            }
            if (message.at("method") == "initialize") {
                initialization = deadline;
                EXPECT_GE(deadline, started + budget);
                EXPECT_LE(deadline, Clock::now() + budget);
            } else {
                EXPECT_EQ(message.at("method"), "tools/call");
                EXPECT_GE(deadline, started + 45s);
                EXPECT_LE(deadline, Clock::now() + 45s);
            }
        }
        Json receive(mcp::Deadline deadline, core::CancellationCheck) override {
            if (initialized) return {{"jsonrpc", "2.0"}, {"id", 2}, {"result", Json::object()}};
            EXPECT_EQ(deadline, initialization);
            if (Clock::now() + delay >= deadline) throw std::runtime_error("MCP request timed out");
            initialized = true;
            return {{"jsonrpc", "2.0"}, {"id", 1}, {"result", {{"protocolVersion", mcp::LATEST_PROTOCOL_VERSION},
                {"capabilities", {{"tools", Json::object()}}}, {"serverInfo", Json::object()}}}};
        }
        void close() noexcept override {}
    private:
        const mcp::Deadline started = Clock::now();
        mcp::Deadline initialization;
        const std::chrono::seconds budget, delay;
        bool initialized = false;
    };
    using enum Desktop::Channel;
    auto controller = Desktop::connect(CONTROLLER, std::make_unique<Peer>(60s, 26s), {});
    EXPECT_NO_THROW(controller->call("status", Json::object()));
    EXPECT_THROW(Desktop::connect(CONTROLLER, std::make_unique<Peer>(60s, 61s), {}), std::runtime_error);
    EXPECT_NO_THROW(Desktop::connect(VIEWER, std::make_unique<Peer>(10s, 0s), {}));
}

TEST_F(DesktopTest, CancelledInitializationDiscardsProfileAndAllowsRestart) {
    const auto root = PathResolution::cacheDirectory() / "desktops";
    context.checkCancelled = [&] {
        // The first checkpoint after creating the profile is in the stdio handshake.
        if (fs::exists(root) && !fs::is_empty(root)) throw core::Cancelled();
    };
    EXPECT_THROW(power("start"), core::Cancelled);
    EXPECT_TRUE(fs::is_empty(root));
    EXPECT_TRUE(agent->activeId(home).empty());
    context.checkCancelled = {};
    EXPECT_EQ(power("start").metadata.at("width"), 1440);
    power("stop");
    EXPECT_TRUE(fs::is_empty(root));
}

TEST_F(DesktopTest, AgentDiscoversControlsAndReceivesPixelsOnlyAfterStart) {
    EXPECT_TRUE(catalogue(agent).front()->getDefinition().description.contains(
        "The desktop is temporary. It automatically closes when your current turn ends or after 10 minutes of desktop tool inactivity. "
        "Save any needed files, screenshots and recordings before finishing your turn. Never assume desktop state persists across turns."));
    class Script final : public Provider {
    public:
        ProviderFormat getFormat() const override { return ProviderFormat::OPENAI_RESPONSES; }
        ModelInfo getModelInfo(const std::string& id) override { return {.id = id, .imageInput = ImageSupport::SUPPORTED}; }
        Json generate(const Json& input, const std::string&, const std::vector<ToolDefinition>& tools, const std::string&) override {
            const auto capture = std::ranges::find_if(tools, [](const auto& tool) {
                return tool.id.starts_with("mcp_desktop_screenshot_");
            });
            EXPECT_EQ(capture != tools.end(), step == 1 || step == 2);
            if (step == 2) EXPECT_TRUE(input.dump().contains("data:image/png;base64,"));
            Json output = Json::array();
            const auto id = std::to_string(++step);
            if (step <= 3) {
                const bool screenshot = step == 2 && capture != tools.end();
                const Json args = screenshot ? Json::object() : Json{{"action", step == 1 ? "start" : "stop"}};
                output.push_back({{"type", "function_call"}, {"id", "item" + id}, {"call_id", "call" + id},
                                  {"name", screenshot ? capture->id : "desktop"}, {"arguments", args.dump()}});
            }
            return {{"id", "response" + id}, {"status", "completed"}, {"output", output}};
        }
        int step = 0;
    };
    mcp::Connections connections;
    Agent worker(std::make_unique<Script>(), "vision", {}, context);
    connections.bind(worker, home, agent);
    worker.append(Message{"user", MessageRole::USER, {TextContent{"Inspect the virtual desktop"}}});
    worker.run().get();
    EXPECT_TRUE(worker.hasImages());
    EXPECT_EQ(catalogue(agent).size(), 1);
    EXPECT_TRUE(connections.forWorkspace(home)->list().servers.empty());
}

TEST_F(DesktopTest, PrivateControlsExistOnlyWhileActive) {
    auto second = Desktop::available(io);
    const auto root = PathResolution::cacheDirectory() / "desktops";
    ASSERT_EQ(catalogue(agent).size(), 1);
    EXPECT_FALSE(fs::exists(root));
    permissions.setMode(ExecutionMode::SANE);
    EXPECT_THROW(power("start"), std::runtime_error);
    EXPECT_FALSE(fs::exists(root));
    permissions.setMode(ExecutionMode::SLOP);
    power("start");
    auto tools = catalogue(agent);
    const auto& screenshot = control(tools, "screenshot");
    const auto id = screenshot.getDefinition().id;
    power("start");
    EXPECT_EQ(control(catalogue(agent), "screenshot").getDefinition().id, id);
    EXPECT_EQ(catalogue(second).size(), 1);
    catalogue(second).front()->execute({{"action", "start"}}, context);
    EXPECT_NE(control(catalogue(second), "screenshot").getDefinition().id, id);
    const auto firstId = agent->activeId(home), secondId = second->activeId(home);
    ASSERT_FALSE(firstId.empty());
    ASSERT_FALSE(secondId.empty());
    EXPECT_NE(firstId, secondId);
    EXPECT_TRUE(agent->activeId(home / "other").empty());
    EXPECT_FALSE(agent->frame(secondId).contains("data"));
    EXPECT_FALSE(second->frame(firstId).contains("data"));
    std::set<std::string> displays;
    for (auto& dir : fs::directory_iterator(root)) {
        std::string display;
        ASSERT_TRUE(std::ifstream(dir.path() / "display") >> display);
        displays.insert(display);
    }
    EXPECT_EQ(displays.size(), 2);
    power("stop");
    EXPECT_TRUE(agent->activeId(home).empty());
    EXPECT_TRUE(second->frame(secondId).contains("data"));
    EXPECT_EQ(catalogue(agent).size(), 1);
    EXPECT_THROW(screenshot.execute(Json::object(), context), std::runtime_error);
    EXPECT_EQ(control(catalogue(second), "screenshot").execute(Json::object(), context).images.size(), 1);
    second.reset();
    EXPECT_TRUE(fs::is_empty(root));
    power("start");
    EXPECT_NE(agent->activeId(home), firstId);
    EXPECT_FALSE(agent->frame(firstId).contains("data"));
    EXPECT_NE(control(catalogue(agent), "screenshot").getDefinition().id, id);
    EXPECT_THROW(screenshot.execute(Json::object(), context), std::runtime_error);
}

TEST_F(DesktopTest, OnlyAgentMcpUseRenewsIdleDeadline) {
    agent = Desktop::available(io, 1s);
    const auto root = PathResolution::cacheDirectory() / "desktops";
    power("start");
    const auto id = agent->activeId(context.directory);
    const auto tools = catalogue(agent);
    const auto& status = control(tools, "status");
    io.run_for(600ms);
    status.execute(Json::object(), context);
    io.run_for(600ms); // Past the initial deadline, but not the renewed one.
    ASSERT_TRUE(agent->frame(id).at("active").get<bool>());
    power("start"); // Includes discovery and a private status probe, not agent MCP use.
    io.run_for(700ms);
    EXPECT_TRUE(fs::is_empty(root)); // Cleanup does not require the next viewer or tool call.
    EXPECT_FALSE(agent->frame(id).at("active").get<bool>());
    EXPECT_EQ(catalogue(agent).size(), 1);
    power("start");
    EXPECT_NE(control(catalogue(agent), "status").getDefinition().id, status.getDefinition().id);
    EXPECT_THROW(status.execute(Json::object(), context), std::runtime_error);
}

TEST_F(DesktopTest, IdleTimeoutWaitsForAnInFlightCallAndStartsAgainOnReturn) {
    agent = Desktop::available(io, 500ms);
    power("start");
    const auto tools = catalogue(agent);
    auto expiry = std::async(std::launch::async, [&] { io.run_for(5s); });
    // The requested stable interval exceeds the call timeout. Even an MCP error renews the deadline.
    const auto started = std::chrono::steady_clock::now();
    EXPECT_THROW(control(tools, "wait").execute({{"condition", "stable"}, {"stableMs", 2000}, {"timeoutMs", 900}}, context),
                 std::runtime_error);
    EXPECT_GE(std::chrono::steady_clock::now() - started, 900ms);
    EXPECT_EQ(expiry.wait_for(150ms), std::future_status::timeout);
    EXPECT_TRUE(agent->frame(agent->activeId(context.directory)).at("active").get<bool>());
    expiry.get();
    EXPECT_TRUE(fs::is_empty(PathResolution::cacheDirectory() / "desktops"));
}

TEST_F(DesktopTest, QueuedTimeoutCannotCloseReplacementOrAnotherAgent) {
    auto second = Desktop::available(io);
    catalogue(second).front()->execute({{"action", "start"}}, context);
    auto other = catalogue(second);
    agent = Desktop::available(io, 500ms);
    power("start");
    const auto expired = catalogue(agent);
    std::this_thread::sleep_for(550ms);
    EXPECT_EQ(catalogue(agent).size(), 1);
    power("start"); // Restart even if Asio hasn't delivered the timeout yet.
    const auto stale = catalogue(agent);
    EXPECT_NE(control(expired, "status").getDefinition().id, control(stale, "status").getDefinition().id);
    // Let the old deadline pass without dispatching handlers until after restart.
    std::this_thread::sleep_for(550ms);
    stale.front()->execute({{"action", "stop"}}, context);
    power("start");
    io.run_for(100ms);
    EXPECT_THROW(control(stale, "status").execute(Json::object(), context), std::runtime_error);
    control(catalogue(agent), "status").execute(Json::object(), context);
    io.run_for(800ms);
    EXPECT_EQ(catalogue(agent).size(), 1);
    control(other, "status").execute(Json::object(), context);
}

TEST_F(DesktopTest, RealCaptureAndBoundedInputUseMcpPermissions) {
    power("start");
    auto tools = catalogue(agent);
    const auto run = [&](const std::string& name, const Json& args) { return control(tools, name).execute(args, context); };
    const Json click{{"x", 100}, {"y", 150}, {"button", 1}, {"count", 1}};
    permissions.setMode(ExecutionMode::SANE);
    EXPECT_THROW(run("click", click), std::runtime_error);
    EXPECT_THROW(power("stop"), std::runtime_error);
    auto result = run("screenshot", Json::object());
    ASSERT_EQ(result.images.size(), 1);
    EXPECT_EQ(result.images[0].width, 1440);
    EXPECT_EQ(result.images[0].height, 900);
    EXPECT_EQ(result.images[0].origin, "mcp");
    EXPECT_EQ(result.metadata.at("mcp_server"), "desktop");
    EXPECT_FALSE(result.metadata.contains("desktop_image"));
    EXPECT_THROW(run("screenshot", {{"save", true}}), std::runtime_error);
    EXPECT_THROW(run("screenshot", {{"share", true}}), std::runtime_error);
    EXPECT_THROW(run("clipboard", {{"action", "clear"}}), std::runtime_error);
    EXPECT_THROW(run("actions", {{"actions", Json::array({{{"key", "Return"}}})}}), std::runtime_error);
    permissions.setMode(ExecutionMode::SLOP);
    EXPECT_THROW(run("move", {{"x", 1440}, {"y", 0}}), std::runtime_error);
    EXPECT_THROW(run("type", {{"text", std::string(65537, 'x')}}), std::runtime_error);
    EXPECT_THROW(run("screenshot", {{"display", ":0"}}), std::runtime_error);
    EXPECT_THROW(run("key", {{"chord", "Ctrl+BadKey"}}), std::runtime_error);
    run("move", {{"x", 1439}, {"y", 899}});
    run("click", click);
    run("scroll", {{"x", 100}, {"y", 150}, {"steps", -2}});
    run("drag", {{"x", 100}, {"y", 150}, {"toX", 200}, {"toY", 150}});
    run("type", {{"text", "Hello World!"}});
    run("key", {{"chord", "Ctrl+u"}});
    power("stop");
}

TEST_F(DesktopTest, SharesOnlyValidatedExportsAndOpensPngAfterStop) {
    const auto lifecycle = catalogue(agent);
    EXPECT_THROW(lifecycle.front()->execute({{"action", "start"}, {"width", 0}, {"height", 960}}, context), std::invalid_argument);
    const auto started = lifecycle.front()->execute({{"action", "start"}, {"width", 1280}, {"height", 960}}, context);
    EXPECT_EQ(started.metadata.at("width"), 1280);
    EXPECT_EQ(started.metadata.at("height"), 960);
    auto tools = catalogue(agent);
    const auto& shot = control(tools, "screenshot");
    control(tools, "move").execute({{"x", 1279}, {"y", 959}}, context);
    const Json region{{"x", 1200}, {"y", 900}, {"width", 80}, {"height", 60}};
    auto args = Json{{"region", region}, {"zoom", 3}, {"showCursor", true}, {"share", true}, {"savePath", "shot.png"}};
    auto child = context;
    child.ask = [&](ToolPermissionRequest request) {
        request.subsession = "child";
        permissions.ask(request, [] {});
    };
    EXPECT_THROW(shot.execute(args, child), std::runtime_error);
    EXPECT_FALSE(fs::exists(home / "shot.png"));
    const auto result = shot.execute(args, context);
    ASSERT_EQ(result.images.size(), 1);
    const auto& image = result.images.front();
    EXPECT_EQ(image.width, 240);
    EXPECT_EQ(image.height, 180);
    EXPECT_EQ(result.metadata.at("desktop_image"), image.id);
    EXPECT_EQ(result.metadata.at("desktop_save_path"), "shot.png");
    const auto receipt = Json::parse(result.output);
    EXPECT_EQ(receipt.at("imageId"), image.id);
    EXPECT_EQ(receipt.at("sharing"), "shared");
    EXPECT_EQ(receipt.at("savePath"), "shot.png");
    EXPECT_FALSE(receipt.contains("link"));
    EXPECT_TRUE(fs::exists(home / "shot.png"));
    const auto saved = shot.execute({{"region", region}, {"savePath", "save only.png"}}, context);
    EXPECT_FALSE(saved.metadata.contains("desktop_image"));
    EXPECT_FALSE(saved.metadata.contains("desktop_save_path"));
    EXPECT_EQ(Json::parse(saved.output).at("link"), "[Desktop capture](save%20only.png)");
    const auto shared = shot.execute({{"region", region}, {"share", true}}, context);
    EXPECT_TRUE(shared.metadata.contains("desktop_image"));
    EXPECT_FALSE(shared.metadata.contains("desktop_save_path"));
    const auto automatic = shot.execute({{"region", region}, {"save", true}, {"share", true}}, context);
    EXPECT_EQ(automatic.metadata.at("desktop_save_path"), Json::parse(automatic.output).at("savePath"));
    EXPECT_FALSE(Json::parse(automatic.output).contains("link"));
    fs::create_directory_symlink(home, home / "alias");
    for (const auto* path : {"shot.png", "../escape.png", "/tmp/out.png", "alias/out.png", "wrong.txt"}) {
        args["savePath"] = path;
        EXPECT_THROW(shot.execute(args, context), std::runtime_error);
    }
    args.erase("savePath");
    args["region"]["width"] = 81;
    EXPECT_THROW(shot.execute(args, context), std::runtime_error);
    Message message{"result", MessageRole::TOOL, {ToolResultContent{"shot", result.output, false}}};
    std::get<ToolResultContent>(message.content.front()).metadata = result.metadata;
    message.images = result.images;
    SessionJournal(home).append({message}, 1);
    power("stop");
    fs::remove(home / "shot.png");
    EXPECT_EQ(SessionJournal(home).readDesktopImage(image.id).data, image.data);
}

TEST_F(DesktopTest, ViewersReceiveOnlyConfirmedClicksOnceAndIndependently) {
    power("start");
    const auto id = agent->activeId(home);
    auto tools = catalogue(agent);
    const auto run = [&](const std::string& name, const Json& args) { return control(tools, name).execute(args, context); };
    const Json point{{"x", 100}, {"y", 150}};
    const Json click{{"x", 100}, {"y", 150}, {"button", 1}, {"count", 1}};
    run("click", click);
    auto first = agent->watch(id, "a", "", {});
    auto second = agent->watch(id, "a", "", {});
    EXPECT_FALSE(agent->frame(id, first).contains("clicks"));
    permissions.setMode(ExecutionMode::SANE);
    EXPECT_THROW(run("click", click), std::runtime_error);
    permissions.setMode(ExecutionMode::SLOP);
    run("scroll", {{"x", 100}, {"y", 150}, {"steps", 2}});
    run("scroll", {{"x", 100}, {"y", 150}, {"steps", -2}});
    run("drag", {{"x", 100}, {"y", 150}, {"toX", 120}, {"toY", 170}});
    run("move", point);
    EXPECT_FALSE(agent->frame(id, first).contains("clicks"));
    run("click", click);
    const auto stationary = agent->frame(id, first);
    EXPECT_EQ(stationary.at("pointer"), point);
    EXPECT_EQ(stationary.at("clicks"), Json::array({point}));
    // A later failure must neither hide an injected click nor report a skipped one.
    const Json actions = Json::array({{{"click", {{"x", 100}, {"y", 150}, {"button", 2}, {"count", 1}}}},
                                      {{"key", "Ctrl+BadKey"}}, {{"click", click}}});
    EXPECT_THROW(run("actions", {{"actions", actions}}), std::runtime_error);
    run("click", {{"x", 100}, {"y", 150}, {"button", 3}, {"count", 1}});
    first = agent->watch(id, "b", "a", std::move(first));
    EXPECT_EQ(agent->frame(id, first).at("clicks"), Json::array({point, point}));
    EXPECT_EQ(agent->frame(id, second).at("clicks"), Json::array({point, point, point}));
    EXPECT_FALSE(agent->frame(id, first).contains("clicks"));
    run("click", click);
    first = agent->watch(id, "c", "", std::move(first)); // Reopen.
    second = agent->watch(id, "d", "stale", std::move(second));
    EXPECT_FALSE(agent->frame(id, first).contains("clicks"));
    EXPECT_FALSE(agent->frame(id, second).contains("clicks"));
}

TEST_F(DesktopTest, SpectatingDoesNotInterruptAgentOrLeaveAnObserverRunning) {
    using namespace std::chrono_literals;
    EXPECT_TRUE(agent->activeId(home).empty());
    EXPECT_FALSE(agent->frame("missing").at("active").get<bool>());
    power("start");
    const auto id = agent->activeId(home);
    ASSERT_FALSE(id.empty());
    auto tools = catalogue(agent);
    auto viewer = agent->watch(id, "first", "", {});
    Json actions = Json::array({{{"click", {{"x", 100}, {"y", 150}, {"button", 1}, {"count", 2}}}}});
    for (int i = 0; i < 31; ++i) actions.push_back({{"move", {{"x", 100 + i}, {"y", 42}}}});
    auto batch = std::async(std::launch::async, [&] {
        control(tools, "actions").execute({{"actions", actions}}, context);
    });
    Json frame;
    do {
        frame = agent->frame(id, viewer);
    } while (!frame.contains("clicks") && batch.wait_for(0ms) != std::future_status::ready);
    EXPECT_EQ(batch.wait_for(0ms), std::future_status::timeout);
    const Json point{{"x", 100}, {"y", 150}};
    EXPECT_EQ(frame.at("clicks"), Json::array({point, point}));
    ASSERT_TRUE(frame.contains("data"));
    EXPECT_EQ(frame.at("desktopId"), id);
    EXPECT_FALSE(frame.contains("control"));
    EXPECT_NO_THROW(batch.get());
    control(tools, "move").execute({{"x", 50}, {"y", 80}}, context);
    const auto state = Json::parse(control(tools, "status").execute(Json::object(), context).output);
    EXPECT_EQ(state.at("pointer"), Json({{"x", 50}, {"y", 80}}));
    const auto next = agent->frame(id, viewer);
    EXPECT_NE(next.at("data"), frame.at("data"));
    EXPECT_EQ(next.at("pointer"), state.at("pointer"));
    EXPECT_FALSE(next.contains("clicks"));
    power("stop");
    EXPECT_FALSE(agent->frame(id).at("active").get<bool>());
    EXPECT_TRUE(fs::is_empty(PathResolution::cacheDirectory() / "desktops"));
}

TEST_F(DesktopTest, WaitCanBeCancelledAndSessionCleanedUp) {
    using namespace std::chrono_literals;
    power("start");
    auto tools = catalogue(agent);
    const auto deadline = std::chrono::steady_clock::now() + 200ms;
    context.checkCancelled = [deadline] {
        if (std::chrono::steady_clock::now() >= deadline) throw core::Cancelled();
    };
    EXPECT_THROW(control(tools, "wait").execute({{"condition", "stable"}, {"stableMs", 4000}}, context), core::Cancelled);
    context.checkCancelled = {};
    EXPECT_NO_THROW(control(tools, "status").execute(Json::object(), context));
    power("stop");
    EXPECT_TRUE(fs::is_empty(PathResolution::cacheDirectory() / "desktops"));
}
}
