#ifndef SOS_FLOW_RESULT_HPP
#define SOS_FLOW_RESULT_HPP

#include "message.hpp"

struct FlowResult {
    bool success;
    std::string output;

    static std::optional<FlowResult> parse(const Message& message);
};

#endif // SOS_FLOW_RESULT_HPP
