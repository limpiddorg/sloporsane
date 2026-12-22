#ifndef SOS_VERSION_HPP
#define SOS_VERSION_HPP

#include <functional>
#include <iosfwd>
#include <optional>
#include <string>
#include <string_view>

struct ToolContext;

namespace fs_tools {
std::string contentVersion(std::string_view bytes);
bool editableText(std::string_view bytes);

// Hash the raw bytes, including any sample already read. Visit 1-based lines without
// the UTF-8 BOM but with their line endings. The bool flags a clipped line prefix.
using LineVisitor = std::function<void(std::size_t, std::string_view, bool)>;
std::optional<std::string> scanText(std::istream& file, const ToolContext& context,
    std::size_t maxLineBytes, const LineVisitor& visit, std::string_view sample = {});
}

#endif // SOS_VERSION_HPP
