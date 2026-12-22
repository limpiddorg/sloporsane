#include "grep.hpp"
#include "common.hpp"
#include "outline.hpp"
#include "../../core/process.hpp"

#include <algorithm>
#include <cctype>
#include <chrono>
#include <stdexcept>

namespace {
namespace fs = std::filesystem;

constexpr std::size_t MAX_MATCHES = 100;
constexpr std::size_t MAX_CANDIDATES = 128;
constexpr std::size_t MAX_OUTPUT = 50 * 1024;

struct Match {
    std::string path;
    std::size_t line;
    std::string text;
};
void from_json(const nlohmann::json& json, Match& match) {
    const auto& data = json.at("data");
    data.at("path").at("text").get_to(match.path);
    data.at("line_number").get_to(match.line);
    data.at("lines").at("text").get_to(match.text);
}

std::string structuralQuery(const nlohmann::json& arguments, const std::string& pattern) {
    if (!arguments.contains("structural")) return {};
    const auto& query = arguments.at("structural");
    if (query != "definition" && query != "method" && query != "call")
        throw std::invalid_argument("structural must be definition, method or call");
    if (std::isdigit(static_cast<unsigned char>(pattern.front())) ||
        std::ranges::any_of(pattern, [](unsigned char ch) {
            return ch < 128 && !std::isalnum(ch) && ch != '_' && ch != '$';
        })) throw std::invalid_argument("structural requires an exact simple name, not a regular expression");
    return query.get<std::string>();
}

bool collectCandidates(const fs::path& ripgrep, const GrepArguments& params, const ToolContext& context,
                       const fs::path& directory, std::vector<fs::path>& candidates) {
    // One record per literal hit file. The NUL before the count disambiguates embedded newlines.
    std::vector<std::string> args{"--no-config", "--hidden", "--no-messages", "--fixed-strings",
        "--with-filename", "--count", "--max-count=1", "--null"};
    if (params.include) args.push_back("--glob=" + *params.include);
    args.insert(args.end(), {"--glob=!**/.git/**", "--", params.pattern, "."});
    std::string filename;
    const auto result = core::runProcess(ripgrep, args, directory, context.checkCancelled, [&](const std::string& line) {
        const auto end = line.find('\0');
        filename.append(line, 0, end);
        if (end == std::string::npos) { filename += '\n'; return true; }
        if (candidates.size() == MAX_CANDIDATES) return false;
        candidates.push_back((directory / filename).lexically_normal());
        filename.clear();
        return true;
    });
    if (!result.stopped && result.exitCode != 0 && result.exitCode != 1)
        throw std::runtime_error("grep failed: " + result.error);
    return result.stopped;
}

outline::Result searchFile(const fs::path& path, const ToolContext& context,
                           const std::string& query, const std::string& pattern) {
    if (!outline::supports(path)) return {.unavailable = "unsupported language"};
    if (!fs::is_regular_file(path)) return {.unavailable = "not a regular file"};
    std::ifstream file(path, std::ios::binary);
    if (!file) return {.unavailable = "cannot read file"};
    const auto source = outline::load(file, context);
    if (!source) return {.unavailable = "file exceeds 512 KiB"};
    return outline::analyze(path, *source, context, query, pattern);
}

ToolResult structuralSearch(const fs::path& ripgrep, const GrepArguments& params, const ToolContext& context,
                            const fs::path& path, bool directory, const std::string& query) {
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(30);
    std::vector<fs::path> candidates;
    bool truncated = directory && collectCandidates(ripgrep, params, context, path, candidates);
    if (!directory) candidates.push_back(path);

    std::size_t matches = 0, skipped = 0;
    bool partial = false, full = false;
    std::string body, unavailable;
    for (const auto& file : candidates) {
        fs_tools::checkpoint(context);
        if (std::chrono::steady_clock::now() >= deadline) { truncated = true; break; }
        if (directory) fs_tools::checkExternal(context, file);
        const auto result = searchFile(file, context, query, params.pattern);
        if (!result.unavailable.empty()) {
            if (skipped == 0) unavailable = file.string() + ": " + result.unavailable;
            ++skipped;
            continue;
        }
        partial |= result.partial;
        truncated |= result.truncated;
        bool first = true;
        for (const auto& symbol : result.symbols) {
            std::string row = first ? "\n" + file.string() + ":\n" : "";
            row += "  Lines " + std::to_string(symbol.first) + "-" + std::to_string(symbol.last) + ": " + symbol.kind + " ";
            if (!symbol.scope.empty()) row += symbol.scope + ".";
            row += symbol.name + " | " + symbol.signature + '\n';
            if (body.size() + row.size() > MAX_OUTPUT) { full = true; break; }
            body += row;
            first = false;
            if (++matches == MAX_MATCHES) { full = true; break; }
        }
        if (full) { truncated = true; break; }
    }
    std::string output = "Found " + std::to_string(matches) + " matches\n" + body;
    if (skipped) output += "\nStructural search unavailable for " + std::to_string(skipped) + " file(s): " + unavailable +
        ". Omit structural to search text instead.\n";
    if (partial) output += "\n(Partial parse: some matches may be missing.)";
    if (truncated) output += "\n(Results truncated. Narrow the path or include filter.)";
    return {params.pattern, output, {{"matches", matches}, {"truncated", truncated}, {"partial", partial}, {"skipped", skipped}}, {}};
}
}

