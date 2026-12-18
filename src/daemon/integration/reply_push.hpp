#ifndef SOS_REPLY_PUSH_HPP
#define SOS_REPLY_PUSH_HPP

#include <nlohmann/json_fwd.hpp>
#include <optional>
#include <string>

struct ReplyPush {
    std::string delivery;
    std::string reference;

    static std::optional<ReplyPush> parse(const nlohmann::json& value);
    static void schedule(ReplyPush push) noexcept;
};

#endif
