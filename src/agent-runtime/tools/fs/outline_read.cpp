#include "outline.hpp"
#include "version.hpp"

#include <algorithm>

namespace outline {
std::optional<ToolResult> read(std::ifstream& file, const std::filesystem::path& path,
                               const std::string& title, const ToolContext& context, std::string& notice) {
    const auto fallback = [&](const std::string& reason) {
        notice = "Outline unavailable: " + reason + ". Showing a text preview instead.";
        return std::nullopt;
    };
    if (!supports(path)) return fallback("unsupported language");
    const auto source = load(file, context);
    if (!source) return fallback("source exceeds 512 KiB");
    if (!fs_tools::editableText(*source)) throw std::runtime_error("Cannot read binary file: " + path.string());
    const auto result = analyze(path, *source, context);
    if (!result.unavailable.empty()) return fallback(result.unavailable);

    constexpr std::size_t MAX_OUTLINE = 24 * 1024;
    std::string text;
    std::size_t next = 0;
    if (result.partial) text = "Partial outline: some syntax could not be analyzed.\n";
    for (const auto& symbol : result.symbols) {
        std::string row(2 * symbol.depth, ' ');
        row += std::to_string(symbol.first) + "-" + std::to_string(symbol.last) + "  " + symbol.signature + '\n';
        if (text.size() + row.size() > MAX_OUTLINE) {
            next = symbol.first;
            break;
        }
        text += row;
    }
    if (result.symbols.empty()) text += "No outline symbols found.\n";
    const bool truncated = next || result.truncated;
    if (truncated) {
        if (!next) next = result.symbols.empty() ? 1 : result.symbols.back().first;
        text += "Outline truncated. Read source with offset=" + std::to_string(next) + " or narrow the search with grep.";
    } else text.pop_back();
    const auto total = std::count(source->begin(), source->end(), '\n') + (!source->empty() && source->back() != '\n');
    const auto version = fs_tools::contentVersion(*source);
    const auto header = "[" + path.string() + "#" + version + "]\n";
    return ToolResult{title, header + "<outline>\n" + text + "\n</outline>",
        {{"preview", text.substr(0, text.find('\n'))}, {"version", version}, {"truncated", truncated}, {"loaded", nlohmann::json::array()},
         {"display", {{"type", "file"}, {"path", path.string()}, {"outline", true}, {"text", text},
                      {"totalLines", total}, {"truncated", truncated}}}}, {}};
}
}
