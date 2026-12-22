#include "flow_result.hpp"

#include <unordered_map>

using nlohmann::json;

std::string FlowResult::switchSummary(const json& conditions, const json& results) {
    if (!conditions.is_array() || conditions.empty() || !results.is_array() || conditions.size() != results.size()) return {};
    std::unordered_map<std::string, const json*> remaining;
    for (const auto& result : results) {
        if (result.size() != 3 || !result.contains("id") || !result.at("id").is_string() ||
            !result.contains("satisfied") || !result.at("satisfied").is_boolean() ||
            !result.contains("reason") || !result.at("reason").is_string() ||
            result.at("reason").get_ref<const std::string&>().find_first_not_of(" \t\r\n\v\f") == std::string::npos ||
            !remaining.emplace(result.at("id").get<std::string>(), &result).second) return {};
    }
    // The frozen definition owns both display names and ordering, never the model.
    std::string summary;
    for (const auto& condition : conditions) {
        if (!condition.contains("id") || !condition.at("id").is_string() ||
            !condition.contains("name") || !condition.at("name").is_string()) return {};
        auto entry = remaining.extract(condition.at("id").get<std::string>());
        if (entry.empty()) return {};
        const auto& result = *entry.mapped();
        if (!summary.empty()) summary += '\n';
        summary += "- " + condition.at("name").get<std::string>() +
            (result.at("satisfied").get<bool>() ? ": Satisfied. " : ": Not satisfied. ") + result.at("reason").get<std::string>();
    }
    return summary;
}

std::optional<FlowResult> FlowResult::parse(const Message& message, const json& switchConditions) {
    if (message.role != MessageRole::ASSISTANT) return std::nullopt;
    std::string text;
    for (const auto& part : message.content) {
        if (std::holds_alternative<ToolCallContent>(part)) return std::nullopt;
        if (const auto* value = std::get_if<TextContent>(&part)) text += value->text;
    }
    auto result = json::parse(text, nullptr, false);
    if (!switchConditions.is_null()) {
        if (result.size() != 1 || !result.contains("results")) return std::nullopt;
        auto summary = switchSummary(switchConditions, result.at("results"));
        if (summary.empty()) return std::nullopt;
        return FlowResult{false, std::move(summary), std::move(result.at("results"))};
    }
    if (!result.contains("success") || !result.at("success").is_boolean() ||
        !result.contains("output") || !result.at("output").is_string()) return std::nullopt;
    const auto& output = result.at("output").get_ref<const std::string&>();
    if (output.find_first_not_of(" \t\r\n") == std::string::npos) return std::nullopt;
    return FlowResult{result.at("success").get<bool>(), output};
}
