#include <agent-runtime/core/process.hpp>
#include <agent-runtime/core/ripgrep.hpp>
#include <agent-runtime/tools/fs/common.hpp>
#include <agent-runtime/tools/fs/glob.hpp>
#include <agent-runtime/tools/fs/grep.hpp>
#include <agent-runtime/tools/fs/write.hpp>
#include <agent-runtime/tools/fs/edit.hpp>
#include <agent-runtime/tools/fs/legacy_edit.hpp>
#include <agent-runtime/tools/fs/version.hpp>
#include <agent-runtime/tools/fs/read.hpp>
#include <agent-runtime/tools/fs/apply_patch.hpp>

#include <gtest/gtest.h>
#include <cstdlib>
#include <fstream>
#include <optional>
#include <future>

namespace {
namespace fs = std::filesystem;
using nlohmann::json;

std::string header(std::string path, std::string_view bytes) {
    return "[" + path + "#" + fs_tools::contentVersion(bytes) + "]\n";
}

struct Environment {
    std::string name;
    std::optional<std::string> before;
    Environment(std::string name, const std::string& value) : name(std::move(name)) {
        if (const auto* current = std::getenv(this->name.c_str())) before = current;
        setenv(this->name.c_str(), value.c_str(), 1);
    }
    ~Environment() { if (before) setenv(name.c_str(), before->c_str(), 1); else unsetenv(name.c_str()); }
};

class FilesystemToolsTest : public testing::Test {
protected:
    fs::path root;
    ToolContext context;
    std::vector<ToolPermissionRequest> permissions;
    void SetUp() override {
        auto pattern = (fs::temp_directory_path() / "sos-tools-XXXXXX").string();
        ASSERT_NE(mkdtemp(pattern.data()), nullptr);
        root = fs::canonical(pattern);
        fs::create_directory(root / "workspace");
        context = {root / "workspace", root / "workspace"};
        context.ask = [this](const auto& request) { permissions.push_back(request); };
    }
    void TearDown() override { std::error_code error; fs::remove_all(root, error); }
    void put(const std::string& name, const std::string& text) { fs_tools::writeText(context.directory / name, text); }
    std::string get(const std::string& name) { return fs_tools::readText(context.directory / name); }
    fs::path rg() {
        return core::ensureRipgrep(root / "bin", [](const std::string&) -> std::string {
            throw std::runtime_error("Tests require rg on PATH; network download is disabled");
        });
    }
};

TEST_F(FilesystemToolsTest, WritesParentsOverwritesAndPreservesBom) {
    WriteTool tool;
    tool.execute({{"filePath", "nested/file.txt"}, {"content", "\xef\xbb\xbfhello"}}, context);
    tool.execute({{"filePath", "nested/file.txt"}, {"content", "updated"}}, context);
    EXPECT_EQ(get("nested/file.txt"), "\xef\xbb\xbfupdated");
    ASSERT_EQ(permissions.size(), 2);
    EXPECT_EQ(permissions[1].permission, "edit");
    EXPECT_NE(permissions[1].metadata["diff"].get<std::string>().find("+"), std::string::npos);
}

TEST_F(FilesystemToolsTest, ExplainedEditingToolsRequireTextBeforePermissionsAndCaptureItWithTheMutation) {
    WriteTool write(true); EditTool edit(true); ApplyPatchTool patch(true);
    for (const Tool* tool : std::vector<const Tool*>{&write, &edit, &patch}) {
        const auto schema = tool->getDefinition().parameters;
        EXPECT_NE(std::find(schema["required"].begin(), schema["required"].end(), "explanation"), schema["required"].end());
        for (const auto& invalid : {json::object(), json{{"explanation", "  \n"}}, json{{"explanation", 42}}})
            EXPECT_THROW(tool->execute(invalid, context), std::invalid_argument);
    }
    EXPECT_TRUE(permissions.empty());
    std::vector<std::string> explanations;
    context.mutateFiles = [&](const auto&, const auto& action, const auto& explanation) {
        explanations.push_back(explanation); action();
    };
    write.execute({{"filePath", "file"}, {"content", "first\n"}, {"explanation", "Create the model"}}, context);
    edit.execute({{"edits", header("file", "first\n") + "PUT 1\n+second"}, {"explanation", "Complete corrected model"}}, context);
    patch.execute({{"patchText", "*** Begin Patch\n*** Update File: file\n@@\n-second\n+third\n*** End Patch"},
        {"explanation", "Complete final model"}}, context);
    EXPECT_EQ(explanations, (std::vector<std::string>{"Create the model", "Complete corrected model", "Complete final model"}));
    EXPECT_EQ(get("file"), "third\n");
    EXPECT_FALSE(WriteTool{}.getDefinition().parameters["properties"].contains("explanation"));
}

TEST_F(FilesystemToolsTest, LegacyEditRejectsAmbiguityAndSupportsReplaceAll) {
    put("file", "hello\nhello\n");
    LegacyEditTool tool;
    json args{{"filePath", "file"}, {"oldString", "hello"}, {"newString", "bye"}};
    EXPECT_THROW(tool.execute(args, context), std::runtime_error);
    EXPECT_TRUE(permissions.empty());
    EXPECT_EQ(get("file"), "hello\nhello\n");
    args["replaceAll"] = true;
    tool.execute(args, context);
    EXPECT_EQ(get("file"), "bye\nbye\n");
    args["oldString"] = "";
    EXPECT_THROW(tool.execute(args, context), std::invalid_argument);
    args["filePath"] = "new/file";
    tool.execute(args, context);
    EXPECT_EQ(get("new/file"), "bye");
}

TEST_F(FilesystemToolsTest, EditKeepsCrLfBomAndHandlesLineWhitespace) {
    put("file", "\xef\xbb\xbf  first\r\n  second\r\n");
    EditTool{}.execute({{"edits", header("file", get("file")) + "PUT 1:2\n+changed"}}, context);
    EXPECT_EQ(get("file"), "\xef\xbb\xbf" "changed\r\n");
}

TEST_F(FilesystemToolsTest, GrepAndReadSupplyTheSameVersionAndNeverTagStaleMatches) {
    const std::string source = "\xef\xbb\xbf" "α needle\r\ntwo\r\nneedle";
    put("file", source);
    const auto tag = fs_tools::contentVersion(source);
    const auto result = GrepTool(rg()).execute({{"pattern", "needle"}}, context);
    EXPECT_TRUE(result.output.contains("#" + tag + "]")) << result.output;
    EXPECT_EQ(result.output.find(tag), result.output.rfind(tag));
    EXPECT_EQ(ReadTool{}.execute({{"filePath", "file"}, {"ranges", {{1, 1}, {3, 3}}}}, context).metadata["version"], tag);
    put("fake-rg", R"(#!/bin/sh
echo '{"type":"match","data":{"path":{"text":"file"},"line_number":3,"lines":{"text":"needle"}}}'
echo '{"type":"match","data":{"path":{"text":"file"},"line_number":1,"lines":{"text":"obsolete needle"}}}'
)");
    fs::permissions(context.directory / "fake-rg", fs::perms::owner_all);
    const auto stale = GrepTool(context.directory / "fake-rg").execute({{"pattern", "needle"}}, context);
    EXPECT_FALSE(stale.output.contains(tag));
    EXPECT_TRUE(stale.output.contains("fresh version"));
}

TEST_F(FilesystemToolsTest, OneBatchUsesOriginalCoordinatesAndReturnsReusableVersions) {
    const std::string name = "a [file] #.txt";
    const std::string before = "\xef\xbb\xbf" "one\r\ntwo\r\nthree\r\nfour\r\nfive\r\nsix";
    put(name, before);
    fs::permissions(context.directory / name, fs::perms::owner_all);
    put("remove", "");
    put("rename", "exact");
    put("tokens", "abc abc");
    std::vector<fs::path> affected;
    context.mutateFiles = [&](const auto& paths, const auto& action, const auto& reason) {
        EXPECT_EQ(reason, "Update all related files");
        EXPECT_TRUE(affected.empty());
        affected = paths;
        action();
    };
    const auto edits = header(name, before) + "CUT 4:5\nAFTER 6\n++literal\nPUT 2:3\n+α\nBEFORE 1\n+\n+[not a header]\n+DELETE\nMOVE dest with spaces\n"
        "[sub/new]\nADD\n+line\n+\n[empty]\nADD\n" + header("remove", "") + "DELETE\n" +
        header("rename", "exact") + "MOVE unchanged\n" + header("tokens", "abc abc") + "REPLACE_ALL [\"abc\",\"x\"]";
    const auto result = EditTool(true).execute({{"edits", edits}, {"explanation", "Update all related files"}}, context);
    ASSERT_EQ(permissions.size(), 1u);
    ASSERT_EQ(affected.size(), 8u);
    EXPECT_EQ(permissions.front().patterns.size(), affected.size());
    EXPECT_EQ(permissions.front().metadata, result.metadata);
    ASSERT_EQ(result.metadata["files"].size(), 6u);
    EXPECT_EQ(result.metadata["files"][0]["type"], "move");
    EXPECT_EQ(result.metadata["files"][4]["patch"], "");
    EXPECT_EQ(result.metadata["files"][3]["type"], "delete");
    EXPECT_FALSE(fs::exists(context.directory / name));
    EXPECT_FALSE(fs::exists(context.directory / "remove"));
    const auto dest = get("dest with spaces");
    EXPECT_EQ(dest, "\xef\xbb\xbf\r\n[not a header]\r\nDELETE\r\none\r\nα\r\nsix\r\n+literal");
    EXPECT_EQ(fs::status(context.directory / "dest with spaces").permissions(), fs::perms::owner_all);
    EXPECT_EQ(get("unchanged"), "exact");
    EXPECT_EQ(get("sub/new"), "line\n\n");
    EXPECT_EQ(get("tokens"), "x x");
    EXPECT_TRUE(result.output.contains("Deleted remove"));
    EXPECT_TRUE(result.output.contains("[dest with spaces#" + fs_tools::contentVersion(dest) + "]"));
    const auto start = result.output.find("[empty#");
    ASSERT_NE(start, std::string::npos);
    const auto tag = result.output.substr(start, result.output.find(']', start) - start + 1);
    context.mutateFiles = {};
    EditTool{}.execute({{"edits", tag + "\nBEFORE 1\n+hello"}}, context);
    EXPECT_EQ(get("empty"), "hello\n");
}

TEST_F(FilesystemToolsTest, InvalidOrAmbiguousBatchNeverReachesApproval) {
    put("file", "one\ntwo\n");
    const auto first = header("file", get("file"));
    fs::create_hard_link(context.directory / "file", context.directory / "alias");
    fs::create_symlink(context.directory / "file", context.directory / "link");
    const std::vector<std::string> bad = {"CUT 0", "PUT 3\n+line", "PUT 1", "PUT 2:1\n+x", "CUT 1:3", "AFTER 3\n+x",
        "BEFORE 3\n+x", "CUT 1\n+extra", "CUT 1:2\nPUT 2\n+conflict", "AFTER 1\n+x\nBEFORE 2\n+y", "CUT 1\nBAD",
        "CUT 1\n\nCUT 2", "MOVE alias", "DELETE\nMOVE target", "PUT 1\n+one", "ADD", "REPLACE_ALL [\"\",\"x\"]",
        "REPLACE_ALL [\"not present\",\"x\"]", "REPLACE_ALL [\"one\",\"x\"]\nCUT 2", "DELETE\n" + header("alias", get("file")) + "DELETE",
        "DELETE\n" + header("link", get("file")) + "DELETE", "MOVE new\n[./new]\nADD", "DELETE\n[file]\nDELETE"};
    for (const auto& command : bad) {
        SCOPED_TRACE(command);
        EXPECT_THROW(EditTool{}.execute({{"edits", "[added]\nADD\n" + first + command}}, context), std::exception);
        EXPECT_FALSE(fs::exists(context.directory / "added"));
    }
    EXPECT_THROW(EditTool{}.execute({{"filePath", "file"}, {"oldString", "one"}, {"newString", "two"}}, context), std::invalid_argument);
    EXPECT_EQ(get("file"), "one\ntwo\n");
    EXPECT_TRUE(permissions.empty());
}

TEST_F(FilesystemToolsTest, StaleOutsideExcerptOrConcurrentApprovalInvalidatesEntireBatch) {
    put("file", "one\ntwo");
    const auto read = ReadTool{}.execute({{"filePath", "file"}, {"limit", 1}}, context);
    const auto edits = "[new]\nADD\n" + read.output.substr(0, read.output.find('\n')) + "\nPUT 1\n+changed";
    put("file", "one\nthree");
    try { EditTool{}.execute({{"edits", edits}}, context); FAIL(); }
    catch (const std::runtime_error& error) {
        EXPECT_TRUE(std::string(error.what()).contains(fs_tools::contentVersion("one\ntwo")));
        EXPECT_TRUE(std::string(error.what()).contains(fs_tools::contentVersion("one\nthree")));
    }
    put("file", "one\ntwo");
    auto other = context;
    context.ask = [&](const auto&) {
        EditTool{}.execute({{"edits", header("file", "one\ntwo") + "CUT 2"}}, other);
    };
    EXPECT_THROW(EditTool{}.execute({{"edits", edits}}, context), std::runtime_error);
    EXPECT_EQ(get("file"), "one");
    EXPECT_FALSE(fs::exists(context.directory / "new"));
    context.ask = [&](const auto&) { put("destination", "human"); };
    EXPECT_THROW(EditTool{}.execute({{"edits", "[new]\nADD\n" + header("file", "one") + "MOVE destination"}}, context), std::runtime_error);
    EXPECT_EQ(get("destination"), "human");
    EXPECT_EQ(get("file"), "one");
    EXPECT_FALSE(fs::exists(context.directory / "new"));
}

TEST_F(FilesystemToolsTest, RechecksBeforePublishingAndRollsBackOnCancellationOrCollision) {
    put("file", "old");
    const auto edits = header("file", "old") + "PUT 1\n+new\n[second]\nADD\n+data";
    for (bool cancel : {true, false}) {
        bool intervened = false;
        context.checkCancelled = [&] {
            if (!intervened && get("file") == "new") {
                intervened = true;
                if (cancel) throw std::runtime_error("Cancelled");
                put("second", "human");
            }
        };
        EXPECT_THROW(EditTool{}.execute({{"edits", edits}}, context), std::runtime_error);
        EXPECT_TRUE(intervened);
        EXPECT_EQ(get("file"), "old");
        if (cancel) EXPECT_FALSE(fs::exists(context.directory / "second"));
        else EXPECT_EQ(get("second"), "human");
    }
}

TEST_F(FilesystemToolsTest, EditingToolsShareTargetedPermissionAndResultDiffs) {
    std::string before;
    for (int i = 1; i <= 30; ++i) before += "line " + std::to_string(i) + '\n';
    auto after = before;
    after.replace(after.find("line 15\n"), 8, "changed\n");
    const auto path = (context.directory / "file").string();
    const auto expected = "--- " + path + "\n+++ " + path +
        "\n@@ -12,7 +12,7 @@\n line 12\n line 13\n line 14\n-line 15\n+changed\n line 16\n line 17\n line 18\n";
    WriteTool write;
    EditTool edit;
    ApplyPatchTool patch;
    const std::vector<std::pair<const Tool*, json>> operations{
        {&write, {{"filePath", "file"}, {"content", after}}},
        {&edit, {{"edits", header("file", before) + "PUT 15\n+changed"}}},
        {&patch, {{"patchText", "*** Begin Patch\n*** Update File: file\n@@\n-line 15\n+changed\n*** End Patch"}}},
    };
    context.ask = [&](const ToolPermissionRequest& request) {
        EXPECT_EQ(request.permission, "edit");
        EXPECT_EQ(request.metadata.at("diff"), expected);
        EXPECT_EQ(get("file"), before); // Approval still precedes the write.
        permissions.push_back(request);
    };
    for (const auto& [tool, arguments] : operations) {
        put("file", before);
        permissions.clear();
        const auto result = tool->execute(arguments, context);
        ASSERT_EQ(permissions.size(), 1);
        EXPECT_EQ(get("file"), after);
        EXPECT_EQ(result.metadata.at("diff"), expected);
        if (result.metadata.contains("files")) EXPECT_EQ(result.metadata["files"][0]["patch"], expected);
    }
}

TEST_F(FilesystemToolsTest, PermissionsPreventWritesAndDetectChangesWhileWaiting) {
    put("file", "original");
    context.ask = [](const auto&) { throw std::runtime_error("Denied"); };
    EXPECT_THROW(WriteTool{}.execute({{"filePath", "new"}, {"content", "x"}}, context), std::runtime_error);
    EXPECT_FALSE(fs::exists(context.directory / "new"));
    EXPECT_THROW(EditTool{}.execute({{"edits", header("file", "original") + "PUT 1\n+x"}}, context), std::runtime_error);
    EXPECT_EQ(get("file"), "original");
    context.ask = [this](const auto&) { put("file", "human update"); };
    EXPECT_THROW(WriteTool{}.execute({{"filePath", "file"}, {"content", "agent update"}}, context), std::runtime_error);
    EXPECT_EQ(get("file"), "human update");
}

TEST_F(FilesystemToolsTest, ApprovalWaitDoesNotHoldTheMutationLockAndConcurrentChangesAreRejected) {
    WriteTool write;
    EditTool edit;
    ApplyPatchTool patch;
    const std::vector<std::pair<const Tool*, json>> operations{
        {&write, {{"filePath", "file"}, {"content", "new\n"}}},
        {&edit, {{"edits", header("file", "old\n") + "PUT 1\n+new"}}},
        {&patch, {{"patchText", "*** Begin Patch\n*** Update File: file\n@@\n-old\n+new\n*** End Patch"}}},
    };
    for (const auto& [tool, arguments] : operations) {
        put("file", "old\n");
        auto independent = context;
        independent.ask = [](const auto&) {};
        std::future<ToolResult> concurrent;
        context.ask = [&](const ToolPermissionRequest& request) {
            if (request.permission != "edit") return;
            concurrent = std::async(std::launch::async, [&] {
                return WriteTool{}.execute({{"filePath", "file"}, {"content", "concurrent\n"}}, independent);
            });
            EXPECT_EQ(concurrent.wait_for(std::chrono::seconds(1)), std::future_status::ready);
        };
        EXPECT_THROW(tool->execute(arguments, context), std::runtime_error);
        if (concurrent.valid()) concurrent.get();
        EXPECT_EQ(get("file"), "concurrent\n");
    }
}

TEST_F(FilesystemToolsTest, PatchAddsUpdatesMovesAndDeletes) {
    put("old.txt", "before\nkeep\n");
    put("delete.txt", "obsolete\n");
    const std::string patch = "*** Begin Patch\n*** Add File: sub/new.txt\n+created\n"
        "*** Update File: old.txt\n*** Move to: moved.txt\n@@\n-before\n+after\n keep\n"
        "*** Delete File: delete.txt\n*** End Patch";
    const auto result = ApplyPatchTool{}.execute({{"patchText", patch}}, context);
    EXPECT_EQ(get("sub/new.txt"), "created\n");
    EXPECT_EQ(get("moved.txt"), "after\nkeep\n");
    EXPECT_FALSE(fs::exists(context.directory / "old.txt"));
    EXPECT_FALSE(fs::exists(context.directory / "delete.txt"));
    EXPECT_EQ(result.metadata["files"].size(), 3);
    EXPECT_EQ(permissions.back().permission, "edit");
}

TEST_F(FilesystemToolsTest, PatchSupportsAnchorsMultipleHunksAndEof) {
    put("file", "header\nfirst\nmiddle\nlast\n");
    ApplyPatchTool{}.execute({{"patchText", "*** Begin Patch\n*** Update File: file\n@@ header\n-first\n+one\n"
        "@@\n-last\n+end\n*** End of File\n*** End Patch"}}, context);
    EXPECT_EQ(get("file"), "header\none\nmiddle\nend\n");
}

TEST_F(FilesystemToolsTest, InvalidPatchDoesNotPartiallyApplyAndDenialDoesNotWrite) {
    put("file", "original\n");
    const auto patch = "*** Begin Patch\n*** Add File: new\n+new\n*** Update File: file\n@@\n-wrong\n+next\n*** End Patch";
    EXPECT_THROW(ApplyPatchTool{}.execute({{"patchText", patch}}, context), std::runtime_error);
    EXPECT_FALSE(fs::exists(context.directory / "new"));
    EXPECT_EQ(get("file"), "original\n");
    context.ask = [](const auto&) { throw std::runtime_error("Denied"); };
    EXPECT_THROW(ApplyPatchTool{}.execute({{"patchText", "*** Begin Patch\n*** Delete File: file\n*** End Patch"}}, context), std::runtime_error);
    EXPECT_TRUE(fs::exists(context.directory / "file"));
}

TEST_F(FilesystemToolsTest, PatchRejectsExistingDestinationsAndRepeatedPaths) {
    put("file", "x\n");
    EXPECT_THROW(ApplyPatchTool{}.execute({{"patchText", "*** Begin Patch\n*** Add File: file\n+x\n*** End Patch"}}, context), std::runtime_error);
    EXPECT_THROW(ApplyPatchTool{}.execute({{"patchText", "*** Begin Patch\n*** Delete File: file\n*** Add File: file\n+x\n*** End Patch"}}, context), std::invalid_argument);
    EXPECT_EQ(get("file"), "x\n");
}

TEST_F(FilesystemToolsTest, ExternalAndSymlinkTargetsRequestPermission) {
    fs_tools::writeText(root / "outside", "x");
    fs::create_symlink(root / "outside", context.directory / "link");
    context.ask = [](const ToolPermissionRequest& request) {
        if (request.permission == "external_directory") throw std::runtime_error("Outside denied");
    };
    EXPECT_THROW(WriteTool{}.execute({{"filePath", "link"}, {"content", "changed"}}, context), std::runtime_error);
    EXPECT_THROW(EditTool{}.execute({{"edits", header("link", "x") + "DELETE"}}, context), std::runtime_error);
    put("inside", "keep");
    EXPECT_THROW(EditTool{}.execute({{"edits", header("inside", "keep") + "MOVE ../destination"}}, context), std::runtime_error);
    EXPECT_EQ(get("inside"), "keep");
    EXPECT_EQ(fs_tools::readText(root / "outside"), "x");
}

TEST_F(FilesystemToolsTest, RejectsBinarySourcesBeforeShowingAnEditPreview) {
    for (const auto& source : {std::string("hello\0world", 11), std::string("%PDF-1.6"), std::string("bad\xff")}) {
        put("file", source);
        EXPECT_THROW(EditTool{}.execute({{"edits", header("file", source) + "DELETE"}}, context), std::runtime_error);
        EXPECT_TRUE(fs::exists(context.directory / "file"));
    }
    EXPECT_TRUE(permissions.empty());
}

TEST_F(FilesystemToolsTest, GlobAndGrepSearchWithFiltersAndLiteralArguments) {
    const auto binary = rg();
    put(".gitignore", "ignored/\n");
    fs::create_directory(context.directory / ".git");
    put("src/a.cpp", "needle\nother\nneedle\n");
    put("src/b.hpp", "needle\n");
    put("ignored/hidden.cpp", "needle\n");
    GlobTool glob(binary);
    GrepTool grep(binary);
    const auto found = glob.execute({{"pattern", "**/*.cpp"}}, context);
    EXPECT_EQ(found.metadata["count"], 1);
    EXPECT_NE(found.output.find("src/a.cpp"), std::string::npos);
    EXPECT_EQ(grep.execute({{"pattern", "needle"}, {"include", "*.cpp"}}, context).metadata["matches"], 2);
    EXPECT_EQ(grep.execute({{"pattern", "needle"}, {"path", "src/b.hpp"}}, context).metadata["matches"], 1);
    EXPECT_EQ(grep.execute({{"pattern", "-literal; touch bad"}}, context).metadata["matches"], 0);
    EXPECT_FALSE(fs::exists(context.directory / "bad"));
    EXPECT_THROW(grep.execute({{"pattern", "["}}, context), std::runtime_error);
    EXPECT_EQ(glob.execute({{"pattern", "**/*.missing"}}, context).output, "No files found");
}

TEST_F(FilesystemToolsTest, SearchCapsResultsAt100) {
    const auto binary = rg();
    for (int i = 0; i < 105; ++i) put("files/" + std::to_string(i), "match\n");
    const auto glob = GlobTool(binary).execute({{"pattern", "files/*"}}, context);
    EXPECT_EQ(glob.metadata["count"], 100);
    EXPECT_EQ(glob.metadata["truncated"], true);
    const auto grep = GrepTool(binary).execute({{"pattern", "match"}}, context);
    EXPECT_EQ(grep.metadata["matches"], 100);
    EXPECT_EQ(grep.metadata["truncated"], true);
}

TEST_F(FilesystemToolsTest, ProcessUsesArgvAndPropagatesCancellation) {
    const auto result = core::runProcess("/usr/bin/printf", {"%s", "$(touch bad);quoted path"}, context.directory);
    EXPECT_EQ(result.output, "$(touch bad);quoted path");
    EXPECT_EQ(result.exitCode, 0);
    EXPECT_FALSE(fs::exists(context.directory / "bad"));
    int checks = 0;
    EXPECT_THROW(core::runProcess("/bin/sleep", {"10"}, context.directory, [&] {
        if (++checks > 1) throw std::runtime_error("Cancelled");
    }), std::runtime_error);
}

TEST_F(FilesystemToolsTest, RipgrepPrefersPathThenCachedBinary) {
    const auto path = root / "path";
    const auto bin = root / "bin";
    fs::create_directory(path);
    fs::create_directory(bin);
    fs_tools::writeText(path / "rg", "#!/bin/sh\nexit 0\n");
    fs_tools::writeText(bin / "rg", "#!/bin/sh\nexit 0\n");
    fs::permissions(path / "rg", fs::perms::owner_all);
    fs::permissions(bin / "rg", fs::perms::owner_all);
    Environment env("PATH", path.string());
    EXPECT_EQ(core::ensureRipgrep(bin), path / "rg");
    fs::remove(path / "rg");
    EXPECT_EQ(core::ensureRipgrep(bin), bin / "rg");
}

TEST_F(FilesystemToolsTest, RipgrepInstallsArchiveOnceWithoutNetwork) {
    const auto search = root / "path";
    fs::create_directory(search);
    // GNU tar may invoke gzip via PATH; keep that available but deliberately omit rg.
    if (fs::exists("/usr/bin/gzip")) fs::create_symlink("/usr/bin/gzip", search / "gzip");
    Environment env("PATH", search.string());
    int downloads = 0;
    const auto download = [&](const std::string& url) {
        ++downloads;
        EXPECT_NE(url.find("https://github.com/BurntSushi/ripgrep/releases/download/15.1.0/"), std::string::npos);
        const auto name = url.substr(url.find_last_of('/') + 1);
        const auto folder = name.substr(0, name.size() - std::string(".tar.gz").size());
        const auto source = root / "archive-source";
        fs::create_directories(source / folder);
        fs_tools::writeText(source / folder / "rg", "#!/bin/sh\nexit 0\n");
        const auto archive = root / "fixture.tar.gz";
        const auto packed = core::runProcess("/usr/bin/tar", {"-czf", archive.string(), "-C", source.string(), folder}, root);
        if (packed.exitCode != 0) throw std::runtime_error(packed.error);
        std::ifstream file(archive, std::ios::binary);
        return std::string(std::istreambuf_iterator<char>(file), {});
    };
    const auto installed = core::ensureRipgrep(root / "installed", download);
    EXPECT_EQ(installed, root / "installed/rg");
    EXPECT_EQ(core::runProcess(installed, {"--version"}, root).exitCode, 0);
    EXPECT_EQ(core::ensureRipgrep(root / "installed", download), installed);
    EXPECT_EQ(downloads, 1);
    EXPECT_EQ(std::distance(fs::directory_iterator(root / "installed"), fs::directory_iterator{}), 1);
    EXPECT_THROW(core::ensureRipgrep(root / "failed", [](const std::string&) { return "invalid archive"; }), std::runtime_error);
    EXPECT_FALSE(fs::exists(root / "failed/rg"));
}
}
