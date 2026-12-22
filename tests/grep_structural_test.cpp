#include <agent-runtime/tools/fs/common.hpp>
#include <agent-runtime/tools/fs/edit.hpp>
#include <agent-runtime/tools/fs/grep.hpp>
#include <agent-runtime/tools/fs/outline.hpp>
#include <agent-runtime/tools/fs/read.hpp>

#include <gtest/gtest.h>
#include <cstdlib>

namespace {
namespace fs = std::filesystem;
using nlohmann::json;

class StructuralGrepTest : public testing::Test {
protected:
    fs::path root;
    ToolContext context;
    GrepTool grep{"rg"};

    void SetUp() override {
        auto pattern = (fs::temp_directory_path() / "sos-structural-XXXXXX").string();
        ASSERT_NE(mkdtemp(pattern.data()), nullptr);
        root = fs::canonical(pattern);
        fs::create_directory(root / "workspace");
        context = {root / "workspace", root / "workspace"};
        context.ask = [](const auto&) {};
    }
    void TearDown() override { std::error_code error; fs::remove_all(root, error); }
    void put(const std::string& path, const std::string& source) {
        fs_tools::writeText(context.directory / path, source);
    }
};

TEST_F(StructuralGrepTest, StructuralModeIsOptionalAndRequiresASimpleName) {
    const auto schema = grep.getDefinition().parameters;
    EXPECT_EQ(schema.at("required"), json::array({"pattern"}));
    EXPECT_EQ(schema.at("properties").at("structural").at("enum"), json::array({"definition", "method", "call"}));
    put("a.py", "# run()\nrun()\n");
    const auto text = grep.execute({{"pattern", "run\\("}}, context);
    EXPECT_EQ(text.metadata.at("matches"), 2);
    EXPECT_NE(text.output.find("Line 1: # run()"), std::string::npos);
    for (const auto& args : {json{{"pattern", "run"}, {"structural", "unknown"}},
                            json{{"pattern", "run"}, {"structural", true}},
                            json{{"pattern", "run.*"}, {"structural", "call"}},
                            json{{"pattern", "a.run"}, {"structural", "definition"}}})
        EXPECT_THROW(grep.execute(args, context), std::invalid_argument);
}

TEST_F(StructuralGrepTest, DistinguishesDefinitionsMethodsAndCallsFromText) {
    put("example.py", "class Worker:\n"
                      "    def run(self, value):\n"
                      "        return value\n"
                      "    def prepare(self): pass\n"
                      "class Other:\n"
                      "    def unrelated(self): pass\n"
                      "def runner():\n"
                      "    # run()\n"
                      "    note = 'run()'\n"
                      "    worker.run(123)\n");
    const auto definition = grep.execute({{"pattern", "run"}, {"structural", "definition"}}, context);
    EXPECT_EQ(definition.metadata.at("matches"), 1);
    EXPECT_NE(definition.output.find("example.py#"), std::string::npos);
    EXPECT_TRUE(definition.metadata.at("displayOutput").get<std::string>().contains("example.py:"));
    EXPECT_NE(definition.output.find("Lines 2-3:"), std::string::npos);
    EXPECT_NE(definition.output.find("Worker.run"), std::string::npos);
    EXPECT_NE(definition.output.find("run(self, value)"), std::string::npos);
    EXPECT_EQ(definition.output.find("return value"), std::string::npos);
    const auto methods = grep.execute({{"pattern", "Worker"}, {"structural", "method"}}, context);
    EXPECT_EQ(methods.metadata.at("matches"), 2);
    EXPECT_NE(methods.output.find("prepare"), std::string::npos);
    EXPECT_EQ(methods.output.find("unrelated"), std::string::npos);
    const auto calls = grep.execute({{"pattern", "run"}, {"structural", "call"}, {"path", "example.py"}}, context);
    EXPECT_EQ(calls.metadata.at("matches"), 1);
    EXPECT_NE(calls.output.find("Lines 10-10: call runner.run"), std::string::npos);
}

TEST_F(StructuralGrepTest, OutlineAndSearchUseTheVersionOfTheEntireSource) {
    put("lib.py", "def compute():\r\n    return 42\r\n");
    ReadTool read;
    const auto outline = read.execute({{"filePath", "lib.py"}, {"outline", true}}, context);
    const auto body = read.execute({{"filePath", "lib.py"}, {"ranges", {{2, 2}}}}, context);
    const auto header = body.output.substr(0, body.output.find('\n'));
    EXPECT_TRUE(outline.output.starts_with(header + "\n"));
    EXPECT_FALSE(outline.output.contains("return 42"));
    EXPECT_TRUE(grep.execute({{"pattern", "compute"}}, context).output.contains(header));
    EXPECT_TRUE(grep.execute({{"pattern", "compute"}, {"structural", "definition"}}, context).output.contains(header));
    put("lib.py", "def compute():\r\n    return 43\r\n");
    EXPECT_THROW(EditTool{}.execute({{"edits", header + "\nPUT 2\n+    return 44"}}, context), std::runtime_error);
    EXPECT_FALSE(read.execute({{"filePath", "lib.py"}, {"outline", true}}, context).output.starts_with(header));
}

TEST_F(StructuralGrepTest, AppliesPathIncludeAndIgnoreRulesBeforeParsing) {
    const std::string source = "def target(): pass\n";
    put("nested/.gitignore", "ignored/\n");
    put("nested/ignored/hidden.py", source);
    put("nested/.git/hidden.py", source);
    put("nested/other.cpp", "void target() {}\n");
    put("nested/name\nwith space.py", source);
    put("outside.py", source);
    const auto result = grep.execute({{"pattern", "target"}, {"structural", "definition"},
                                      {"path", "nested"}, {"include", "*.py"}}, context);
    EXPECT_EQ(result.metadata.at("matches"), 1) << result.output;
    EXPECT_NE(result.output.find("name\nwith space.py"), std::string::npos);
}

TEST_F(StructuralGrepTest, ReportsUnavailableAnalysisSeparatelyFromNoMatches) {
    put("notes.txt", "def target(): pass\n");
    put("large.py", "target()\n" + std::string(outline::MAX_BYTES, ' '));
    put("ok.py", "# target()\n");
    for (const auto* path : {"notes.txt", "large.py"}) {
        const auto result = grep.execute({{"pattern", "target"}, {"structural", "call"}, {"path", path}}, context);
        EXPECT_EQ(result.metadata.at("matches"), 0);
        EXPECT_EQ(result.metadata.at("skipped"), 1);
        EXPECT_NE(result.output.find("unavailable"), std::string::npos);
    }
    const auto empty = grep.execute({{"pattern", "target"}, {"structural", "call"}, {"path", "ok.py"}}, context);
    EXPECT_EQ(empty.metadata.at("matches"), 0);
    EXPECT_EQ(empty.metadata.at("skipped"), 0);
    EXPECT_EQ(empty.output.find("unavailable"), std::string::npos);
}

TEST_F(StructuralGrepTest, BoundsResultsAndOnlyScansLiteralCandidates) {
    for (int i = 0; i < 140; ++i) put(std::to_string(i) + ".py", "# common\n");
    const auto many = grep.execute({{"pattern", "common"}, {"structural", "definition"}}, context);
    EXPECT_EQ(many.metadata.at("matches"), 0);
    EXPECT_EQ(many.metadata.at("truncated"), true);
    std::string calls;
    for (int i = 0; i < 105; ++i) calls += "run()\n";
    put("calls.py", calls);
    const auto result = grep.execute({{"pattern", "run"}, {"structural", "call"}}, context);
    EXPECT_EQ(result.metadata.at("matches"), 100);
    EXPECT_EQ(result.metadata.at("truncated"), true);
    const auto absent = grep.execute({{"pattern", "missing"}, {"structural", "definition"}}, context);
    EXPECT_EQ(absent.metadata.at("truncated"), false);
}

TEST_F(StructuralGrepTest, HonorsExternalPermissionsAndCancellation) {
    fs_tools::writeText(root / "outside.py", "run()\n");
    fs::create_symlink(root / "outside.py", context.directory / "link.py");
    context.ask = [](const auto& request) {
        EXPECT_EQ(request.permission, "external_directory");
        throw std::runtime_error("Denied");
    };
    const json args{{"pattern", "run"}, {"structural", "call"}, {"path", "link.py"}};
    EXPECT_THROW(grep.execute(args, context), std::runtime_error);
    bool allowed = false;
    context.ask = [&](const auto& request) { allowed = request.permission == "grep"; };
    context.checkCancelled = [&] { if (allowed) throw std::runtime_error("Cancelled"); };
    EXPECT_THROW(grep.execute(args, context), std::runtime_error);
    EXPECT_TRUE(allowed);
}
}
