#include <agent-runtime/tools/fs/common.hpp>
#include <agent-runtime/tools/fs/outline.hpp>
#include <agent-runtime/tools/fs/read.hpp>
#include <gtest/gtest.h>

#include <cstdlib>
#include <future>

namespace {
namespace fs = std::filesystem;
using nlohmann::json;

class OutlineReadTest : public testing::Test {
protected:
    fs::path root;
    ToolContext context;
    ReadTool read;

    void SetUp() override {
        auto path = (fs::temp_directory_path() / "sos-outline-XXXXXX").string();
        ASSERT_NE(mkdtemp(path.data()), nullptr);
        root = fs::canonical(path);
        fs::create_directory(root / "workspace");
        context = {root / "workspace", root / "workspace", [](const auto&) {}};
    }
    void TearDown() override { std::error_code error; fs::remove_all(root, error); }
    ToolResult inspect(const std::string& path, const std::string& source) {
        fs_tools::writeText(context.directory / path, source);
        return read.execute({{"filePath", path}, {"outline", true}}, context);
    }
};

TEST_F(OutlineReadTest, ReportsOriginalLinesAndReadsExactBodyAcrossRewrites) {
    const auto result = inspect("a.py", "\xef\xbb\xbf# résumé\r\n@logged\r\ndef café(\r\n    a: int\r\n) -> int:\r\n    return a + 1");
    EXPECT_EQ(result.title, "a.py");
    const auto& display = result.metadata.at("display");
    EXPECT_EQ(display.at("type"), "file");
    EXPECT_EQ(display.at("outline"), true);
    EXPECT_EQ(display.at("text"), "2-6  @logged def café( a: int ) -> int:");
    EXPECT_FALSE(display.contains("lineStart"));
    EXPECT_EQ(display.at("totalLines"), 6);
    EXPECT_FALSE(result.output.contains("return a"));
    const auto body = read.execute({{"filePath", "a.py"}, {"offset", 2}, {"limit", 5}}, context);
    EXPECT_EQ(body.metadata["display"]["text"], "@logged\ndef café(\n    a: int\n) -> int:\n    return a + 1");
    const auto changed = inspect("a.py", "def different(): return 42");
    EXPECT_TRUE(changed.output.contains("1-1  def different():"));
    EXPECT_FALSE(changed.output.contains("café"));
}

TEST_F(OutlineReadTest, RejectsAmbiguousOptionsButLeavesOrdinaryReadIntact) {
    EXPECT_TRUE(read.getDefinition().parameters["properties"].contains("outline"));
    for (const auto* key : {"offset", "limit", "ranges"}) {
        EXPECT_THROW(read.execute({{"filePath", "a.py"}, {"outline", true}, {key, 0}}, context), std::invalid_argument);
    }
    inspect("a.py", "def f(): pass");
    const auto result = read.execute({{"filePath", "a.py"}, {"outline", false}}, context);
    EXPECT_TRUE(result.output.contains("1: def f(): pass"));
    EXPECT_FALSE(result.metadata["display"].contains("outline"));
}

TEST_F(OutlineReadTest, DistinguishesEmptyPartialAndBoundedFallback) {
    for (const auto* source : {"", "# comment\n"}) {
        const auto result = inspect("a.py", source);
        EXPECT_TRUE(result.output.contains("No outline symbols"));
        EXPECT_FALSE(result.output.contains("unavailable"));
    }
    auto partial = inspect("a.py", "def ok(): pass\n\ndef broken(\n");
    EXPECT_TRUE(partial.output.contains("Partial outline")) << partial.output;
    EXPECT_TRUE(partial.output.contains("def ok()"));
    for (const auto& result : {inspect("a.mystery", "first\nlast"), inspect("a.ts", std::string(20000, 'a')),
                              inspect("a.vue", "<script lang=\"coffee\">hello</script>"),
                              inspect("a.py", std::string(outline::MAX_BYTES + 1, 'a'))}) {
        EXPECT_TRUE(result.output.contains("Outline unavailable"));
        EXPECT_TRUE(result.output.contains("1: "));
        EXPECT_TRUE(result.metadata["display"].contains("notice"));
        EXPECT_LT(result.output.size(), 4096u);
    }
    EXPECT_THROW(inspect("a.py", std::string("a\0b", 3)), std::runtime_error);
    EXPECT_EQ(inspect("a.py", "%PDF-1.4").attachments.size(), 1u);
    EXPECT_EQ(read.execute({{"filePath", "."}, {"outline", true}}, context).metadata["display"]["type"], "directory");
}

TEST_F(OutlineReadTest, DoesNotRecoverFromDenialOrCancellation) {
    fs_tools::writeText(root / "private.py", "def hidden(): pass");
    fs::create_symlink(root / "private.py", context.directory / "a.py");
    context.ask = [](const auto& request) {
        EXPECT_EQ(request.permission, "external_directory");
        throw std::runtime_error("Denied");
    };
    EXPECT_THROW(read.execute({{"filePath", "a.py"}, {"outline", true}}, context), std::runtime_error);
    context.ask = [](const auto&) {};
    std::string source;
    for (unsigned i = 0; i < 1000; ++i) source += "def f(): pass\n";
    int checks = 0;
    context.checkCancelled = [&] { if (++checks == 3) throw std::runtime_error("Cancelled"); };
    EXPECT_THROW(outline::analyze("x.py", source, context), std::runtime_error);
    context.checkCancelled = {};
    const auto many = inspect("x.py", source);
    EXPECT_TRUE(many.output.contains("Outline truncated"));
    EXPECT_EQ(many.metadata["display"]["truncated"], true);
    EXPECT_LT(many.output.size(), 26000u);
}

TEST_F(OutlineReadTest, LimitsDepthAndSignatureLengthWithoutSplittingUnicode) {
    const auto result = inspect("deep.py", "def ok(): pass\nx = " + std::string(250, '[') + "1" + std::string(250, ']'));
    EXPECT_TRUE(result.output.contains("Outline truncated"));
    std::string signature = "def café(";
    for (int i = 0; i < 300; ++i) signature += "é";
    const auto large = inspect("long.py", signature + "): pass");
    EXPECT_NO_THROW(large.metadata.dump());
    EXPECT_TRUE(large.output.contains("..."));
    EXPECT_LT(large.metadata["display"]["text"].get<std::string>().size(), 270u);
}

TEST_F(OutlineReadTest, ConcurrentCallsDoNotShareTreesOrScopes) {
    std::vector<std::future<outline::Result>> results;
    for (unsigned i = 0; i < 8; ++i) results.push_back(std::async(std::launch::async, [&, i] {
        const auto name = "worker" + std::to_string(i);
        return i % 2 ? outline::analyze("a.cpp", "void " + name + "() {}", context)
                     : outline::analyze("a.py", "def " + name + "(): pass", context);
    }));
    for (unsigned i = 0; i < results.size(); ++i) {
        const auto result = results[i].get();
        ASSERT_EQ(result.symbols.size(), 1u);
        EXPECT_EQ(result.symbols[0].name, "worker" + std::to_string(i));
    }
}
}
