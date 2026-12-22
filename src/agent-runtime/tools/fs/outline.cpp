#include "outline_rules.hpp"
#include "common.hpp"

#include <algorithm>
#include <array>
#include <chrono>
#include <exception>
#include <memory>
#include <semaphore>

extern "C" {
const TSLanguage* tree_sitter_bash();
const TSLanguage* tree_sitter_c();
const TSLanguage* tree_sitter_cpp();
const TSLanguage* tree_sitter_c_sharp();
const TSLanguage* tree_sitter_css();
const TSLanguage* tree_sitter_go();
const TSLanguage* tree_sitter_html();
const TSLanguage* tree_sitter_java();
const TSLanguage* tree_sitter_javascript();
const TSLanguage* tree_sitter_json();
const TSLanguage* tree_sitter_kotlin();
const TSLanguage* tree_sitter_lua();
const TSLanguage* tree_sitter_markdown();
const TSLanguage* tree_sitter_php();
const TSLanguage* tree_sitter_python();
const TSLanguage* tree_sitter_ruby();
const TSLanguage* tree_sitter_rust();
const TSLanguage* tree_sitter_swift();
const TSLanguage* tree_sitter_toml();
const TSLanguage* tree_sitter_tsx();
const TSLanguage* tree_sitter_typescript();
const TSLanguage* tree_sitter_yaml();
}

namespace outline {
namespace {
using namespace std::chrono_literals;
using Clock = std::chrono::steady_clock;
using View = std::string_view;

struct Language {
    View id;
    Grammar grammar;
    View extensions;
};

// Keep only function pointers here: no language initialization at startup.
constexpr Language LANGUAGES[] = {
    {"cpp", tree_sitter_cpp, " .C .cc .cpp .cxx .h .hh .hpp .hxx .ipp .inl "},
    {"c", tree_sitter_c, " .c "}, {"csharp", tree_sitter_c_sharp, " .cs "},
    {"rust", tree_sitter_rust, " .rs "}, {"go", tree_sitter_go, " .go "},
    {"java", tree_sitter_java, " .java "}, {"kotlin", tree_sitter_kotlin, " .kt .kts "},
    {"swift", tree_sitter_swift, " .swift "},
    {"js", tree_sitter_javascript, " .js .mjs .cjs .jsx "},
    {"ts", tree_sitter_typescript, " .ts .mts .cts "}, {"tsx", tree_sitter_tsx, " .tsx "},
    {"python", tree_sitter_python, " .py .pyi .pyw "}, {"ruby", tree_sitter_ruby, " .rb .rake "},
    {"php", tree_sitter_php, " .php .phtml "}, {"lua", tree_sitter_lua, " .lua "},
    {"component", tree_sitter_html, " .svelte .vue "}, {"html", tree_sitter_html, " .html .htm "},
    {"css", tree_sitter_css, " .css "}, {"json", tree_sitter_json, " .json "},
    {"yaml", tree_sitter_yaml, " .yaml .yml "}, {"toml", tree_sitter_toml, " .toml "},
    {"markdown", tree_sitter_markdown, " .md .markdown "}, {"bash", tree_sitter_bash, " .sh .bash "},
};

const Language* languageFor(const std::filesystem::path& path) {
    auto extension = path.extension().string();
    if (path.filename() == ".bashrc" || path.filename() == ".bash_profile") extension = ".bash";
    if (extension.empty() || extension.find(' ') != std::string::npos) return nullptr;
    const auto key = " " + extension + " ";
    for (const auto& language : LANGUAGES) if (language.extensions.contains(key)) return &language;
    return nullptr;
}

constexpr std::size_t MAX_LINE_BYTES = 16 * 1024;
constexpr unsigned MAX_DEPTH = 128;
constexpr unsigned MAX_NODES = 150000;
constexpr unsigned MAX_SYMBOLS = 300;

// Worker threads can outnumber cores during concurrent flows. Never queue a tree
// or hold a second permit for an embedded script.
struct ParseSlot {
    static inline std::counting_semaphore<2> available{2};
    explicit ParseSlot(const ToolContext& context) {
        while (!available.try_acquire_for(10ms)) fs_tools::checkpoint(context);
    }
    ~ParseSlot() { available.release(); }
};

struct Analysis {
    const ToolContext& context;
    View structural, pattern;
    Result result;
    unsigned visited = 0;
    unsigned scripts = 0;
    Clock::time_point deadline = Clock::now() + 2s;
    std::exception_ptr cancelled;

    static bool stop(TSParseState* state) noexcept {
        auto& self = *static_cast<Analysis*>(state->payload);
        try {
            fs_tools::checkpoint(self.context);
            return Clock::now() >= self.deadline;
        } catch (...) {
            // Never unwind through the C parser or turn cancellation into fallback.
            self.cancelled = std::current_exception();
            return true;
        }
    }

    void parse(const Language& language, View source, std::size_t rowOffset = 0) {
        using Parser = std::unique_ptr<TSParser, decltype(&ts_parser_delete)>;
        using Tree = std::unique_ptr<TSTree, decltype(&ts_tree_delete)>;
        Parser parser(ts_parser_new(), ts_parser_delete);
        if (!parser || !ts_parser_set_language(parser.get(), language.grammar())) {
            result.unavailable = "incompatible grammar";
            return;
        }
        TSInput input{&source, [](void* data, uint32_t offset, TSPoint, uint32_t* length) -> const char* {
            const auto bytes = *static_cast<View*>(data);
            *length = offset < bytes.size() ? static_cast<uint32_t>(bytes.size() - offset) : 0;
            return *length ? bytes.data() + offset : nullptr;
        }, TSInputEncodingUTF8, nullptr};
        Tree tree(ts_parser_parse_with_options(parser.get(), nullptr, input, {this, stop}), ts_tree_delete);
        if (cancelled) std::rethrow_exception(cancelled);
        fs_tools::checkpoint(context);
        if (!tree) {
            result.unavailable = "parser stopped or time limit reached";
            return;
        }
        const auto root = ts_tree_root_node(tree.get());
        result.partial |= ts_node_has_error(root);
        struct Cursor {
            TSTreeCursor value;
            ~Cursor() { ts_tree_cursor_delete(&value); }
        } cursor{ts_tree_cursor_new(root)};
        walk(cursor.value, {language.id, source, root, {}, {}, {}, rowOffset}, 0);
    }

