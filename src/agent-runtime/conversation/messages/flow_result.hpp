#ifndef SOS_FLOW_RESULT_HPP
#define SOS_FLOW_RESULT_HPP

#include "message.hpp"

struct FlowResult {
    bool success;
    std::string output;
    nlohmann::json switchResults;
    // Exclusive content boundaries of complete messages preceding the verdict.
    std::vector<std::size_t> progressEnds;

    static std::optional<FlowResult> parse(const Message& message, const nlohmann::json& switchConditions = nullptr);
    static std::string switchSummary(const nlohmann::json& conditions, const nlohmann::json& results);
};

#endif // SOS_FLOW_RESULT_HPP
