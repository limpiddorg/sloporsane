#include "flow_result.hpp"
#include "../transformers/openai/responses_types.hpp"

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

namespace {
// Match Responses replay boundaries, not per-fragment annotations. Without
// provider metadata the enclosing Message is the only known text boundary.
bool sameTextItem(const TextContent& first, const TextContent& next) {
    if (first.provider != next.provider) return false;
    if (!first.provider) return true;
    const auto a = first.providerData.get<openai_responses::TextMetadata>();
    const auto b = next.providerData.get<openai_responses::TextMetadata>();
    return a.itemId == b.itemId && a.phase == b.phase;
}
}

std::optional<FlowResult> FlowResult::parse(const Message& message, const json& switchConditions) {
    if (message.role != MessageRole::ASSISTANT) return std::nullopt;
    for (const auto& part : message.content)
        if (std::holds_alternative<ToolCallContent>(part) || std::holds_alternative<ToolResultContent>(part))
            return std::nullopt;
    if (!switchConditions.is_null()) {
        std::string text;
        for (const auto& part : message.content)
            if (const auto* value = std::get_if<TextContent>(&part)) text += value->text;
        auto result = json::parse(text, nullptr, false);
        if (result.size() != 1 || !result.contains("results")) return std::nullopt;
        auto summary = switchSummary(switchConditions, result.at("results"));
        if (summary.empty()) return std::nullopt;
        return FlowResult{false, std::move(summary), std::move(result.at("results"))};
    }

    std::vector<std::size_t> progress;
    for (std::size_t i = 0; i < message.content.size();) {
        const auto* first = std::get_if<TextContent>(&message.content[i++]);
        if (!first) continue;
        std::string text = first->text;
        while (i < message.content.size()) {
            const auto* next = std::get_if<TextContent>(&message.content[i]);
            if (!next || !sameTextItem(*first, *next)) break;
            text += next->text;
            ++i;
        }
        const auto result = json::parse(text, nullptr, false);
        if (result.contains("success") && result.at("success").is_boolean() &&
                result.contains("output") && result.at("output").is_string()) {
            const auto& output = result.at("output").get_ref<const std::string&>();
            if (output.find_first_not_of(" \t\r\n\v\f") != std::string::npos)
                return FlowResult{result.at("success").get<bool>(), output, nullptr, std::move(progress)};
        }
        progress.push_back(i);
    }
    return std::nullopt;
}
