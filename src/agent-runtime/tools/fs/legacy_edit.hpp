#ifndef SOS_LEGACY_EDIT_TOOL_HPP
#define SOS_LEGACY_EDIT_TOOL_HPP

#include "../tool.hpp"

struct LegacyEditArguments {
    std::string filePath;
    std::string oldString;
    std::string newString;
    bool replaceAll = false;
};
void from_json(const nlohmann::json& json, LegacyEditArguments& arguments);

class LegacyEditTool : public Tool {
public:
    explicit LegacyEditTool(bool explained = false) : explained(explained) {}
    ToolDefinition getDefinition() const override;
    ToolResult execute(const nlohmann::json& arguments, const ToolContext& context) const override;
private:
    bool explained;
};

#endif // SOS_LEGACY_EDIT_TOOL_HPP
