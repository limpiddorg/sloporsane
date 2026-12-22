#include "grep.hpp"
#include "common.hpp"
#include "version.hpp"
#include "read.hpp"
#include "outline.hpp"
#include "../../core/process.hpp"

#include <algorithm>
#include <cctype>
#include <chrono>
#include <fstream>
#include <map>
#include <stdexcept>

namespace {
namespace fs = std::filesystem;

constexpr std::size_t MAX_MATCHES = 100;
constexpr std::size_t MAX_CANDIDATES = 128;
constexpr std::size_t MAX_OUTPUT = 50 * 1024;

struct Match {
    std::size_t line;
    std::string text;
};

std::optional<std::string> verifiedVersion(const fs::path& file, const fs::path& expected,
                                           const std::vector<Match>& matches, const ToolContext& context) {
    fs_tools::checkpoint(context);
    std::error_code error;
    // Ripgrep does not follow symlinks below the search root. Do not follow a
    // substituted link or broaden the original permission when reopening a hit.
    if (fs::canonical(file, error) != expected || error || !fs::is_regular_file(expected, error)) return std::nullopt;
    const auto modified = fs::last_write_time(expected, error);
    if (error) return std::nullopt;
    std::size_t longest = 0;
    for (const auto& match : matches) {
        if (match.text.empty()) return std::nullopt;
        longest = std::max(longest, match.text.size());
    }
    std::ifstream input(expected, std::ios::binary);
    if (!input) return std::nullopt;
    std::string sample(4096, '\0');
    input.read(sample.data(), sample.size());
    sample.resize(input.gcount());
    if (!fs_tools::isTextSample(file, sample)) return std::nullopt;
    auto match = matches.begin();
    const auto version = fs_tools::scanText(input, context, longest,
        [&](std::size_t number, std::string_view line, bool clipped) {
            // Compare the entire reported line, including its original terminator,
            // before shortening anything for display. A mismatch leaves a hit unverified.
            while (match != matches.end() && match->line == number && !clipped && match->text == line) ++match;
        }, sample);
    if (match != matches.end() || fs::canonical(file, error) != expected || error ||
        fs::last_write_time(expected, error) != modified || error) return std::nullopt;
    return version;
}

std::string displayLine(std::string text, bool& truncated) {
    if (text.empty()) return "(match unavailable as UTF-8)";
    if (text.ends_with('\n')) text.pop_back();
    if (text.ends_with('\r')) text.pop_back();
    if (text.size() > 2000) {
        std::size_t end = 2000;
        while (end && (static_cast<unsigned char>(text[end]) & 0xc0) == 0x80) --end;
        text.resize(end);
        text += "... (line truncated)";
        truncated = true;
    }
    return text;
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
                           const std::string& query, const std::string& pattern, std::string& version) {
    if (!outline::supports(path)) return {.unavailable = "unsupported language"};
    if (!fs::is_regular_file(path)) return {.unavailable = "not a regular file"};
    std::ifstream file(path, std::ios::binary);
    if (!file) return {.unavailable = "cannot read file"};
    const auto source = outline::load(file, context);
    if (!source) return {.unavailable = "file exceeds 512 KiB"};
    if (!fs_tools::editableText(*source)) return {.unavailable = "binary source"};
    version = fs_tools::contentVersion(*source);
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
    std::string body, display, unavailable;
    for (const auto& file : candidates) {
        fs_tools::checkpoint(context);
        if (std::chrono::steady_clock::now() >= deadline) { truncated = true; break; }
        if (directory) fs_tools::checkExternal(context, file);
        std::string version;
        const auto result = searchFile(file, context, query, params.pattern, version);
        if (!result.unavailable.empty()) {
            if (skipped == 0) unavailable = file.string() + ": " + result.unavailable;
            ++skipped;
            continue;
        }
        partial |= result.partial;
        truncated |= result.truncated;
        bool first = true;
        for (const auto& symbol : result.symbols) {
            const auto header = first ? "\n[" + file.string() + "#" + version + "]\n" : "";
            std::string row = "  Lines " + std::to_string(symbol.first) + "-" + std::to_string(symbol.last) + ": " + symbol.kind + " ";
            if (!symbol.scope.empty()) row += symbol.scope + ".";
            row += symbol.name + " | " + symbol.signature + '\n';
            if (body.size() + header.size() + row.size() > MAX_OUTPUT) { full = true; break; }
            body += header + row;
            if (first) display += "\n" + file.string() + ":\n";
            display += row;
            first = false;
            if (++matches == MAX_MATCHES) { full = true; break; }
        }
        if (full) { truncated = true; break; }
    }
    const auto summary = "Found " + std::to_string(matches) + " matches\n";
    std::string notice;
    if (skipped) notice += "\nStructural search unavailable for " + std::to_string(skipped) + " file(s): " + unavailable +
        ". Omit structural to search text instead.\n";
    if (partial) notice += "\n(Partial parse: some matches may be missing.)";
    if (truncated) notice += "\n(Results truncated. Narrow the path or include filter.)";
    return {params.pattern, summary + body + notice, {{"matches", matches}, {"truncated", truncated}, {"partial", partial},
        {"skipped", skipped}, {"displayOutput", summary + display + notice}}, {}};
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
    return {"grep", "Search file contents with a regular expression. Returns up to 100 numbered matches grouped by [path#VERSION]. "
        "Use read for a fresh version if unavailable. include filters filenames (e.g. *.cpp). "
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
    const auto root = fs::canonical(path);
    fs_tools::checkExternal(context, root, directory);
    context.ask({"grep", {params.pattern}, {"*"}, {{"pattern", params.pattern}, {"path", path.string()}}});
    if (fs::canonical(path) != root) throw std::runtime_error("Search path changed. Run grep again.");
    if (!query.empty()) return structuralSearch(ripgrep, params, context, path, directory, query);
    const auto cwd = directory ? path : path.parent_path();
    std::vector<std::string> args{"--no-config", "--json", "--hidden", "--no-messages", "--glob=!**/.git/**"};
    if (params.include) args.push_back("--glob=" + *params.include);
    args.insert(args.end(), {"--", params.pattern, directory ? "." : path.filename().string()});
    std::map<fs::path, std::vector<Match>> files;
    std::size_t count = 0;
    const auto result = core::runProcess(ripgrep, args, cwd, context.checkCancelled, [&](const std::string& line) {
        const auto record = nlohmann::json::parse(line);
        if (record.at("type") != "match") return true;
        const auto& data = record.at("data");
        const auto name = data.at("path").at("text").get<std::string>();
        if (name.empty() || name.contains('\0')) throw std::runtime_error("Invalid search result path");
        const auto relative = (cwd / name).lexically_normal().lexically_relative(cwd);
        if (relative.empty() || *relative.begin() == ".." || (!directory && relative != path.filename()))
            throw std::runtime_error("Search result outside the requested path. Use read for a fresh version.");
        // Ripgrep reports non-UTF-8 lines as base64 `bytes` instead of `text`.
        files[relative].push_back({data.at("line_number").get<std::size_t>(), data.at("lines").value("text", "")});
        return ++count < MAX_MATCHES;
    });
    if (!result.stopped && result.exitCode != 0 && result.exitCode != 1)
        throw std::runtime_error("grep failed: " + result.error);
    std::string output = !count ? "No files found" : "Found " + std::to_string(count) + " matches\n";
    std::string display = output;
    bool truncated = result.stopped;
    for (auto& [relative, matches] : files) {
        const auto file = cwd / relative;
        std::ranges::sort(matches, {}, &Match::line);
        const auto version = verifiedVersion(file, directory ? root / relative : root, matches, context);
        display += "\n" + file.string() + ":\n";
        if (version) output += "\n[" + file.string() + "#" + *version + "]\n";
        else output += "\n" + file.string() + ": Version unavailable. Use read for a fresh version before editing.\n";
        for (auto& match : matches) {
            const auto line = "  Line " + std::to_string(match.line) + ": " + displayLine(std::move(match.text), truncated) + '\n';
            output += line;
            display += line;
        }
    }
    if (result.stopped) {
        constexpr auto NOTICE = "\n(Results truncated. Use a more specific path or pattern.)";
        output += NOTICE;
        display += NOTICE;
    }
    return {params.pattern, output, {{"matches", count}, {"truncated", truncated}, {"displayOutput", std::move(display)}}, {}};
}
