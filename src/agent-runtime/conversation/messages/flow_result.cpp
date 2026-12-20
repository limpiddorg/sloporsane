#include "flow_result.hpp"

std::optional<FlowResult> FlowResult::parse(const Message& message) {
    if (message.role != MessageRole::ASSISTANT) return std::nullopt;
    std::string text;
    for (const auto& part : message.content) {
        if (std::holds_alternative<ToolCallContent>(part)) return std::nullopt;
        if (const auto* value = std::get_if<TextContent>(&part)) text += value->text;
    }
    const auto result = nlohmann::json::parse(text, nullptr, false);
    if (!result.contains("success") || !result.at("success").is_boolean() ||
        !result.contains("output") || !result.at("output").is_string()) return std::nullopt;
    const auto& output = result.at("output").get_ref<const std::string&>();
    if (output.find_first_not_of(" \t\r\n") == std::string::npos) return std::nullopt;
    return FlowResult{result.at("success").get<bool>(), output};
}
