#include <daemon/memory/memory_store.hpp>
#include <daemon/memory/memory_tools.hpp>
#include <agent-runtime/common/path_resolution.hpp>
#include <agent-runtime/core/process.hpp>
#include <gtest/gtest.h>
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
    const auto edited = reopened.update(edit);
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
