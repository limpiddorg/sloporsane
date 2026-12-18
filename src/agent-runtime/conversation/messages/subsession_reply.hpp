#ifndef SOS_SUBSESSION_REPLY_HPP
#define SOS_SUBSESSION_REPLY_HPP

#include "message.hpp"

// Reports stay hidden in history. Frame them only at the model boundary so
// replays (including older JSON reports) get the same protection exactly once.
inline std::optional<std::string> framedSubsessionReply(const Message& message) {
    if (message.role != MessageRole::SYSTEM || !message.id.starts_with("subsession_reply_")) return std::nullopt;
    std::string result = "<subsession_reply>\n";
    for (const auto& part : message.content) {
        for (char c : std::get<TextContent>(part).text) {
            switch (c) {
                case '&': result += "&amp;"; break;
                case '<': result += "&lt;"; break;
                case '>': result += "&gt;"; break;
                default: result += c;
            }
        }
    }
    result += "\n</subsession_reply>";
    return result;
}

#endif // SOS_SUBSESSION_REPLY_HPP
