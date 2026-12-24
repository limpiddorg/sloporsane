#ifndef SOS_REPLY_PUSH_HPP
#define SOS_REPLY_PUSH_HPP

#include <chrono>
#include <deque>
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

// The relay deduplicates references. Each result needs a fresh phone-issued route,
// including jobs that start after the phone disconnects.
struct FlowPush {
    std::string delivery;
    std::vector<std::string> references;
    static std::optional<FlowPush> parse(const nlohmann::json& value);
    static std::string parseReference(const nlohmann::json& value);
};

class FlowPushSubscriptions {
public:
    using Clock = std::chrono::steady_clock;
    void subscribe(const std::string& workspace, const FlowPush& push, Clock::time_point now = Clock::now());
    std::vector<ReplyPush> take(const std::string& workspace, const std::string& directRunId, Clock::time_point now = Clock::now());
    std::string resolve(const std::string& workspace, const std::string& reference, Clock::time_point now = Clock::now()) const;
private:
    struct Subscription { std::string workspace; FlowPush push; Clock::time_point expires; };
    std::vector<Subscription> subscriptions;
    // Issued references outlive subscription renewal, but never retain delivery credentials.
    struct Route { std::string workspace, reference, runId; Clock::time_point expires; };
    std::deque<Route> routes;
};

#endif
