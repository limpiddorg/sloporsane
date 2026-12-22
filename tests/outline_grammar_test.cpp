#include <agent-runtime/tools/fs/outline.hpp>
#include <gtest/gtest.h>

#include <algorithm>
#include <string_view>

namespace {
outline::Result inspect(const char* path, std::string_view source,
                        std::string_view structural = {}, std::string_view pattern = {}) {
    SCOPED_TRACE(path);
    EXPECT_TRUE(outline::supports(path));
    auto result = outline::analyze(path, source, {}, structural, pattern);
    EXPECT_TRUE(result.unavailable.empty()) << result.unavailable;
    EXPECT_FALSE(result.partial);
    EXPECT_FALSE(result.truncated);
    for (const auto& symbol : result.symbols) {
        EXPECT_FALSE(symbol.signature.empty()) << symbol.name;
        EXPECT_FALSE(symbol.signature.contains("body_only")) << symbol.signature;
    }
    return result;
}

void expectSymbol(const outline::Result& result, std::string_view kind, std::string_view name,
                  std::size_t first, std::size_t last, std::string_view scope = {}) {
    SCOPED_TRACE(name);
    const auto symbol = std::ranges::find_if(result.symbols, [&](const auto& item) {
        return item.name == name && item.first == first;
    });
    ASSERT_NE(symbol, result.symbols.end()) << "Missing " << kind << " at line " << first;
    EXPECT_EQ(symbol->kind, kind);
    EXPECT_EQ(symbol->last, last);
    if (!scope.empty()) {
        EXPECT_EQ(symbol->scope, scope);
        EXPECT_GT(symbol->depth, 0u);
    }
}

TEST(OutlineGrammarTest, BundledGrammarsReturnNamedDeclarationsWithInclusiveLines) {
    struct Example {
        const char* path;
        std::string_view source, kind, name;
        std::size_t first, last;
        std::string_view scope = {};
    };
    constexpr Example EXAMPLES[]{
        {"main.c", "int count(void) {\n  return body_only;\n}\n", "function", "count", 1, 3},
        {"Log.cs", "class Log {\n  public void Save() { body_only(); }\n}\n", "method", "Save", 2, 2, "Log"},
        {"lib.rs", "pub fn count() -> i32 {\n    body_only()\n}\n", "function", "count", 1, 3},
        {"main.go", "package main\n\nfunc main() {\n  body_only()\n}\n", "function", "main", 3, 5},
        {"Log.java", "class Log {\n  void save() { body_only(); }\n}\n", "method", "save", 2, 2, "Log"},
        {"log.swift", "func save() {\n    body_only()\n}\n", "function", "save", 1, 3},
        {"log.js", "export function save() { body_only(); }\n", "function", "save", 1, 1},
        {"Card.jsx", "function Card() {\n  return <div>body_only</div>;\n}\n", "function", "Card", 1, 3},
        {"log.rb", "class Log\n  def save\n    body_only\n  end\nend\n", "method", "save", 2, 4, "Log"},
        {"log.php", "<?php\nfunction save() {\n  body_only();\n}\n", "function", "save", 2, 4},
        {"log.lua", "function save()\n  body_only()\nend\n", "function", "save", 1, 3},
        {"index.html", "<main>\n  <article>body_only</article>\n</main>\n", "tag", "article", 2, 2, "main"},
        {"style.css", ".card {\n  content: 'body_only';\n}\n", "rule", ".card", 1, 3},
        {"config.json", "{\n  \"server\": {\n    \"host\": \"body_only\"\n  }\n}\n", "key", "server", 2, 4},
        {"config.yaml", "server:\n  host: body_only\n", "key", "server", 1, 2},
        {"config.toml", "[server]\nhost = 'body_only'\n", "section", "server", 1, 2},
        {"guide.md", "# Setup\n\nbody_only\n", "heading", "Setup", 1, 3},
        {"run.sh", "#!/bin/bash\nlaunch() {\n  echo body_only\n}\n", "function", "launch", 2, 4},
    };
    for (const auto& example : EXAMPLES) {
        SCOPED_TRACE(example.path);
        expectSymbol(inspect(example.path, example.source), example.kind, example.name,
                     example.first, example.last, example.scope);
    }
}

TEST(OutlineGrammarTest, CppPreservesTemplateRangesAndQualifiedMethodOwners) {
    constexpr auto SOURCE = R"(namespace metrics {
template <typename T>
struct Sample {
    T value;
};
class Meter {
public:
    int read() const;
};
int Meter::read() const {
    return body_only();
}
} // namespace metrics
)";
    const auto result = inspect("meter.cpp", SOURCE);
    expectSymbol(result, "namespace", "metrics", 1, 13);
    expectSymbol(result, "struct", "Sample", 2, 5, "metrics");
    expectSymbol(result, "class", "Meter", 6, 9, "metrics");
    expectSymbol(result, "method", "read", 10, 12, "metrics.Meter");
    expectSymbol(inspect("meter.cpp", SOURCE, "method", "Meter"), "method", "read", 10, 12, "metrics.Meter");
}

TEST(OutlineGrammarTest, PythonKeepsDecoratorsWithTheirDefinitions) {
    constexpr auto SOURCE = R"(@register
class Loader:
    @staticmethod
    def load(path):
        return body_only(path)

@cached
def lookup(key):
    return body_only(key)
)";
    const auto result = inspect("loader.py", SOURCE);
    expectSymbol(result, "class", "Loader", 1, 5);
    expectSymbol(result, "method", "load", 3, 5, "Loader");
    expectSymbol(result, "function", "lookup", 7, 9);
}

