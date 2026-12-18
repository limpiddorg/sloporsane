#ifndef SOS_REPLY_PUSH_HPP
#define SOS_REPLY_PUSH_HPP

#include <nlohmann/json_fwd.hpp>
#include <optional>
#include <string>
#include <vector>

struct ReplyPush {
    std::string delivery;
    std::string reference;

    static std::optional<ReplyPush> parse(const nlohmann::json& value);
    static void schedule(ReplyPush push) noexcept;
};

struct ReplyWatch {
    std::string id;
    std::vector<ReplyPush> subscribers;

    static ReplyWatch start(const std::optional<ReplyPush>& sender);
    void subscribe(const ReplyPush& push);
};

#endif