void from_json(const nlohmann::json& json, GrepArguments& value) {
    json.at("pattern").get_to(value.pattern);
    if (value.pattern.empty()) throw std::invalid_argument("pattern is required");
    value.path = json.contains("path") ? std::optional(json.at("path").get<std::string>()) : std::nullopt;
    value.include = json.contains("include") ? std::optional(json.at("include").get<std::string>()) : std::nullopt;
}

GrepTool::GrepTool(std::filesystem::path ripgrep) : ripgrep(std::move(ripgrep)) {}

ToolDefinition GrepTool::getDefinition() const {
    return {"grep", "Search file contents with a regular expression. Returns paths, line numbers and matching text, up to 100 matches. include filters filenames (e.g. *.cpp). "
        "Set structural for syntax-only matches with line ranges and signatures. Use an exact simple name as pattern: "
        "definition for named definitions, method for methods of the named class, call for calls to the named function (no type resolution).",
        {{"type", "object"}, {"properties", {{"pattern", {{"type", "string"}}}, {"path", {{"type", "string"}}},
            {"include", {{"type", "string"}}}, {"structural", {{"type", "string"}, {"enum", {"definition", "method", "call"}}}}}}, {"required", {"pattern"}}}};
}

ToolResult GrepTool::execute(const nlohmann::json& arguments, const ToolContext& context) const {
    const auto params = arguments.get<GrepArguments>();
    const auto query = structuralQuery(arguments, params.pattern);
    const auto path = fs_tools::resolve(context, params.path.value_or(context.directory.string()));
    const bool directory = std::filesystem::is_directory(path);
    if (!directory && !std::filesystem::is_regular_file(path)) throw std::runtime_error("Search path not found: " + path.string());
    fs_tools::checkExternal(context, path, directory);
    context.ask({"grep", {params.pattern}, {"*"}, {{"pattern", params.pattern}, {"path", path.string()}}});
    if (!query.empty()) return structuralSearch(ripgrep, params, context, path, directory, query);
    const auto cwd = directory ? path : path.parent_path();
    std::vector<std::string> args{"--no-config", "--json", "--hidden", "--no-messages", "--glob=!**/.git/**"};
    if (params.include) args.push_back("--glob=" + *params.include);
    args.insert(args.end(), {"--", params.pattern, directory ? "." : path.filename().string()});
    std::vector<Match> matches;
    const auto result = core::runProcess(ripgrep, args, cwd, context.checkCancelled, [&](const std::string& line) {
        const auto record = nlohmann::json::parse(line);
        if (record.at("type") != "match") return true;
        auto match = record.get<Match>();
        match.path = (cwd / match.path).lexically_normal().string();
        while (!match.text.empty() && (match.text.back() == '\n' || match.text.back() == '\r')) match.text.pop_back();
        if (match.text.size() > 2000) {
            std::size_t end = 2000;
            while (end && (static_cast<unsigned char>(match.text[end]) & 0xc0) == 0x80) --end;
            match.text = match.text.substr(0, end) + "...";
        }
        matches.push_back(std::move(match));
        return matches.size() < MAX_MATCHES;
    });
    if (!result.stopped && result.exitCode != 0 && result.exitCode != 1)
        throw std::runtime_error("grep failed: " + result.error);
    std::string output = matches.empty() ? "No files found" : "Found " + std::to_string(matches.size()) + " matches\n";
    std::string current;
    for (const auto& match : matches) {
        if (current != match.path) { current = match.path; output += "\n" + current + ":\n"; }
        output += "  Line " + std::to_string(match.line) + ": " + match.text + '\n';
    }
    if (result.stopped) output += "\n(Results truncated. Use a more specific path or pattern.)";
    return {params.pattern, output, {{"matches", matches.size()}, {"truncated", result.stopped}}, {}};
}
