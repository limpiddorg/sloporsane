#include <daemon/memory/memory_store.hpp>
#include <daemon/memory/memory_tools.hpp>
#include <daemon/session/session_history_service.hpp>
#include <agent-runtime/conversation/messages/message_json.hpp>
#include <agent-runtime/common/path_resolution.hpp>
#include <agent-runtime/core/process.hpp>
#include <gtest/gtest.h>
#include <algorithm>
#include <cstdlib>
#include <future>
#include <optional>
#include <regex>

namespace {
namespace fs = std::filesystem;

class MemoryStoreTest : public testing::Test {
protected:
    fs::path directory, workspace;
    std::optional<std::string> oldData;
    const MemoryEntry example{{}, "repository", "Build", "Local build instructions", "Run cmake --build build-ai", {}, "session-a"};

    void git(const fs::path& cwd, const std::vector<std::string>& args) {
        const auto result = core::runProcess("git", args, cwd);
        if (result.exitCode) throw std::runtime_error(result.error);
    }

    void SetUp() override {
        if (const auto* data = std::getenv("XDG_DATA_HOME")) oldData = data;
        const auto root = fs::current_path() / "build-ai";
        fs::create_directories(root);
        auto pattern = (root / "memory-XXXXXX").string();
        ASSERT_NE(mkdtemp(pattern.data()), nullptr);
        directory = pattern;
        ASSERT_EQ(setenv("XDG_DATA_HOME", (directory / "data").c_str(), 1), 0);
        // Stop Git discovery before it reaches the enclosing source checkout.
        git(directory, {"init", "--bare", "--template="});
        workspace = directory / "workspace";
        fs::create_directories(workspace);
    }

