#include "reply_push.hpp"
#include <cpr/cpr.h>
#include <nlohmann/json.hpp>
#include <openssl/rand.h>
#include <algorithm>
#include <array>
#include <chrono>
#include <future>
#include <mutex>
#include <stdexcept>

namespace {
constexpr std::size_t MAX_PUSHES = 4;
constexpr std::size_t MAX_FLOW_REFERENCES = 32;
constexpr auto FLOW_PUSH_TTL = std::chrono::hours(24);

bool validToken(const nlohmann::json& value) {
    if (!value.is_string()) return false;
    const auto& text = value.get_ref<const std::string&>();
    return text.size() == 64 && text.find_first_not_of("0123456789abcdef") == std::string::npos;
}
}

ReplyWatch ReplyWatch::start(const std::optional<ReplyPush>& sender) {
    ReplyWatch watch;
    if (sender) watch.subscribers.push_back(*sender);
    // Randomness failure must not block chat or lose the sender's notification.
    unsigned char bytes[16];
    if (RAND_bytes(bytes, sizeof(bytes)) != 1) return watch;
    constexpr char HEX[] = "0123456789abcdef";
    for (auto byte : bytes) {
        watch.id += HEX[byte >> 4];
        watch.id += HEX[byte & 15];
    }
    return watch;
}

void ReplyWatch::subscribe(const ReplyPush& push) {
    // Reattaching the same device must not replace its original reference.
    if (std::ranges::find(subscribers, push.delivery, &ReplyPush::delivery) != subscribers.end()) return;
    if (subscribers.size() >= MAX_PUSHES) throw std::logic_error("Too many reply subscribers");
    subscribers.push_back(push);
}

std::optional<ReplyPush> ReplyPush::parse(const nlohmann::json& value) {
    if (!value.contains("delivery") || !validToken(value.at("delivery")) ||
        !value.contains("reference") || !validToken(value.at("reference"))) return std::nullopt;
    return ReplyPush{value.at("delivery").get<std::string>(), value.at("reference").get<std::string>()};
}

std::string FlowPush::parseReference(const nlohmann::json& value) {
    return validToken(value) ? value.get<std::string>() : std::string{};
}

std::optional<FlowPush> FlowPush::parse(const nlohmann::json& value) {
    if (!value.contains("delivery") || !validToken(value.at("delivery")) || !value.contains("references")) return std::nullopt;
    const auto& refs = value.at("references");
    if (!refs.is_array() || refs.empty() || refs.size() > MAX_FLOW_REFERENCES) return std::nullopt;
    FlowPush result{value.at("delivery").get<std::string>(), {}};
    for (const auto& ref : refs) {
        auto token = parseReference(ref);
        if (token.empty() || token == result.delivery || std::ranges::contains(result.references, token)) return std::nullopt;
        result.references.push_back(std::move(token));
    }
    return result;
}

void FlowPushSubscriptions::subscribe(const std::string& workspace, const FlowPush& push, Clock::time_point now) {
    std::erase_if(subscriptions, [&](const auto& item) {
        return item.expires <= now || item.push.delivery == push.delivery;
    });
    if (subscriptions.size() < MAX_PUSHES) subscriptions.push_back({workspace, push, now + FLOW_PUSH_TTL});
}

std::vector<ReplyPush> FlowPushSubscriptions::take(const std::string& workspace, const std::string& directRunId, Clock::time_point now) {
    std::vector<ReplyPush> result;
    for (auto& item : subscriptions) {
        if (item.workspace != workspace || item.expires <= now) continue;
        result.push_back({item.push.delivery, std::move(item.push.references.back())});
        item.push.references.pop_back();
        const auto& reference = result.back().reference;
        std::erase_if(routes, [&](const auto& route) { return route.expires <= now || route.reference == reference; });
        if (!directRunId.empty()) {
            if (routes.size() >= MAX_PUSHES * MAX_FLOW_REFERENCES) routes.pop_front();
            routes.push_back({workspace, reference, directRunId, now + FLOW_PUSH_TTL});
        }
    }
    std::erase_if(subscriptions, [&](const auto& item) { return item.expires <= now || item.push.references.empty(); });
    return result;
}

std::string FlowPushSubscriptions::resolve(const std::string& workspace, const std::string& reference, Clock::time_point now) const {
    for (const auto& route : routes)
        if (route.expires > now && route.workspace == workspace && route.reference == reference) return route.runId;
    return {};
}

namespace {
void notify(ReplyPush push) {
    cpr::Session client;
    client.SetUrl(cpr::Url{"https://push.limpidd.com/v1/notify"});
    client.SetRedirect(cpr::Redirect{false});
    client.SetConnectTimeout(cpr::ConnectTimeout{2000});
    client.SetTimeout(cpr::Timeout{5000});
    client.SetHeader(cpr::Header{{"Authorization", "Bearer " + push.delivery}, {"Content-Type", "application/json"}});
    client.SetBody(cpr::Body{nlohmann::json{{"reference", push.reference}}.dump()});
    client.SetWriteCallback(cpr::WriteCallback{[](std::string_view, intptr_t) { return false; }});
    (void)client.Post();
}
}

void ReplyPush::schedule(ReplyPush push) noexcept {
    // Drop excess notifications instead of queuing secrets or blocking the session loop.
    static std::mutex mutex;
    static std::array<std::future<void>, MAX_PUSHES> requests;
    try {
        std::lock_guard lock(mutex);
        for (auto& request : requests) {
            if (request.valid() && request.wait_for(std::chrono::seconds(0)) != std::future_status::ready) continue;
            request = std::async(std::launch::async, notify, std::move(push));
            return;
        }
    } catch (...) {
        // Scheduling and transport failures are best effort; never log credentials.
    }
}
