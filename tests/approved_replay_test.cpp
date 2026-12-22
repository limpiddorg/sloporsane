#include <agent-runtime/tools/common/rerun_approved_action.hpp>
#include <agent-runtime/tools/common/bash.hpp>
#include <agent-runtime/tools/fs/edit.hpp>
#include <agent-runtime/tools/fs/version.hpp>
#include <agent-runtime/tools/fs/write.hpp>
#include <agent-runtime/tools/fs/read.hpp>
#include <agent-runtime/conversation/messages/message_json.hpp>
#include <daemon/session/session.hpp>
#include <daemon/permissions/permission_manager.hpp>
#include <asio/co_spawn.hpp>
#include <asio/io_context.hpp>
#include <asio/use_future.hpp>
#include <gtest/gtest.h>
#include <fstream>

namespace {
using nlohmann::json;
namespace fs = std::filesystem;

struct ReplayState {
    int calls = 0;
    bool editing = true;
    std::string tool = "rerun_approved_action";
    json arguments = {{"id", "replay-session/approval-refused"}};
    std::vector<json> inputs;
};

class ReplayProvider : public Provider {
public:
    explicit ReplayProvider(std::shared_ptr<ReplayState> state) : state(std::move(state)) {}
    ProviderFormat getFormat() const override { return ProviderFormat::OPENAI_RESPONSES; }
    json generate(const json& input, const std::string&, const std::vector<ToolDefinition>& tools, const std::string&) override {
        state->inputs.push_back(input);
        EXPECT_TRUE(std::any_of(tools.begin(), tools.end(), [](const auto& tool) { return tool.id == "rerun_approved_action"; }));
        EXPECT_FALSE(std::any_of(tools.begin(), tools.end(), [](const auto& tool) { return tool.id == "apply_patch"; }));
        const auto edit = std::find_if(tools.begin(), tools.end(), [](const auto& tool) { return tool.id == "edit"; });
        EXPECT_EQ(edit != tools.end(), state->editing);
        EXPECT_EQ(std::any_of(tools.begin(), tools.end(), [](const auto& tool) { return tool.id == "write"; }), state->editing);
        if (edit != tools.end()) {
            const auto& properties = edit->parameters.at("properties");
            EXPECT_EQ(properties.at("edits").at("type"), "string");
            EXPECT_FALSE(properties.contains("oldString"));
            EXPECT_FALSE(properties.contains("newString"));
        }
        const auto id = std::to_string(++state->calls);
        const auto output = state->calls % 2
            ? json::array({{{"type", "function_call"}, {"id", "fc" + id}, {"call_id", "call" + id},
                {"name", state->tool}, {"arguments", state->arguments.dump()}}})
            : json::array({{{"type", "message"}, {"role", "assistant"}, {"id", "message" + id},
                {"content", json::array({{{"type", "output_text"}, {"text", "Done"}, {"annotations", json::array()}}})}}});
        return {{"id", "response" + id}, {"status", "completed"}, {"output", output}};
    }
private:
    std::shared_ptr<ReplayState> state;
};

class ApprovedReplayTest : public testing::Test {
protected:
    fs::path directory;
    SessionInfo info;
    std::shared_ptr<ReplayState> state = std::make_shared<ReplayState>();
    std::unique_ptr<PermissionManager> policy;
    int verified = 0;
    std::vector<PermissionEvent> permissions;
    json original;