    bool matches(const Symbol& symbol) const {
        if (structural.empty()) return true;
        if (structural == "definition") return symbol.name == pattern;
        if (structural == "method" && (symbol.kind == "method" || symbol.kind == "constructor")) {
            const auto dot = symbol.scope.rfind('.');
            return View(symbol.scope).substr(dot == std::string::npos ? 0 : dot + 1) == pattern;
        }
        return false;
    }

    void emit(Symbol symbol) {
        if (result.symbols.size() >= MAX_SYMBOLS) result.truncated = true;
        else result.symbols.push_back(std::move(symbol));
    }

    void walk(TSTreeCursor& cursor, const Syntax& syntax, unsigned depth) {
        if (++visited % 256 == 0) fs_tools::checkpoint(context);
        if (depth > MAX_DEPTH || visited > MAX_NODES || Clock::now() >= deadline) {
            result.partial = result.truncated = true;
            return;
        }
        const auto node = syntax.node;
        const View type = ts_node_type(node);
        if (type == "script_element" && (syntax.language == "component" || syntax.language == "html")) {
            const auto lang = syntax.scriptLanguage();
            const auto raw = ts_node_named_child(node, 1);
            if (ts_node_is_null(raw) || View(ts_node_type(raw)) != "raw_text" || lang.empty() || ++scripts > 16) {
                result.partial = true;
                return;
            }
            for (const auto& language : LANGUAGES) if (language.id == lang) {
                parse(language, syntax.text(raw), ts_node_start_point(raw).row);
                return;
            }
        }
        Scope nested;
        const Scope* scope = &syntax.scope;
        if (!ts_node_is_error(node) && !ts_node_is_missing(node)) {
            if (auto symbol = syntax.definition()) {
                nested = {symbol->scope.empty() ? symbol->name : symbol->scope + "." + symbol->name,
                          symbol->kind, symbol->name, symbol->depth + 1};
                scope = &nested;
                if (matches(*symbol)) emit(std::move(*symbol));
            }
            if (structural == "call") {
                if (auto call = syntax.call(pattern)) emit(std::move(*call));
            }
        }
        if (scope != &syntax.scope && (syntax.language == "json" || syntax.language == "yaml" || syntax.language == "toml")) return;
        if (!ts_tree_cursor_goto_first_child(&cursor)) return;
        TSNode prefix{};
        do {
            const auto child = ts_tree_cursor_current_node(&cursor);
            if (!ts_node_is_named(child)) continue;
            walk(cursor, {syntax.language, syntax.source, child, node, syntax.parent, *scope, syntax.rowOffset, prefix}, depth + 1);
            const View childType = ts_node_type(child);
            if (childType == "attribute_item" || childType == "decorator") {
                if (ts_node_is_null(prefix)) prefix = child;
            } else prefix = {};
            if (result.truncated || !result.unavailable.empty()) break;
        } while (ts_tree_cursor_goto_next_sibling(&cursor));
        ts_tree_cursor_goto_parent(&cursor);
    }
};
}

bool supports(const std::filesystem::path& path) { return languageFor(path) != nullptr; }

std::optional<std::string> load(std::ifstream& file, const ToolContext& context) {
    fs_tools::checkpoint(context);
    file.clear();
    file.seekg(0, std::ios::end);
    const auto size = file.tellg();
    if (size < 0) throw std::runtime_error("Cannot determine source size");
    if (size > static_cast<std::streamoff>(MAX_BYTES)) return std::nullopt;
    file.seekg(0);
    if (!file) throw std::runtime_error("Cannot seek to source start");
    std::string bytes;
    bytes.reserve(static_cast<std::size_t>(size));
    std::array<char, 16384> buffer;
    while (file) {
        fs_tools::checkpoint(context);
        file.read(buffer.data(), buffer.size());
        if (file.bad()) throw std::runtime_error("Failed to read source");
        bytes.append(buffer.data(), file.gcount());
        if (bytes.size() > MAX_BYTES) return std::nullopt;
    }
    return bytes;
}

Result analyze(const std::filesystem::path& path, View source, const ToolContext& context,
               View structural, View pattern) {
    fs_tools::checkpoint(context);
    const auto* language = languageFor(path);
    if (!language) return {{}, "unsupported language"};
    if (source.size() > MAX_BYTES) return {{}, "source exceeds 512 KiB"};
    if (source.contains('\0')) return {{}, "binary source"};
    for (auto line = source; !line.empty();) {
        auto end = line.find('\n');
        if (std::min(end, line.size()) > MAX_LINE_BYTES) return {{}, "line exceeds 16 KiB"};
        if (end == View::npos) break;
        line.remove_prefix(end + 1);
    }
    ParseSlot slot(context);
    Analysis analysis{context, structural, pattern};
    analysis.parse(*language, source);
    auto& result = analysis.result;
    if (language->id == "component" && !analysis.scripts && result.unavailable.empty())
        result.unavailable = "no supported inline component script";
    if (result.partial && result.symbols.empty() && result.unavailable.empty() && structural.empty())
        result.unavailable = "no reliable symbols in partial parse";
    fs_tools::checkpoint(context);
    return std::move(result);
}
}
