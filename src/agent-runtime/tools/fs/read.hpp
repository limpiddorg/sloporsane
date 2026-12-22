#ifndef SOS_READ_TOOL_HPP
#define SOS_READ_TOOL_HPP

#include "../tool.hpp"

#include <optional>

namespace fs_tools {
bool isTextSample(const std::filesystem::path& path, const std::string& sample);
}

struct ReadRange {
    std::size_t first;
    std::size_t last;
};

struct ReadArguments {
    std::string filePath;
    std::optional<std::size_t> offset;
    std::optional<std::size_t> limit;
    std::vector<ReadRange> ranges;
    bool outline = false;
};

void from_json(const nlohmann::json& json, ReadArguments& arguments);

class ReadTool : public Tool {
public:
    ToolDefinition getDefinition() const override;
    ToolResult execute(const nlohmann::json& arguments, const ToolContext& context) const override;
};

#endif // SOS_READ_TOOL_HPP