    void SetUp() override {
        std::string pattern = "/tmp/sos-replay-XXXXXX";
        ASSERT_NE(mkdtemp(pattern.data()), nullptr);
        directory = fs::canonical(pattern);
        info.id = "replay-session";
        info.workspace = directory;
        info.mode = ExecutionMode::SLOP;
        original = {{"tool", "bash"}, {"arguments", {{"command", "printf exact >> result.txt"}, {"mainCommand", "printf"}, {"timeout", 1000}}},
            {"working_directory", directory.string()}, {"workspace", directory.string()}};
        ToolResultContent refused{"old-call", "Refused", true};
        refused.metadata = {{"refused_action", original}, {"refused_message_id", "refused"},
            {"permissions", json::array({{{"decision", "ai_refused"}, {"confidence", 0.02}}})}};
        SessionJournal(directory).save({
            {"system", MessageRole::SYSTEM, {TextContent{"Instructions\n- For modifying existing files, prefer edit or apply_patch.\n"
                "- Replace oldString with newString.\nYour working directory is /workspace."}}},
            {"user", MessageRole::USER, {TextContent{"Please run this"}}},
            {"old", MessageRole::ASSISTANT, {ToolCallContent{"old-call", "bash", original.at("arguments")}}},
            {"refused", MessageRole::TOOL, {refused}}}, info);
        policy = std::make_unique<PermissionManager>([&](auto event) { permissions.push_back(std::move(event)); });
        policy->configure(directory, ExecutionMode::SLOP);
        policy->setPermissionMode(PermissionMode::AUTO, [&](const auto&, const auto&) { ++verified; return 0.0; });
    }
    void TearDown() override { fs::remove_all(directory); }

    std::unique_ptr<Session> load() {
        auto store = std::make_shared<SessionJournal>(directory);
        auto session = std::make_unique<Session>(*store->info(), directory, [state = state](const auto& info) {
            ToolRegistry tools;
            tools.add(std::make_unique<BashTool>());
            tools.add(std::make_unique<EditTool>());
            tools.add(std::make_unique<WriteTool>());
            tools.add(std::make_unique<ReadTool>());
            return std::make_unique<Agent>(std::make_unique<ReplayProvider>(state), info.model,
                std::move(tools), ToolContext{info.workspace, info.workspace});
        }, store);
        session->setPermissionHandler([&](const auto& request, const auto& check) { return policy->ask(request, check); }, directory);
        return session;
    }

