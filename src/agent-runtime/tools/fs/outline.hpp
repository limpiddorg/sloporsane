#ifndef SOS_OUTLINE_HPP
#define SOS_OUTLINE_HPP

#include "../tool.hpp"

#include <fstream>
#include <optional>
#include <string_view>

namespace outline {
inline constexpr std::size_t MAX_BYTES = 512 * 1024;

struct Symbol {
    std::string kind, name, scope, signature;
    std::size_t first, last, depth;
};

struct Result {
    std::vector<Symbol> symbols;
    std::string unavailable;
    bool partial = false;
    bool truncated = false;
};

bool supports(const std::filesystem::path& path);
std::optional<ToolResult> read(std::ifstream& file, const std::filesystem::path& path,
                               const std::string& title, const ToolContext& context, std::string& notice);
// Read from the beginning of an authorized regular file; nullopt means too large.
std::optional<std::string> load(std::ifstream& file, const ToolContext& context);
// Empty structural selects outline, otherwise filter by definition, method (owner) or call.
Result analyze(const std::filesystem::path& path, std::string_view source, const ToolContext& context,
               std::string_view structural = {}, std::string_view pattern = {});
}

#endif