TEST(OutlineGrammarTest, KeepsOverloadsButNotLocalInitializationOrCallText) {
    constexpr auto SOURCE = R"cpp(class Store {
public:
    Store() : id(0) {}
    void save(int a);
    void save(double b);
    void run() {
        std::ifstream file(path, std::ios::binary);
        auto example = "save(1)"; // save(2)
        this->save(
            3);
    }
    int id;
};)cpp";
    const auto result = inspect("a.cpp", SOURCE);
    ASSERT_EQ(result.symbols.size(), 5u);
    expectSymbol(result, "method", "Store", 3, 3, "Store");
    EXPECT_EQ(result.symbols[1].signature, "Store()");
    const auto saves = inspect("a.cpp", SOURCE, "definition", "save");
    ASSERT_EQ(saves.symbols.size(), 2u);
    const auto calls = inspect("a.cpp", SOURCE, "call", "save");
    ASSERT_EQ(calls.symbols.size(), 1u);
    expectSymbol(calls, "call", "save", 9, 10, "Store.run");
}

TEST(OutlineGrammarTest, DistinguishesImportedNamesFromExportedDefinitionsAndCalls) {
    constexpr auto SOURCE = R"(import { save } from './storage';
export const run = (
    input: string
): boolean => save(input);
const explanation = 'save()';
// save()
)";
    EXPECT_TRUE(inspect("a.ts", SOURCE, "definition", "save").symbols.empty());
    const auto definition = inspect("a.ts", SOURCE, "definition", "run");
    ASSERT_EQ(definition.symbols.size(), 1u);
    EXPECT_EQ(definition.symbols[0].signature, "export const run = ( input: string ): boolean =>");
    const auto calls = inspect("a.ts", SOURCE, "call", "save");
    ASSERT_EQ(calls.symbols.size(), 1u);
    expectSymbol(calls, "call", "save", 4, 4, "run");
}

TEST(OutlineGrammarTest, KotlinTracksNestedClassesAndRestoresTheOuterScope) {
    constexpr auto SOURCE = R"(class Store {
    class Entry {
        fun read(): String {
            return body_only()
        }
    }
    fun close() { body_only() }
}
)";
    const auto result = inspect("Store.kt", SOURCE);
    expectSymbol(result, "class", "Store", 1, 8);
    expectSymbol(result, "class", "Entry", 2, 6, "Store");
    expectSymbol(result, "method", "read", 3, 5, "Store.Entry");
    expectSymbol(result, "method", "close", 7, 7, "Store");
}

TEST(OutlineGrammarTest, TypeScriptAndTsxUseTheBindingNameForExportedArrows) {
    const auto ts = inspect("log.ts", "export interface Log {\n  id: number;\n}\n"
                                     "export const save = (log: Log) => {\n  body_only(log);\n};\n");
    expectSymbol(ts, "interface", "Log", 1, 3);
    expectSymbol(ts, "function", "save", 4, 6);
    const auto tsx = inspect("Card.tsx", "export const Card = (id: number) => <div>body_only{id}</div>;\n");
    expectSymbol(tsx, "function", "Card", 1, 1);
}

TEST(OutlineGrammarTest, ComponentScriptsUseFileLinesAndIgnoreMarkupTextForCalls) {
    constexpr auto SVELTE = R"(<script lang="ts">
  export const save = (id: number) => {
    persist(id);
  };
</script>
<p>persist(body_only)</p>
)";
    const auto result = inspect("Form.svelte", SVELTE);
    expectSymbol(result, "function", "save", 2, 4);
    const auto calls = inspect("Form.svelte", SVELTE, "call", "persist");
    ASSERT_EQ(calls.symbols.size(), 1u);
    expectSymbol(calls, "call", "persist", 3, 3);

    const auto vue = inspect("Form.vue", "<template><p>body_only</p></template>\n"
                                        "<script setup>\nfunction save() { body_only(); }\n</script>\n");
    expectSymbol(vue, "function", "save", 3, 3);
}

TEST(OutlineGrammarTest, StructuralFiltersSeparateHomonymsFromCallsAndText) {
    constexpr auto SOURCE = R"(class Writer:
    def save(self): pass
    def close(self): pass
class WriterBackup:
    def save(self): pass
def save(): pass
# save() and def save(): pass
example = 'save()'
callback = save
save_as()
save()
writer.save()
)";
    const auto definitions = inspect("writer.py", SOURCE, "definition", "save");
    ASSERT_EQ(definitions.symbols.size(), 3u);
    expectSymbol(definitions, "method", "save", 2, 2, "Writer");
    expectSymbol(definitions, "method", "save", 5, 5, "WriterBackup");
    expectSymbol(definitions, "function", "save", 6, 6);

    const auto methods = inspect("writer.py", SOURCE, "method", "Writer");
    ASSERT_EQ(methods.symbols.size(), 2u);
    expectSymbol(methods, "method", "save", 2, 2, "Writer");
    expectSymbol(methods, "method", "close", 3, 3, "Writer");

    const auto calls = inspect("writer.py", SOURCE, "call", "save");
    ASSERT_EQ(calls.symbols.size(), 2u);
    expectSymbol(calls, "call", "save", 11, 11);
    expectSymbol(calls, "call", "save", 12, 12);
}
}