    ToolResultContent run(Session& session, ExecutionMode mode = ExecutionMode::SLOP) {
        state->editing = mode == ExecutionMode::SLOP;
        std::vector<AgentEvent> events;
        session.setEventHandler([&](auto event) { events.push_back(std::move(event)); });
        session.sendMessage("It's approved, continue", mode);
        asio::io_context io;
        auto finished = asio::co_spawn(io, session.finishExecution(), asio::use_future);
        io.run();
        finished.get();
        ToolResultContent result;
        for (const auto& event : events) {
            session.record(event);
            for (const auto& message : event.messages)
                for (const auto& content : message.content)
                    if (const auto* tool = std::get_if<ToolResultContent>(&content)) result = *tool;
        }
        session.setEventHandler({});
        return result;
    }
};

TEST_F(ApprovedReplayTest, ResumeUpdatesOnlyActiveEditorGuidanceAndKeepsPreflightForHiddenCalls) {
    auto session = load();
    const auto originalPrompt = std::get<TextContent>(session->getMessages().front().content.front()).text;
    ASSERT_TRUE(originalPrompt.contains("apply_patch"));
    policy->setMode(ExecutionMode::SANE);
    state->tool = "edit";
    state->arguments = {{"edits", "[hidden]\nADD\n+forbidden"}};
    const auto denied = run(*session, ExecutionMode::SANE);
    EXPECT_TRUE(denied.isError);
    EXPECT_TRUE(denied.output.get<std::string>().contains("Forbidden in Sane mode"));
    EXPECT_FALSE(fs::exists(directory / "hidden"));
    const auto active = state->inputs.front().front().at("content").get<std::string>();
    EXPECT_TRUE(active.contains("Hashline"));
    EXPECT_TRUE(active.contains("Your working directory is /workspace."));
    for (const auto* name : {"apply_patch", "oldString", "newString"}) EXPECT_FALSE(active.contains(name));
    EXPECT_EQ(std::get<TextContent>(session->getMessages().front().content.front()).text, originalPrompt);
    policy->setMode(ExecutionMode::SLOP);
    policy->setPermissionMode(PermissionMode::DANGER);
    EXPECT_FALSE(run(*session).isError);
    EXPECT_TRUE(fs::exists(directory / "hidden"));
}

TEST_F(ApprovedReplayTest, ExactActionRunsRepeatedlyWithoutJevAndSurvivesResume) {
    auto session = load();
    session->setManualApproval("refused", true);
    EXPECT_FALSE(fs::exists(directory / "result.txt"));
    EXPECT_EQ(SessionJournal(directory).recovery().approvedReplays()[0].at("id"), "approval-refused");
    for (int attempt = 0; attempt < 2; ++attempt) {
        const auto result = run(*session);
        EXPECT_FALSE(result.isError) << result.output;
        EXPECT_EQ(result.metadata.at("approved_action").at("arguments"), original.at("arguments"));
        EXPECT_EQ(result.metadata.at("approved_action").at("tool"), "bash");
        EXPECT_EQ(result.metadata.at("permissions")[0].at("decision"), "manually_approved");
        EXPECT_EQ(result.metadata.at("permissions")[0].at("confidence"), 0.02);
        ASSERT_FALSE(permissions.empty());
        EXPECT_EQ(permissions.back().confidence, 0.02);
        EXPECT_EQ(json(permissions.back()).at("confidence"), 0.02);
        EXPECT_EQ(verified, 0);
        const auto prompt = state->inputs[attempt * 2].dump();
        EXPECT_NE(prompt.find("approval-refused"), std::string::npos);
        EXPECT_NE(prompt.find("rerun_approved_action"), std::string::npos);
        EXPECT_NE(prompt.find("printf exact"), std::string::npos);
        session.reset();
        session = load();
    }
    std::ifstream file(directory / "result.txt");
    EXPECT_EQ(std::string(std::istreambuf_iterator<char>(file), {}), "exactexact");
    auto& history = session->history();
    const auto page = history.page();
    bool replayShown = false, scoreShown = false;
    for (std::size_t i = 0; i < page.count; ++i) {
        const auto record = page.record(i);
        if (record.at("role") != "activity") continue;
        const auto group = history.activity(record.at("id"));
        for (const auto& item : group.at("activities")) {
            if (item.value("callId", "") == "old-call") {
                EXPECT_EQ(item.at("result").at("metadata").at("permissions")[0].at("confidence"), 0.02);
                scoreShown = true;
            }
            if (item.value("callId", "") == "call3") {
                EXPECT_EQ(item.at("toolName"), "bash");
                EXPECT_EQ(item.at("result").at("metadata").at("permissions")[0].at("confidence"), 0.02);
                const auto detail = history.detail(record.at("id"), item.at("activityIndex"));
                EXPECT_EQ(detail.at("activities")[0].at("arguments"), original.at("arguments"));
                EXPECT_EQ(detail.at("activities")[0].at("result").at("metadata").at("permissions")[0].at("confidence"), 0.02);
                replayShown = true;
            }
        }
    }
    EXPECT_TRUE(replayShown);
    EXPECT_TRUE(scoreShown);
}

TEST_F(ApprovedReplayTest, ZeroAndMissingConfidenceSurviveReplayWithoutInventingAScore) {
    for (const auto confidence : {std::optional<double>{0.0}, std::optional<double>{}}) {
        const auto id = confidence ? "zero" : "missing";
        auto action = original;
        action["arguments"]["timeout"] = confidence ? 1001 : 1002;
        auto permission = json{{"decision", "ai_refused"}};
        if (confidence) permission["confidence"] = *confidence;
        ToolResultContent refusal{id, "Refused", true};
        refusal.metadata = {{"refused_action", action}, {"refused_message_id", id},
            {"permissions", json::array({permission})}};
        SessionJournal(directory).save({
            {std::string("call-") + id, MessageRole::ASSISTANT, {ToolCallContent{id, "bash", action.at("arguments")}}},
            {id, MessageRole::TOOL, {refusal}}}, info);
        auto session = load();
        session->setManualApproval(id, true);
        state->arguments = {{"id", std::string("replay-session/approval-") + id}};
        const auto result = run(*session);
        ASSERT_FALSE(result.isError) << result.output;
        EXPECT_EQ(permissions.back().confidence, confidence);
        for (const auto& record : result.metadata.at("permissions")) {
            EXPECT_EQ(record.at("decision"), "manually_approved");
            EXPECT_EQ(record.contains("confidence"), confidence.has_value());
            if (confidence) EXPECT_EQ(record.at("confidence"), *confidence);
        }
    }
    EXPECT_EQ(verified, 0);
}

TEST_F(ApprovedReplayTest, ReadReplayRetainsOriginalScoreInLiveEventAndResumedHistory) {
    auto action = original;
    action["tool"] = "read";
    action["arguments"] = {{"filePath", directory.string()}, {"limit", 1}};
    ToolResultContent refusal{"read-old", "Refused", true};
    refusal.metadata = {{"refused_action", action}, {"refused_message_id", "read-refused"},
        {"permissions", json::array({{{"decision", "ai_refused"}, {"confidence", 0.17}}})}};
    SessionJournal(directory).save({
        {"read-call", MessageRole::ASSISTANT, {ToolCallContent{"read-old", "read", action.at("arguments")}}},
        {"read-refused", MessageRole::TOOL, {refusal}}}, info);
    auto session = load();
    session->setManualApproval("read-refused", true);
    state->arguments = {{"id", "replay-session/approval-read-refused"}};
    const auto result = run(*session);
    ASSERT_FALSE(result.isError) << result.output;
    EXPECT_EQ(permissions.back().confidence, 0.17);
    EXPECT_EQ(result.metadata.at("permissions")[0].at("confidence"), 0.17);
    session.reset();
    session = load();
    auto& history = session->history();
    const auto page = history.page();
    bool found = false;
    for (std::size_t i = 0; i < page.count; ++i) {
        const auto record = page.record(i);
        if (record.at("role") != "activity") continue;
        const auto group = history.activity(record.at("id"));
        for (const auto& item : group.at("activities")) {
            if (item.value("callId", "") != "call1") continue;
            EXPECT_EQ(item.at("toolName"), "read");
            EXPECT_EQ(item.at("arguments").at("filePath"), directory.string());
            EXPECT_EQ(item.at("result").at("metadata").at("permissions")[0].at("confidence"), 0.17);
            found = true;
        }
    }
    EXPECT_TRUE(found);
    EXPECT_EQ(verified, 0);
}

TEST_F(ApprovedReplayTest, UnknownRevokedAndOverriddenActionsDoNotExecute) {
    auto session = load();
    EXPECT_TRUE(run(*session).isError); // An unapproved recorded refusal is not a grant.
    session->setManualApproval("refused", true);
    state->arguments["command"] = "touch wrong";
    EXPECT_TRUE(run(*session).isError);
    state->arguments = {{"id", "approval-unknown"}};
    EXPECT_TRUE(run(*session).isError);
    state->arguments = {{"id", "another-session/approval-refused"}};
    EXPECT_TRUE(run(*session).isError);
    state->arguments = {{"id", "replay-session/approval-refused"}};
    session->setManualApproval("refused", false);
    EXPECT_THROW(SessionJournal(directory).recovery().approvedReplay("approval-refused"), std::invalid_argument);
    EXPECT_TRUE(run(*session).isError);
    EXPECT_FALSE(fs::exists(directory / "result.txt"));
    EXPECT_FALSE(fs::exists(directory / "wrong"));
    EXPECT_EQ(verified, 0);
}

TEST_F(ApprovedReplayTest, LegacyEditorsOnlyRunByExactApprovalIdAfterResume) {
    const std::vector<std::pair<std::string, json>> historical{
        {"edit", {{"filePath", "legacy.txt"}, {"oldString", ""}, {"newString", "exact"}}},
        {"apply_patch", {{"patchText", "*** Begin Patch\n*** Add File: legacy.txt\n+exact\n*** End Patch"}}}
    };
    for (const auto& [tool, arguments] : historical) {
        SCOPED_TRACE(tool);
        const auto id = "legacy-" + tool;
        auto action = original;
        action["tool"] = tool;
        action["arguments"] = arguments;
        ToolResultContent refusal{id, "Refused", true};
        refusal.metadata = {{"refused_action", action}, {"refused_message_id", id},
            {"permissions", json::array({{{"decision", "ai_refused"}}})}};
        SessionJournal(directory).save({
            {"call-" + id, MessageRole::ASSISTANT, {ToolCallContent{id, tool, arguments}}},
            {id, MessageRole::TOOL, {refusal}}}, info);
        load()->setManualApproval(id, true);
        auto session = load();
        state->tool = tool;
        state->arguments = arguments;
        policy->setPermissionMode(PermissionMode::DANGER);
        EXPECT_TRUE(run(*session).isError);
        EXPECT_FALSE(fs::exists(directory / "legacy.txt"));

        state->tool = "rerun_approved_action";
        state->arguments = {{"id", "replay-session/approval-" + id}};
        policy->setMode(ExecutionMode::SANE);
        EXPECT_TRUE(run(*session, ExecutionMode::SANE).isError);
        policy->setMode(ExecutionMode::SLOP);
        policy->setImplementationPhase(ImplementationPhase::REVIEW);
        EXPECT_TRUE(run(*session).isError);
        EXPECT_FALSE(fs::exists(directory / "legacy.txt"));
        policy->setImplementationPhase(ImplementationPhase::PLANNING);
        const auto result = run(*session);
        ASSERT_FALSE(result.isError) << result.output;
        EXPECT_EQ(result.metadata.at("approved_action").at("arguments"), arguments);
        EXPECT_EQ(result.metadata.at("approved_action").at("tool"), tool);
        std::ifstream file(directory / "legacy.txt");
        EXPECT_EQ(std::string(std::istreambuf_iterator<char>(file), {}), tool == "edit" ? "exact" : "exact\n");
        fs::remove(directory / "legacy.txt");
        session->setManualApproval(id, false);
        EXPECT_TRUE(run(*session).isError);
        EXPECT_FALSE(fs::exists(directory / "legacy.txt"));
    }
}

TEST_F(ApprovedReplayTest, LegacyReplayRequiresTheCurrentImplementationExplanation) {
    ToolRegistry tools;
    tools.add(std::make_unique<EditTool>(true));
    ToolContext context{directory, directory};
    context.ask = [](const auto& request) { EXPECT_TRUE(request.manuallyApproved); };
    ApprovedToolAction action{"id", "edit", {{"filePath", "file"}, {"oldString", ""}, {"newString", "exact"}}, directory, directory};
    context.approvedAction = [&](const auto&) { return action; };
    std::string captured;
    context.mutateFiles = [&](const auto&, const auto& mutate, const auto& text) { captured = text; mutate(); };
    RerunApprovedActionTool replay(tools, true);
    EXPECT_THROW(replay.execute({{"id", "id"}}, context), std::invalid_argument);
    EXPECT_FALSE(fs::exists(directory / "file"));
    action.tool = "apply_patch";
    action.arguments = {{"patchText", "*** Begin Patch\n*** Add File: file\n+exact\n*** End Patch"}};
    EXPECT_THROW(replay.execute({{"id", "id"}}, context), std::invalid_argument);
    EXPECT_FALSE(fs::exists(directory / "file"));
    action.arguments["explanation"] = "Create the file";
    replay.execute({{"id", "id"}}, context);
    EXPECT_EQ(captured, "Create the file");
    EXPECT_TRUE(fs::exists(directory / "file"));
}

TEST_F(ApprovedReplayTest, ApprovalDoesNotBypassHashlineVersionChecksOrFallbackToLegacy) {
    std::ofstream(directory / "file") << "before\n";
    ToolRegistry tools;
    tools.add(std::make_unique<EditTool>());
    RerunApprovedActionTool replay(tools);
    ToolContext context{directory, directory};
    context.ask = [](const auto& request) { EXPECT_TRUE(request.manuallyApproved); };
    const auto edits = "[file#" + fs_tools::contentVersion("before\n") + "]\nPUT 1\n+after";
    const ApprovedToolAction action{"id", "edit", {{"edits", edits}}, directory, directory};
    context.approvedAction = [&](const auto&) { return action; };
    const auto result = replay.execute({{"id", "id"}}, context);
    EXPECT_EQ(result.metadata.at("approved_action").at("arguments"), action.arguments);
    ASSERT_EQ(result.metadata.at("files").size(), 1);
    EXPECT_THROW(replay.execute({{"id", "id"}}, context), std::exception);
    std::ifstream file(directory / "file");
    EXPECT_EQ(std::string(std::istreambuf_iterator<char>(file), {}), "after\n");
}

TEST_F(ApprovedReplayTest, RefusedBatchKeepsItsPreviewSeparateFromTheExactReplayTarget) {
    std::ofstream(directory / "file") << "before\n";
    state->tool = "edit";
    state->arguments = {{"edits", "[file#" + fs_tools::contentVersion("before\n") + "]\nPUT 1\n+after\n[second]\nADD"}};
    auto session = load();
    const auto refusal = run(*session);
    ASSERT_TRUE(refusal.isError);
    EXPECT_EQ(verified, 1);
    EXPECT_FALSE(refusal.metadata.contains("files"));
    const auto& preview = refusal.metadata.at("proposedFiles");
    ASSERT_EQ(preview.size(), 2);
    EXPECT_TRUE(preview[0].at("patch").get<std::string>().contains("+after"));
    EXPECT_EQ(refusal.metadata.at("refused_action").at("arguments"), state->arguments);
    const auto id = refusal.metadata.at("refused_message_id").get<std::string>();
    session->setManualApproval(id, true);
    state->arguments = {{"id", "replay-session/approval-" + id}};
    state->tool = "rerun_approved_action";
    std::ofstream(directory / "file") << "human\n";
    auto conflict = run(*session);
    EXPECT_TRUE(conflict.isError);
    EXPECT_TRUE(conflict.output.get<std::string>().contains("Version conflict"));
    EXPECT_FALSE(fs::exists(directory / "second"));
    EXPECT_EQ(verified, 1);
}

TEST_F(ApprovedReplayTest, SaneStillRefusesAnApprovedModifyingCommand) {
    auto session = load();
    session->setManualApproval("refused", true);
    policy->setMode(ExecutionMode::SANE);
    const auto result = run(*session, ExecutionMode::SANE);
    EXPECT_TRUE(result.isError);
    EXPECT_NE(result.output.get<std::string>().find("Forbidden in Sane mode"), std::string::npos);
    EXPECT_FALSE(fs::exists(directory / "result.txt"));
    EXPECT_EQ(verified, 0);
}

TEST_F(ApprovedReplayTest, ReplayChecksContextCancellationAndRevocationAtEveryPermissionBoundary) {
    ToolRegistry tools;
    tools.add(std::make_unique<WriteTool>());
    RerunApprovedActionTool replay(tools);
    ApprovedToolAction action{"id", "write", {{"filePath", "file"}, {"content", "exact"}}, directory, directory};
    ToolContext context{directory, directory};
    int resolutions = 0;
    context.approvedAction = [&](const auto&) {
        if (++resolutions == 3) throw std::runtime_error("revoked");
        return action;
    };
    context.ask = [&](const auto& request) {
        EXPECT_TRUE(request.manuallyApproved);
        EXPECT_EQ(request.toolName, "write");
        EXPECT_EQ(request.metadata.at("arguments"), action.arguments);
    };
    EXPECT_THROW(replay.execute({{"id", "id"}}, context), std::runtime_error);
    EXPECT_FALSE(fs::exists(directory / "file"));
    action.workspace = "/";
    EXPECT_THROW(replay.execute({{"id", "id"}}, context), std::runtime_error);
    action.workspace = directory;
    action.directory = "/";
    EXPECT_THROW(replay.execute({{"id", "id"}}, context), std::runtime_error);
    context.checkCancelled = [] { throw core::Cancelled(); };
    EXPECT_THROW(replay.execute({{"id", "id"}}, context), core::Cancelled);
}
}