    void TearDown() override {
        if (oldData) setenv("XDG_DATA_HOME", oldData->c_str(), 1); else unsetenv("XDG_DATA_HOME");
        if (!directory.empty()) fs::remove_all(directory);
    }
};

TEST_F(MemoryStoreTest, PersistsSummariesAndEditsWithoutLosingProvenance) {
    const auto saved = MemoryStore(workspace).save(example);
    EXPECT_FALSE(saved.id.empty());
    EXPECT_TRUE(std::regex_match(saved.date, std::regex(R"(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{3}Z)")));
    const auto path = directory / "data/sos/memory.sqlite";
    EXPECT_EQ(PathResolution::memoryFile(), path);
    EXPECT_EQ(fs::status(path).permissions(), fs::perms::owner_read | fs::perms::owner_write);
    MemoryStore reopened(workspace);
    const auto entries = reopened.list("repository");
    ASSERT_EQ(entries.size(), 1u);
    EXPECT_EQ(entries[0].id, saved.id);
    EXPECT_EQ(entries[0].scope, example.scope);
    EXPECT_EQ(entries[0].title, example.title);
    EXPECT_EQ(entries[0].description, example.description);
    EXPECT_EQ(entries[0].date, saved.date);
    EXPECT_EQ(entries[0].sourceSession, example.sourceSession);
    EXPECT_TRUE(entries[0].content.empty());
    auto edit = reopened.read(saved.id);
    EXPECT_EQ(edit.content, example.content);
    edit.sourceSession = "another-session";
    edit.content = "Build with Ninja";
    const auto edited = reopened.update(edit).after;
    EXPECT_EQ(edited.id, saved.id);
    EXPECT_EQ(edited.sourceSession, example.sourceSession);
    EXPECT_EQ(MemoryStore(workspace).read(saved.id).content, edit.content);
    const auto latest = reopened.save(example);
    const auto recent = reopened.list("repository", 1);
    ASSERT_EQ(recent.size(), 1u);
    EXPECT_EQ(recent.front().id, latest.id);
    reopened.remove(saved.id);
    EXPECT_THROW(reopened.read(saved.id), std::invalid_argument);
    EXPECT_THROW(reopened.update(saved), std::invalid_argument);
    EXPECT_THROW(reopened.remove(saved.id), std::invalid_argument);
}

TEST_F(MemoryStoreTest, SharesAcrossWorktreesButNotClonesEvenById) {
    git(workspace, {"init", "--template="});
    git(workspace, {"-c", "user.name=Test", "-c", "user.email=test@example.invalid", "-c", "commit.gpgSign=false",
        "commit", "--allow-empty", "-m", "Base"});
    const auto linked = directory / "linked", clone = directory / "clone";
    git(workspace, {"worktree", "add", "--detach", linked.string()});
    git(workspace, {"clone", "--template=", ".", clone.string()});
    fs::create_directories(linked / "nested");
    MemoryStore primary(workspace), shared(linked / "nested"), separate(clone);
    auto saved = primary.save(example);
    EXPECT_EQ(shared.read(saved.id).content, example.content);
    saved.title = "Shared build";
    shared.update(saved);
    EXPECT_EQ(primary.read(saved.id).title, saved.title);
    EXPECT_TRUE(separate.list("repository").empty());
    EXPECT_THROW(separate.read(saved.id), std::invalid_argument);
    EXPECT_THROW(separate.update(saved), std::invalid_argument);
    saved.scope = "global";
    EXPECT_THROW(separate.update(saved), std::invalid_argument);
    EXPECT_THROW(separate.remove(saved.id), std::invalid_argument);
    EXPECT_EQ(primary.read(saved.id).scope, "repository");
    auto global = example;
    global.scope = "global";
    const auto common = primary.save(global);
    EXPECT_EQ(separate.read(common.id).scope, "global");
    EXPECT_EQ(separate.list("global").size(), 1u);
    separate.remove(common.id);
    EXPECT_TRUE(primary.list("global").empty());
}

TEST_F(MemoryStoreTest, RefusesAnInsecureDatabaseOrSymlink) {
    MemoryStore store(workspace);
    const auto path = PathResolution::memoryFile();
    fs::permissions(path, fs::perms::others_read, fs::perm_options::add);
    EXPECT_THROW(store.save(example), std::runtime_error);
    fs::permissions(path, fs::perms::others_read, fs::perm_options::remove);
    fs::rename(path, directory / "elsewhere");
    fs::create_symlink(directory / "elsewhere", path);
    EXPECT_THROW(MemoryStore{workspace}, std::runtime_error);
}

TEST_F(MemoryStoreTest, UsesCanonicalDirectoryOutsideGit) {
    fs::create_directory_symlink(workspace, directory / "alias");
    fs::create_directories(workspace / "child");
    const auto saved = MemoryStore(workspace).save(example);
    EXPECT_EQ(MemoryStore(directory / "alias").read(saved.id).title, saved.title);
    EXPECT_THROW(MemoryStore(workspace / "child").read(saved.id), std::invalid_argument);
}

TEST_F(MemoryStoreTest, RejectsInvalidFieldsAndCommonCredentialsBeforeStorage) {
    MemoryStore store(workspace);
    EXPECT_THROW(store.list("all"), std::invalid_argument);
    auto invalid = example;
    invalid.scope = "other";
    EXPECT_THROW(store.save(invalid), std::invalid_argument);
    for (auto field : {&MemoryEntry::title, &MemoryEntry::description, &MemoryEntry::content}) {
        for (const auto& value : {"  \t\n", "-----BEGIN RSA PRIVATE KEY-----", "Authorization: Bearer abcdef1234",
            "OPENAI_API_KEY=dummy", "{\"password\":\"dummy\"}", "sk-test-fake-credential", "https://user:dummy@host/"}) {
            invalid = example;
            invalid.*field = value;
            EXPECT_THROW(store.save(invalid), std::invalid_argument);
        }
    }
    EXPECT_TRUE(store.list("repository").empty());
    auto maximum = example;
    maximum.title.assign(120, 'a');
    maximum.description.assign(400, 'b');
    maximum.content.assign(16000, 'c');
    const auto saved = store.save(maximum);
    for (auto field : {&MemoryEntry::title, &MemoryEntry::description, &MemoryEntry::content}) {
        invalid = saved;
        invalid.*field += 'd';
        EXPECT_THROW(store.update(invalid), std::invalid_argument);
    }
    invalid = saved;
    invalid.content = "token: dummy";
    EXPECT_THROW(store.update(invalid), std::invalid_argument);
    EXPECT_EQ(store.read(saved.id).content, maximum.content);
}

TEST_F(MemoryStoreTest, IndependentWorkersDoNotLoseEntries) {
    auto save = [&] { return MemoryStore(workspace).save(example).id; };
    auto worker = std::async(std::launch::async, save);
    const auto id = save();
    EXPECT_NE(worker.get(), id);
    EXPECT_EQ(MemoryStore(workspace).list("repository").size(), 2u);
}

TEST_F(MemoryStoreTest, ConcurrentUpdatesEachCaptureTheVersionTheyReplaced) {
    MemoryStore store(workspace);
    const auto saved = store.save(example);
    const auto replace = [&](const std::string& text) {
        auto entry = saved;
        entry.content = text;
        return store.update(entry);
    };
    auto worker = std::async(std::launch::async, replace, "First worker");
    auto local = replace("Second worker");
    auto other = worker.get();
    if (other.before.content == saved.content) std::swap(local, other);
    EXPECT_EQ(local.before.content, saved.content);
    EXPECT_EQ(other.before.content, local.after.content);
    EXPECT_EQ(store.read(saved.id).content, other.after.content);
    EXPECT_THROW(store.update(saved, [] { throw std::runtime_error("Access revoked"); }), std::runtime_error);
    EXPECT_EQ(store.read(saved.id).content, other.after.content);
}

TEST_F(MemoryStoreTest, CatalogIsBoundedRefreshesAndNeverEntersConversationHistory) {
    auto access = std::make_shared<std::atomic<MemoryMode>>(MemoryMode::OFF);
    const auto source = memoryTools(access, "session-a", workspace, false, true);
    EXPECT_TRUE(source(workspace).catalog.empty());
    EXPECT_FALSE(fs::exists(PathResolution::memoryFile()));
    MemoryStore store(workspace);
    const auto local = store.save(example);
    auto global = example;
    global.scope = "global";
    global.description.assign(400, 'b');
    for (int i = 0; i < 30; ++i) store.save(global);
    access->store(MemoryMode::READ_ONLY);
    const auto before = source(workspace);
    ASSERT_EQ(before.tools.size(), 1u);
    EXPECT_EQ(before.tools[0]->getDefinition().id, "memory_read");
    EXPECT_LE(before.catalog.size(), 8192u);
    EXPECT_TRUE(before.catalog.contains(local.id));
    EXPECT_TRUE(before.catalog.contains(global.description));
    EXPECT_FALSE(before.catalog.contains(example.content));
    Conversation conversation(ProviderFormat::OPENAI_RESPONSES);
    conversation.setMemoryCatalog(before.catalog);
    conversation.append(Message{"user", MessageRole::USER, {TextContent{"Hello"}}});
    conversation.setMemoryCatalog(source(workspace).catalog);
    EXPECT_EQ(conversation.getProviderFormat().size(), 2u);
    EXPECT_EQ(conversation.getMessages().size(), 1u);
    store.remove(local.id);
    conversation.setMemoryCatalog(source(workspace).catalog);
    EXPECT_FALSE(conversation.getProviderFormat().dump().contains(local.id));
    EXPECT_EQ(conversation.getProviderFormat().size(), 2u);
    access->store(MemoryMode::OFF);
    conversation.setMemoryCatalog(source(workspace).catalog);
    EXPECT_EQ(conversation.getProviderFormat().size(), 1u);
    EXPECT_TRUE(conversation.getProviderFormat().dump().contains("Hello"));
}

TEST_F(MemoryStoreTest, MemoryDiffsRecordEachReplacementAndRemainLazyAfterDeletionAndReopen) {
    using Json = nlohmann::json;
    MemoryStore store(workspace);
    const auto entry = store.save({{}, "repository", "Test policy", "Local suite", "Run smoke tests"});
    auto access = std::make_shared<std::atomic<MemoryMode>>(MemoryMode::READ_WRITE);
    const auto tools = memoryTools(access, "session-a", workspace, false, true)(workspace);
    const auto update = std::ranges::find_if(tools.tools, [](const auto& tool) {
        return tool->getDefinition().id == "memory_update";
    });
    ASSERT_NE(update, tools.tools.end());
    Json args{{"id", entry.id}, {"title", entry.title}, {"description", entry.description}, {"content", "Run unit tests"}};
    const auto first = (*update)->execute(args, ToolContext{workspace});
    const auto output = Json{{"id", entry.id}, {"scope", entry.scope}}.dump();
    EXPECT_EQ(first.output, output);
    EXPECT_EQ(first.metadata, Json({{"memory_diffs", Json::array({{{"title", "Test policy"},
        {"diff", "--- Test policy\n+++ Test policy\n@@ -1 +1 @@\n-Run smoke tests\n+Run unit tests\n"}}})}}));
    auto next = args;
    next["content"] = "Run all tests";
    const auto second = (*update)->execute(next, ToolContext{workspace});
    EXPECT_EQ(second.metadata.at("memory_diffs").at(0).at("diff"),
        "--- Test policy\n+++ Test policy\n@@ -1 +1 @@\n-Run unit tests\n+Run all tests\n");
    EXPECT_TRUE((*update)->execute(next, ToolContext{workspace}).metadata.empty());
    const std::vector<Message> history{
        {"user", MessageRole::USER, {TextContent{"Update policy"}}},
        {"calls", MessageRole::ASSISTANT, {ToolCallContent{"legacy", "memory_update", args},
            ToolCallContent{"first", "memory_update", args}, ToolCallContent{"second", "memory_update", next}}},
        {"results", MessageRole::TOOL, {ToolResultContent{"legacy", output},
            ToolResultContent{"first", first.output, false, {}, first.metadata},
            ToolResultContent{"second", second.output, false, {}, second.metadata}}}};
    const auto path = directory / "session";
    fs::create_directory(path);
    SessionJournal(path).append(history, 1);
    access->store(MemoryMode::OFF);
    store.remove(entry.id);
    auto journal = std::make_shared<SessionJournal>(path);
    SessionHistoryService service(journal);
    const auto group = service.activity("user/activity/0");
    EXPECT_EQ(group.at("kinds"), Json::array({"memory"}));
    EXPECT_FALSE(group.dump().contains("Test policy"));
    EXPECT_FALSE(group.dump().contains("memory_diffs"));
    EXPECT_FALSE(Json(journal->summaries()).dump().contains("memory_diffs"));
    EXPECT_EQ(journal->bytesRead(), 0);
    const auto metadata = [&](std::size_t index) {
        return service.detail("user/activity/0", index).at("activities").at(0).at("result").at("metadata");
    };
    EXPECT_TRUE(metadata(0).empty());
    EXPECT_EQ(metadata(1), first.metadata);
    EXPECT_EQ(metadata(2), second.metadata);
}

TEST_F(MemoryStoreTest, MemoryDiffsUseChangedFieldsOnlyAndSingleLineHeaders) {
    using Json = nlohmann::json;
    auto access = std::make_shared<std::atomic<MemoryMode>>(MemoryMode::READ_WRITE);
    auto tools = memoryTools(access, "session-a", workspace, false, true)(workspace);
    const auto run = [&](const std::string& name, const Json& args) {
        for (const auto& tool : tools.tools)
            if (tool->getDefinition().id == name) return tool->execute(args, ToolContext{workspace});
        throw std::logic_error("Missing memory tool");
    };
    Json args{{"title", "Original"}, {"description", "Local"}, {"content", "Details"}, {"scope", "global"}};
    const auto saved = run("memory_save", args);
    EXPECT_TRUE(saved.metadata.empty());
    Json target{{"id", Json::parse(saved.output).at("id")}};
    EXPECT_TRUE(run("memory_read", target).metadata.empty());
    args.erase("scope");
    args.update(target);
    args["title"] = "Policy\r\n+++ fake\u2028line";
    args["description"] = "Shared";
    const auto edited = run("memory_update", args);
    const auto& patches = edited.metadata.at("memory_diffs");
    ASSERT_EQ(patches.size(), 2u);
    EXPECT_EQ(patches.at(0).at("title"), "Policy  +++ fake line · Title");
    EXPECT_EQ(patches.at(1).at("title"), "Policy  +++ fake line · Description");
    for (const auto& patch : patches) {
        const auto title = patch.at("title").get<std::string>();
        EXPECT_TRUE(patch.at("diff").get<std::string>().starts_with("--- " + title + "\n+++ " + title + "\n@@ "));
    }
    EXPECT_TRUE(patches.at(0).at("diff").get<std::string>().contains("-Original\n"));
    EXPECT_TRUE(patches.at(1).at("diff").get<std::string>().contains("+Shared\n"));
    EXPECT_TRUE(run("memory_delete", target).metadata.empty());
    EXPECT_THROW(run("memory_update", args), std::invalid_argument);
}

TEST_F(MemoryStoreTest, ToolDispatchHonorsPhaseCurrentWorkspaceAndLiveRevocation) {
    auto access = std::make_shared<std::atomic<MemoryMode>>(MemoryMode::READ_WRITE);
    auto tools = memoryTools(access, "session-a", workspace, false, true)(workspace).tools;
    ASSERT_EQ(tools.size(), 4u);
    auto readOnly = memoryTools(access, "session-b", workspace, true, false)(workspace);
    ASSERT_EQ(readOnly.tools.size(), 1u);
    EXPECT_EQ(readOnly.tools.front()->getDefinition().id, "memory_read");
    const ToolContext here{workspace}, elsewhere{directory};
    MemoryStore store(workspace);
    auto entry = store.save(example);
    nlohmann::json args{{"id", entry.id}, {"title", "Changed"}, {"description", "Details"}, {"content", "Edited"}};
    for (const auto& tool : tools) {
        const auto id = tool->getDefinition().id;
        if (id == "memory_save") continue;
        EXPECT_THROW(tool->execute(args, elsewhere), std::invalid_argument);
        if (id == "memory_update") tool->execute(args, here);
        access->store(id == "memory_read" ? MemoryMode::OFF : MemoryMode::READ_ONLY);
        EXPECT_THROW(tool->execute(args, here), std::runtime_error);
        access->store(MemoryMode::READ_WRITE);
    }
    EXPECT_EQ(store.read(entry.id).content, "Edited");
    for (const auto& tool : tools)
        if (tool->getDefinition().id == "memory_delete") tool->execute(args, here);
    EXPECT_TRUE(store.list("repository").empty());
}
}
