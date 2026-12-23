#include <daemon/session/agent_worktree.hpp>
#include <daemon/walkthrough/walkthrough.hpp>
#include <daemon/session/worktree_listing.hpp>
#include <daemon/session/implementation_worktree.hpp>
#include <daemon/session/session_journal.hpp>
#include <daemon/snapshots/turn_files.hpp>
#include <agent-runtime/tools/fs/common.hpp>
#include <agent-runtime/common/path_resolution.hpp>
#include <gtest/gtest.h>
#include <cstdlib>
#include <fstream>

namespace {
namespace fs = std::filesystem;
class AgentWorktreeTest : public testing::Test {
protected:
    fs::path directory, repo;
    std::optional<std::string> oldData;
    void SetUp() override {
        const auto root = fs::current_path() / "build-ai";
        fs::create_directories(root);
        auto pattern = (root / "agent-worktree-XXXXXX").string();
        ASSERT_NE(mkdtemp(pattern.data()), nullptr);
        directory = pattern;
        repo = directory / "repo";
        fs::create_directories(repo);
        if (const auto* data = std::getenv("XDG_DATA_HOME")) oldData = data;
        setenv("XDG_DATA_HOME", (directory / "data").c_str(), 1);
        git(repo, {"init", "--template="});
        git(repo, {"config", "user.name", "Test"});
        git(repo, {"config", "user.email", "test@example.invalid"});
        fs_tools::writeText(repo / "file", "committed\n");
        git(repo, {"add", "."});
        git(repo, {"-c", "commit.gpgSign=false", "commit", "-m", "Base"});
    }
    void TearDown() override {
        if (oldData) setenv("XDG_DATA_HOME", oldData->c_str(), 1); else unsetenv("XDG_DATA_HOME");
        fs::remove_all(directory);
    }
    std::string git(const fs::path& cwd, const std::vector<std::string>& args) {
        const auto result = core::runProcess("git", args, cwd);
        if (result.exitCode) throw std::runtime_error(result.error);
        return result.output;
    }
    std::string readBytes(const fs::path& path) {
        std::ifstream stream(path, std::ios::binary);
        if (!stream) throw std::runtime_error("Cannot read test file: " + path.string());
        return {std::istreambuf_iterator<char>(stream), {}};
    }
};

TEST_F(AgentWorktreeTest, WalkthroughBrowsesCurrentHistoryAndConfirmsTheActualTree) {
    using namespace walkthrough;
    const auto sessions = directory / "sessions";
    fs::create_directories(sessions);
    const auto base = git(repo, {"rev-parse", "HEAD"}).substr(0,40);
    git(repo, {"checkout", "-b", "other"});
    git(repo, {"commit", "--allow-empty", "-m", "Other branch"});
    const auto other = git(repo, {"rev-parse", "HEAD"}).substr(0,40);
    git(repo, {"checkout", "-b", "feature", base});
    for (int i = 0; i < 29; ++i) git(repo, {"commit", "--allow-empty", "-m", "Step " + std::to_string(i)});
    fs_tools::writeText(repo / "file", "new\n");
    git(repo, {"commit", "-am", "Fix [search]"});
    fs_tools::writeText(repo / "extra", "local\n");
    const auto history = run(sessions, repo, {"history"}, {});
    ASSERT_EQ(history.at("commits").size(), 30);
    EXPECT_EQ(history["commits"][0]["subject"], "Fix [search]");
    EXPECT_EQ(history["commits"][0]["hash"], history["head"]);
    EXPECT_EQ(history["more"], true);
    Request older{"history", {}, history.at("head").get<std::string>()};
    older.offset = 30;
    const auto page = run(sessions, repo, older, {});
    EXPECT_EQ(page["more"], false);
    ASSERT_EQ(page["commits"].size(), 1);
    EXPECT_EQ(page["commits"][0]["hash"], base);
    Request search{"history"};
    search.query = "[SEARCH]";
    EXPECT_EQ(run(sessions, repo, search, {}).at("commits").size(), 1);
    search.query = base.substr(0,8);
    EXPECT_EQ(run(sessions, repo, search, {}).at("commits")[0]["hash"], base);
    search.query = other;
    EXPECT_TRUE(run(sessions, repo, search, {}).at("commits").empty());
    const auto range = run(sessions,repo,{"preview","since",base},{}).at("preview");
    EXPECT_EQ(range["commits"],30);
    EXPECT_EQ(range["files"],2);
    EXPECT_EQ(range["added"],2);
    EXPECT_EQ(range["removed"],1);
    EXPECT_EQ(range["subject"],"Base");
    const auto committed = run(sessions,repo,{"preview","range",base},{}).at("preview");
    EXPECT_EQ(committed["files"],1);
    EXPECT_EQ(committed["commits"],30);
    const auto points = committed["graph"]["points"];
    ASSERT_EQ(points.size(),5);
    EXPECT_EQ(points[0]["hash"],base);
    EXPECT_EQ(points[1]["gap"],26);
    EXPECT_EQ(points[4]["hash"],history["head"]);
    Request outside{"preview","range",base};
    outside.end = other;
    EXPECT_THROW(run(sessions,repo,outside,{}),std::invalid_argument);
    EXPECT_TRUE(run(sessions,repo,{"list"},{}).at("entries").empty());
    Request confirm{"generate","since",base};
    confirm.confirmation = range.at("confirmation").get<std::string>();
    fs_tools::writeText(repo / "extra", "changed after preview\n");
    EXPECT_THROW(run(sessions,repo,confirm,{}),std::invalid_argument);
    git(repo, {"commit", "--allow-empty", "-m", "Moved"});
    EXPECT_THROW(run(sessions,repo,older,{}),std::invalid_argument);
    confirm.scope = "range";
    confirm.end = history.at("head");
    confirm.confirmation = committed.at("confirmation");
    EXPECT_THROW(run(sessions,repo,confirm,{}),std::invalid_argument);
}

TEST_F(AgentWorktreeTest, WalkthroughPickerHandlesMergedAndOversizedRanges) {
    using namespace walkthrough;
    const auto sessions = directory / "sessions";
    fs::create_directories(sessions);
    git(repo,{"branch","-M","main"});
    const auto base = git(repo,{"rev-parse","HEAD"}).substr(0,40);
    git(repo,{"checkout","-b","side"});
    fs_tools::writeText(repo/"file","side\n");
    git(repo,{"commit","-am","Side change"});
    const auto side = git(repo,{"rev-parse","HEAD"}).substr(0,40);
    git(repo,{"checkout","-b","topic",base});
    git(repo,{"commit","--allow-empty","-m","Sibling"});
    const auto sibling = git(repo,{"rev-parse","HEAD"}).substr(0,40);
    git(repo,{"merge","--no-edit","side"});
    Request request{"preview","range",side};
    request.end = sibling;
    EXPECT_THROW(run(sessions,repo,request,{}),std::invalid_argument);
    Request history{"history"};
    history.after = side;
    EXPECT_EQ(run(sessions,repo,history,{}).at("commits").size(),1);
    const auto merged = run(sessions,repo,{"preview","range",base},{}).at("preview");
    EXPECT_EQ(merged["commits"],3);
    EXPECT_EQ(merged["graph"]["points"][1]["gap"],2);
    fs_tools::writeText(repo/"file",std::string(620*1024,'x'));
    git(repo,{"commit","-am","Large file"});
    const auto large = run(sessions,repo,{"preview","range",base},{}).at("preview");
    EXPECT_TRUE(large.contains("error"));
    EXPECT_FALSE(large.contains("confirmation"));
    EXPECT_EQ(large["graph"]["points"][0]["hash"],base);
}

TEST_F(AgentWorktreeTest, WalkthroughPickerSeparatesCommitRangesAndLocalSnapshots) {
    using namespace walkthrough;
    using Json = nlohmann::json;
    const auto sessions = directory / "sessions";
    fs::create_directories(sessions);
    git(repo,{"branch","-M","main"});
    const auto list = [&] { return run(sessions,repo,{"list","range"},{}); };
    const auto base = list().at("tip").at("hash").get<std::string>();
    EXPECT_FALSE(list().contains("start"));
    git(repo,{"checkout","-b","topic"});
    const auto commit = [&](const std::string& value) {
        fs_tools::writeText(repo/"file",value+"\n");
        git(repo,{"commit","-am",value});
        return git(repo,{"rev-parse","HEAD"}).substr(0,40);
    };
    const auto first = commit("one");
    const auto second = commit("two");
    const auto head = commit("three");
    fs_tools::writeText(repo/"file","dirty\n");
    fs_tools::writeText(repo/"extra","not committed\n");
    EXPECT_EQ(list()["start"]["hash"],base);
    Request history{"history", "range",head};
    history.after = first;
    EXPECT_EQ(run(sessions,repo,history,{}).at("commits").size(),2);
    history.query = base;
    EXPECT_TRUE(run(sessions,repo,history,{}).at("commits").empty());
    Json input;
    auto generate = [&](const std::string&, const std::string& data) {
        input = Json::parse(data);
        return R"({"title":"Value","overview":"New value","how":"Constant","blocks":[],"decisions":[],"insights":[]})";
    };
    Request create{"preview","range",base};
    create.end = first;
    const auto preview = run(sessions,repo,create,{}).at("preview");
    EXPECT_EQ(preview["commits"],1);
    EXPECT_EQ(preview["files"],1);
    EXPECT_EQ(preview["graph"]["target"],"main");
    EXPECT_EQ(preview["graph"]["points"].size(),4);
    create.action = "generate";
    create.confirmation = preview.at("confirmation");
    fs_tools::writeText(repo/"file","more dirt\n");
    const auto doc = run(sessions,repo,create,generate).at("document");
    EXPECT_EQ(doc["head"],first);
    EXPECT_EQ(doc["tree"],git(repo,{"rev-parse",first+"^{tree}"}).substr(0,40));
    EXPECT_EQ(input["code"]["file"],"one\n");
    EXPECT_FALSE(input.dump().contains("dirt"));
    EXPECT_FALSE(input.dump().contains("three"));
    EXPECT_TRUE(list()["entries"][0]["compatible"]);
    create.end = second;
    EXPECT_THROW(run(sessions,repo,create,generate),std::invalid_argument);
    Request local{"preview","snapshot"};
    local.confirmation = run(sessions,repo,local,{}).at("preview").at("confirmation");
    local.action = "generate";
    EXPECT_EQ(run(sessions,repo,local,generate)["document"]["files"].size(),2);
    EXPECT_FALSE(list()["entries"][0]["compatible"]);
    EXPECT_THROW(run(sessions,repo,{"preview","range",{},2,1},{}),std::invalid_argument);
    Request update{"preview","range",{},1,1};
    update.end = first;
    EXPECT_THROW(run(sessions,repo,update,{}),std::invalid_argument);
    update.end = second;
    const auto extension = run(sessions,repo,update,{}).at("preview");
    EXPECT_EQ(extension["commits"],1);
    update.confirmation = extension.at("confirmation");
    update.action = "update";
    const auto updated = run(sessions,repo,update,generate).at("document");
    EXPECT_EQ(updated["base"],base);
    EXPECT_EQ(updated["head"],second);
    EXPECT_TRUE(input.dump().contains("-one"));
    EXPECT_TRUE(input.dump().contains("-committed"));
    const auto entries = list().at("entries");
    EXPECT_EQ(entries[0]["version"],2);
    EXPECT_GT(entries[0]["created"],0);
    EXPECT_TRUE(entries[0]["compatible"]);
    EXPECT_FALSE(entries[2]["compatible"]);
    EXPECT_EQ(run(sessions,repo,{"open",{},{},1,1},{}).at("document"),doc);
    git(repo,{"branch","-M","main"});
    EXPECT_EQ(list()["start"]["hash"],second);
    EXPECT_FALSE(list()["entries"][0]["compatible"]);
}

TEST_F(AgentWorktreeTest, FlowValidationSummarizesOnlyObservedChangesAfterLegacyBoundary) {
    const auto sessions = directory / "sessions";
    fs::create_directories(sessions / "validation");
    SessionInfo info;
    info.id = "validation";
    info.workspace = repo;
    SessionJournal journal(sessions / info.id);
    journal.save({{"source", MessageRole::USER, {TextContent{"Source task"}}},
        {"flow_validation_validation", MessageRole::SYSTEM, {TextContent{"Legacy marker"}}}}, info);
    EXPECT_TRUE(journal.validationDiscussion(info.id).empty());
    journal.append({{"request", MessageRole::USER, {TextContent{"Add a test"}}},
        {"call", MessageRole::ASSISTANT, {ToolCallContent{"cmd", "bash", {{"command", "private"}}}}},
        {"result", MessageRole::TOOL, {ToolResultContent{"cmd", "private output", false}}},
        {"answer", MessageRole::ASSISTANT, {TextContent{"Test added"}}}}, 1);
    auto shell = walkthrough::observe(sessions, info, "request")(repo, {}, "bash", "");
    ASSERT_TRUE(shell);
    fs_tools::writeText(repo / "test.cpp", "test");
    shell();
    fs_tools::writeText(repo / "unrelated", "another agent");
    const std::string discussion = "\n\nUser: Add a test\n\nAssistant: Test added";
    EXPECT_EQ(journal.validationDiscussion(info.id), discussion + "\n\nChanges during validation:\n- Changed test.cpp");
    auto revert = walkthrough::observe(sessions, info, "revert")(repo, {}, "bash", "");
    ASSERT_TRUE(revert);
    fs::remove(repo / "test.cpp");
    revert();
    EXPECT_EQ(journal.validationDiscussion(info.id), discussion);
}

TEST_F(AgentWorktreeTest, WalkthroughTracksPrivateSourcesAndUpdatesOnlyWhenContentChanges) {
    using namespace walkthrough;
    using Json = nlohmann::json;
    const auto sessions = directory / "sessions";
    fs::create_directories(sessions / "s1");
    SessionInfo info;
    info.id = "s1";
    info.workspace = repo;
    info.title = "Value changes";
    SessionJournal(sessions / info.id).save({Message{"m", MessageRole::USER, {TextContent{"Private request"}}}}, info);
    const auto observer = observe(sessions, info, "m");
    auto edit = observer(repo, {repo / "file"}, "edit", "Use the new value");
    ASSERT_TRUE(edit);
    fs_tools::writeText(repo / "file", "first\n");
    edit();
    auto shell = observer(repo, {}, "bash", "");
    ASSERT_TRUE(shell);
    fs_tools::writeText(repo / "file", "second\n");
    shell();
    EXPECT_EQ(changedPaths(sessions, info.id, "m"), std::vector<std::string>{"file"});
    EXPECT_TRUE(changedPaths(sessions, info.id, "other").empty());
    EXPECT_TRUE(changedPaths(sessions, "other", "m").empty());
    const auto index = readBytes(repo / ".git/index");
    const auto base = git(repo, {"rev-parse", "HEAD"}).substr(0,40);
    Json input;
    auto generate = [&](const std::string&, const std::string& data) {
        input = Json::parse(data);
        return R"({"title":"Value","overview":"New value","how":"Constant","blocks":[],"decisions":[],"insights":[{"path":"file","text":"Value changed"}],"activity":"private"})";
    };
    const auto preview = run(sessions,repo,{"preview","snapshot"},{}).at("preview");
    EXPECT_EQ(preview["conversations"][0]["title"],info.title);
    EXPECT_EQ(preview["conversations"][0]["activities"],2);
    EXPECT_FALSE(preview.dump().contains("Private request"));
    const auto doc = run(sessions,repo,{"generate","local"},generate).at("document");
    EXPECT_FALSE(doc.dump().contains(info.title));
    EXPECT_EQ(input.at("privateContext").size(),1);
    EXPECT_EQ(input["privateContext"][0]["intent"], "Private request");
    EXPECT_FALSE(doc.dump().contains("private"));
    EXPECT_EQ(readBytes(repo / ".git/index"),index);
    EXPECT_EQ(doc["base"],base);
    git(repo,{"commit","-am","Save already covered change"});
    const auto saved = run(sessions,repo,{"list"},{}).at("resume");
    EXPECT_EQ(saved["base"],base);
    EXPECT_EQ(saved["id"],1);
    EXPECT_EQ(run(sessions,repo,{"preview",{},{},1,1},{}).at("preview")["unchanged"],true);
    EXPECT_TRUE(run(sessions,repo,{"update",{},{},1,1},{}).at("unchanged").get<bool>());
    fs_tools::writeText(repo / "new file", "additional\n");
    Request resume{"update",{},{},1,1};
    resume.confirmation = run(sessions,repo,{"preview",{},{},1,1},{}).at("preview").at("confirmation").get<std::string>();
    auto updated = run(sessions,repo,resume,generate);
    EXPECT_EQ(updated["document"]["version"],2);
    EXPECT_EQ(input.at("changedPaths"),Json::array({"new file"}));
    EXPECT_TRUE(input.at("updateDiff").get<std::string>().contains("+additional"));
    EXPECT_FALSE(input.at("updateDiff").get<std::string>().contains("+second"));
    EXPECT_TRUE(input.at("finalDiff").get<std::string>().contains("+second"));
    EXPECT_THROW(run(sessions,repo,{"update",{},{},1,1},generate),std::runtime_error);
    forget(sessions,info.id);
    EXPECT_EQ(run(sessions,repo,{"open",{},{},1,1},{}).at("document"),doc);
    EXPECT_EQ(run(sessions,repo,{"list"},{}).at("entries").size(),2);
    run(sessions,repo,{"generate","since",base},generate);
    EXPECT_TRUE(input.at("privateContext").empty());
    EXPECT_EQ(run(sessions,repo,{"list"},{}).at("resume")["id"],2);
    fs_tools::writeText(repo / "file", "third\n");
    run(sessions,repo,{"update",{},{},1,2},generate);
    const auto latest = run(sessions,repo,{"list"},{}).at("resume");
    EXPECT_EQ(latest["id"],1);
    EXPECT_EQ(latest["version"],3);
    git(repo,{"checkout","-b","unrelated"});
    EXPECT_FALSE(run(sessions,repo,{"list"},{}).contains("resume"));
    EXPECT_THROW(run(sessions,repo,{"generate","since","--help"},generate),std::runtime_error);
}

TEST_F(AgentWorktreeTest, WalkthroughKeepsImagesAndHistoryAcrossWorktreesWithoutReadingInternalFiles) {
    using namespace walkthrough;
    using Json = nlohmann::json;
    const auto sessions = directory / "sessions";
    fs::create_directories(sessions);
    const auto base = git(repo, {"rev-parse", "HEAD"}).substr(0,40);
    git(repo, {"checkout", "-b", "topic"});
    fs_tools::writeText(repo / "file", "branch change\n");
    git(repo, {"commit", "-am", "Feature"});
    fs::create_directories(repo / ".sos/tool-output");
    fs_tools::writeText(repo / ".sos/tool-output/raw", "DO_NOT_READ");
    fs_tools::writeText(repo / "sample.png", std::string("\x89PNG\r\n\x1a\n\0", 9));
    auto generate = [](const std::string&, const std::string& data) {
        EXPECT_FALSE(data.contains("DO_NOT_READ"));
        return R"({"title":"Feature","overview":"New UI","how":"Render","blocks":[{"kind":"image","path":"sample.png"},{"kind":"flow","items":["Render"],"paths":["file"]}],"insights":[],"decisions":[]})";
    };
    const auto doc = run(sessions, repo, {"generate", "branch", base}, generate).at("document");
    EXPECT_EQ(doc["files"].size(), 2);
    EXPECT_EQ(doc["content"]["blocks"][0]["data"], "data:image/png;base64,iVBORw0KGgoA");
    const auto other = directory / "other";
    git(repo, {"worktree", "add", "--detach", other.string()});
    EXPECT_FALSE(run(sessions,other,{"list"},{}).contains("resume"));
    EXPECT_EQ(run(sessions, other, {"open", {}, {}, 1, 1}, {}).at("document"), doc);
    EXPECT_THROW(run(sessions, other, {"update", {}, {}, 1, 1}, generate), std::invalid_argument);
    const auto revised = run(sessions, other, {"update", {}, base, 1, 1}, generate).at("document");
    EXPECT_EQ(revised["version"], 2);
    EXPECT_FALSE(revised["files"].contains("sample.png"));
    EXPECT_EQ(run(sessions, other, {"open", {}, {}, 1, 1}, {}).at("document"), doc);
}

TEST_F(AgentWorktreeTest, CreatesFromHeadWithoutTouchingDirtyFilesIndexOrHooks) {
    fs_tools::writeText(repo / "file", "staged\n"); git(repo, {"add", "file"});
    fs_tools::writeText(repo / "file", "dirty\n");
    fs::create_directories(repo / ".sos");
    fs_tools::writeText(repo / ".sos/mcps.json", "local configuration");
    const auto status = git(repo, {"status", "--porcelain"});
    const auto index = readBytes(repo / ".git/index");
    fs_tools::writeText(repo / ".git/hooks/post-checkout", "#!/bin/sh\necho called > '" + (directory / "hook").string() + "'\n");
    fs::permissions(repo / ".git/hooks/post-checkout", fs::perms(0755));
    AgentWorktree worktrees(repo);
    const auto target = worktrees.create("feature");
    EXPECT_EQ(target.filename(), "feature");
    EXPECT_EQ(target.parent_path().parent_path(), fs::canonical(PathResolution::workspacesDirectory()));
    EXPECT_TRUE(target.parent_path().filename().string().starts_with("repo-"));
    EXPECT_EQ(target.parent_path().filename().string().size(), 5 + 16);
    EXPECT_EQ(git(target, {"branch", "--show-current"}), "sos/feature\n");
    EXPECT_EQ(fs_tools::readText(target / "file"), "committed\n");
    EXPECT_FALSE(fs::exists(target / ".sos"));
    EXPECT_FALSE(fs::exists(directory / "hook"));
    EXPECT_EQ(git(repo, {"status", "--porcelain"}), status);
    EXPECT_EQ(readBytes(repo / ".git/index"), index);
    EXPECT_EQ(git(target, {"rev-parse", "HEAD"}), git(repo, {"rev-parse", "HEAD"}));
    EXPECT_THROW(worktrees.create("feature"), std::runtime_error);
    EXPECT_THROW(worktrees.create("../escape"), std::invalid_argument);
}

TEST_F(AgentWorktreeTest, SharesRepositoryStorageFromLinkedWorktreesAndSymlinks) {
    const auto first = AgentWorktree(repo).create("first");
    const auto second = AgentWorktree(first).create("second");
    EXPECT_EQ(first.parent_path(), second.parent_path());
    const auto alias = directory / "alias";
    fs::create_directory_symlink(repo, alias);
    const auto third = AgentWorktree(alias).create("third");
    EXPECT_EQ(first.parent_path(), third.parent_path());
}

TEST_F(AgentWorktreeTest, SeparatesClonesWithTheSameRepositoryName) {
    const auto clone = directory / "other" / "repo";
    fs::create_directories(clone.parent_path());
    git(repo, {"clone", "--no-hardlinks", repo.string(), clone.string()});
    const auto first = AgentWorktree(repo).create("test");
    const auto second = AgentWorktree(clone).create("test");
    EXPECT_NE(first.parent_path(), second.parent_path());
    EXPECT_TRUE(second.parent_path().filename().string().starts_with("repo-"));
    EXPECT_EQ(git(second, {"branch", "--show-current"}), "sos/test\n");
}

TEST_F(AgentWorktreeTest, KeepsLegacyWorktreesSelectableWithoutMovingOrRenamingThem) {
    const auto legacy = directory / "data" / "sos" / "agent-workspaces" / "legacy";
    fs::create_directories(legacy.parent_path());
    git(repo, {"worktree", "add", "-b", "sos/agent/legacy", legacy.string()});
    const auto fresh = AgentWorktree(legacy).create("fresh");
    EXPECT_EQ(AgentWorktree(repo).select(legacy), fs::canonical(legacy));
    EXPECT_EQ(git(legacy, {"branch", "--show-current"}), "sos/agent/legacy\n");
    EXPECT_NE(legacy.parent_path(), fresh.parent_path());
    EXPECT_EQ(AgentWorktree(repo).list().size(), 3);
}

TEST_F(AgentWorktreeTest, RemovesCleanWorktreeButKeepsItsBranch) {
    AgentWorktree worktrees(repo);
    const auto target = worktrees.create("delete");
    EXPECT_TRUE(worktrees.list().front().value("primary", false));
    worktrees.remove(target, {repo});
    EXPECT_FALSE(fs::exists(target));
    EXPECT_EQ(worktrees.list().size(), 1);
    EXPECT_FALSE(git(repo, {"show-ref", "--verify", "refs/heads/sos/delete"}).empty());
}

TEST_F(AgentWorktreeTest, RemovesIgnoredReadOnlyCachesWithoutFollowingSymlinks) {
    AgentWorktree manager(repo);
    fs_tools::writeText(repo / ".git/info/exclude", "/cache/\n");
    const auto outside = directory / "outside";
    fs_tools::writeText(outside / "keep", "untouched\n");
    fs::permissions(outside / "keep", fs::perms(0400));
    fs::permissions(outside, fs::perms(0500));

    const auto confirmed = manager.create("confirmed");
    const auto legacy = manager.create("legacy");
    const fs::path module = "cache/pkg/mod/example@v1";
    for (const auto& target : {confirmed, legacy}) {
        fs_tools::writeText(target / module / "src/main.go", "package main\n");
        fs::create_directory_symlink(outside, target / module / "link");
        fs::create_hard_link(outside / "keep", target / module / "linked-file");
        fs::permissions(target / module / "src", fs::perms(0500));
        fs::permissions(target / module, fs::perms(0500));
    }

    const auto plan = manager.deletionPlan({confirmed.string()}).at("targets").front();
    EXPECT_FALSE(plan.at("dirty").get<bool>());
    fs_tools::writeText(confirmed / "untracked", "unsaved");
    EXPECT_THROW(manager.removeConfirmed(plan), std::logic_error);
    EXPECT_THROW(manager.remove(confirmed, {}), std::runtime_error);
    EXPECT_EQ(fs::status(confirmed / module).permissions(), fs::perms(0500));
    EXPECT_EQ(fs::status(confirmed / module / "src").permissions(), fs::perms(0500));
    fs::remove(confirmed / "untracked");

    EXPECT_NO_THROW(manager.removeConfirmed(plan));
    EXPECT_NO_THROW(manager.remove(legacy, {}));
    EXPECT_FALSE(fs::exists(confirmed));
    EXPECT_FALSE(fs::exists(legacy));
    EXPECT_EQ(manager.list().size(), 1);
    EXPECT_EQ(fs::status(outside).permissions(), fs::perms(0500));
    fs::permissions(outside, fs::perms(0700));
    EXPECT_EQ(fs::status(outside / "keep").permissions(), fs::perms(0400));
    EXPECT_EQ(readBytes(outside / "keep"), "untouched\n");
}

TEST_F(AgentWorktreeTest, ReviewsWholeBatchAndKeepsBranchesAfterExplicitLoss) {
    AgentWorktree manager(repo);
    const auto first = manager.create("first");
    const auto second = manager.create("second");
    const auto manual = directory / "external";
    git(repo, {"worktree", "add", "--detach", manual.string()});
    git(repo, {"switch", "-c", "different-primary"});
    EXPECT_THROW(manager.deletionPlan({first.string(), manual.string()}), std::logic_error);
    EXPECT_THROW(manager.deletionPlan({repo.string()}), std::logic_error);
    EXPECT_THROW(manager.deletionPlan({first.string(), first.string()}), std::invalid_argument);
    const auto plan = AgentWorktree(first).deletionPlan({first.string(), second.string()});
    EXPECT_EQ(plan.at("primary").at("branch"), "refs/heads/different-primary");
    fs_tools::writeText(second / "untracked", "unsaved");
    EXPECT_THROW(manager.removeConfirmed(plan.at("targets")[1]), std::logic_error);
    git(repo, {"worktree", "lock", "--reason", "reserved", second.string()});
    EXPECT_THROW(manager.deletionPlan({first.string(), second.string()}), std::runtime_error);
    EXPECT_TRUE(fs::exists(first));
    git(repo, {"worktree", "unlock", second.string()});
    const auto reviewed = manager.deletionPlan({first.string(), second.string()});
    EXPECT_TRUE(reviewed.at("targets")[1].at("dirty"));
    fs_tools::writeText(second / "another", "new risk");
    git(second, {"add", "another"});
    EXPECT_THROW(manager.removeConfirmed(reviewed.at("targets")[1]), std::logic_error);
    git(second, {"reset", "--", "another"});
    fs::remove(second / "another");
    for (const auto& target : reviewed.at("targets")) manager.removeConfirmed(target);
    EXPECT_FALSE(fs::exists(first));
    EXPECT_FALSE(fs::exists(second));
    EXPECT_TRUE(fs::exists(manual));
    EXPECT_FALSE(git(repo, {"show-ref", "--verify", "refs/heads/sos/second"}).empty());
}

TEST_F(AgentWorktreeTest, MeasuresIgnoredBuildArtifactsWithoutFollowingDirectoryLinks) {
    const auto target = AgentWorktree(repo).create("sizing");
    fs_tools::writeText(target / ".gitignore", "build/\n");
    fs::create_directory(target / "build");
    fs::create_directory_symlink(repo, target / "link");
    const auto before = AgentWorktree::diskUsage(target);
    EXPECT_FALSE(before.partial);
    fs_tools::writeText(repo / "outside", std::string(8192, 'x'));
    EXPECT_EQ(AgentWorktree::diskUsage(target).bytes, before.bytes);
    fs_tools::writeText(target / "build/output", std::string(8192, 'x'));
    const auto after = AgentWorktree::diskUsage(target);
    EXPECT_GT(after.bytes, before.bytes);
    fs::create_hard_link(target / "build/output", target / "build/another name");
    EXPECT_EQ(AgentWorktree::diskUsage(target).bytes, after.bytes);
    EXPECT_THROW(AgentWorktree::diskUsage(target / "missing"), std::runtime_error);
}

TEST_F(AgentWorktreeTest, RejectsPrimaryOpenedDirtyAndLockedWorktreeDeletion) {
    AgentWorktree worktrees(repo);
    const auto target = worktrees.create("protected");
    EXPECT_THROW(worktrees.remove(repo, {}), std::logic_error);
    EXPECT_THROW(worktrees.remove(target, {target}), std::logic_error);
    fs::create_directories(target / "subdir");
    EXPECT_THROW(worktrees.remove(target, {target / "subdir"}), std::logic_error);
    fs::remove(target / "subdir");
    fs_tools::writeText(target / "file", "dirty\n");
    EXPECT_THROW(worktrees.remove(target, {}), std::runtime_error);
    EXPECT_EQ(fs_tools::readText(target / "file"), "dirty\n");
    git(target, {"checkout", "--", "file"});
    fs_tools::writeText(target / "untracked", "keep\n");
    EXPECT_THROW(worktrees.remove(target, {}), std::runtime_error);
    fs::remove(target / "untracked");
    git(repo, {"worktree", "lock", target.string()});
    EXPECT_THROW(worktrees.remove(target, {}), std::runtime_error);
    EXPECT_TRUE(fs::exists(target));
}

TEST_F(AgentWorktreeTest, ListsAndSelectsManualWorktreesButRejectsOtherRepositories) {
    const auto manual = directory / "manual";
    git(repo, {"worktree", "add", "--detach", manual.string()});
    AgentWorktree worktrees(repo);
    EXPECT_EQ(worktrees.list().size(), 2);
    EXPECT_EQ(worktrees.select(manual), fs::canonical(manual));
    EXPECT_EQ(AgentWorktree(manual).select(repo), fs::canonical(repo));
    const auto foreign = directory / "foreign";
    fs::create_directories(foreign); git(foreign, {"init", "--template="});
    EXPECT_THROW(worktrees.select(foreign), std::invalid_argument);
    EXPECT_THROW(worktrees.select(repo / "file"), std::invalid_argument);
}

TEST_F(AgentWorktreeTest, ListsAndSelectsPathsWithSpacesAndGitEscapes) {
    const auto manual = directory / "manual space-é-\t-\n-\"-\\";
    git(repo, {"worktree", "add", "--detach", manual.string()});
    AgentWorktree worktrees(repo);
    EXPECT_EQ(worktrees.list().size(), 2);
    EXPECT_EQ(worktrees.select(manual), fs::canonical(manual));
    git(repo, {"config", "core.quotePath", "false"});
    EXPECT_EQ(worktrees.select(manual), fs::canonical(manual));
}

TEST(WorktreeListingTest, DecodesQuotedPathsAndPreservesOtherFields) {
    const auto fields = worktreeListingFields("worktree \"/tmp/a\\n\\t\\\"\\\\\\303\\251\"\nHEAD abc\ndetached\n\nworktree /tmp/plain space\nbare");
    ASSERT_EQ(fields.size(), 6);
    EXPECT_EQ(fields[0], "worktree /tmp/a\n\t\"\\é");
    EXPECT_EQ(fields[1], "HEAD abc");
    EXPECT_EQ(fields[2], "detached");
    EXPECT_EQ(fields[4], "worktree /tmp/plain space");
    EXPECT_EQ(fields[5], "bare");
    EXPECT_THROW(worktreeListingFields("worktree \"/tmp/\\q\""), std::runtime_error);
}

TEST(WorktreeListingTest, ReadsRawMultilinePathsFromOlderGit) {
    const auto fields = worktreeListingFields("worktree /tmp/first\n\nsecond\nHEAD 0123456789012345678901234567890123456789\ndetached\n");
    ASSERT_EQ(fields.size(), 3);
    EXPECT_EQ(fields[0], "worktree /tmp/first\n\nsecond");
    EXPECT_EQ(fields[2], "detached");
}

TEST_F(AgentWorktreeTest, ImplementImportsOnlyIntoSelectedAgentWorktree) {
    const auto active = AgentWorktree(repo).create("active");
    const auto store = directory / "implementation"; fs::create_directories(store);
    ImplementationWorktree implementation(store);
    const auto isolated = implementation.start(active, "test-implement");
    GitSnapshot snapshots(isolated);
    TurnSnapshot step; step.root = isolated.string(); step.before = snapshots.capture().tree;
    fs_tools::writeText(isolated / "file", "implemented\n");
    step.after = snapshots.capture().tree; step.complete = true;
    implementation.seal(0, step); implementation.import(0, step);
    EXPECT_EQ(fs_tools::readText(active / "file"), "implemented\n");
    EXPECT_EQ(fs_tools::readText(repo / "file"), "committed\n");
    implementation.close();
    EXPECT_TRUE(fs::is_directory(active));
}

TEST_F(AgentWorktreeTest, UndoRedoRetainsBothWorkspaceRootsAndPreflightsAllConflicts) {
    const auto active = AgentWorktree(repo).create("undo");
    const auto store = directory / "conversation"; fs::create_directories(store);
    SessionInfo info; info.id = "test"; info.workspace = repo;
    SessionJournal journal(store); journal.save({}, info);
    TurnFiles files(store); auto snapshot = files.prepare(repo, repo);
    snapshot.start = journal.count(); files.begin(snapshot);
    journal.append({Message{"user", MessageRole::USER, {TextContent{"Switch and work"}}}}, 1);
    files.mutate({}, [&] { fs_tools::writeText(repo / "file", "source change\n"); });
    files.switchWorkspace(active, active);
    files.mutate({}, [&] { fs_tools::writeText(active / "file", "target change\n"); });
    files.finish();
    fs_tools::writeText(repo / "file", "external change\n");
    EXPECT_THROW(TurnFiles::navigate(store, false), std::runtime_error);
    EXPECT_EQ(fs_tools::readText(active / "file"), "target change\n");
    fs_tools::writeText(repo / "file", "source change\n");
    TurnFiles::navigate(store, false);
    EXPECT_EQ(fs_tools::readText(repo / "file"), "committed\n");
    EXPECT_EQ(fs_tools::readText(active / "file"), "committed\n");
    TurnFiles::navigate(store, true);
    EXPECT_EQ(fs_tools::readText(repo / "file"), "source change\n");
    EXPECT_EQ(fs_tools::readText(active / "file"), "target change\n");
}
}
