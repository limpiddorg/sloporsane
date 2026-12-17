#include "reply_push.hpp"
#include <cpr/cpr.h>
#include <nlohmann/json.hpp>
#include <array>
#include <chrono>
#include <future>
#include <mutex>

std::optional<ReplyPush> ReplyPush::parse(const nlohmann::json& value) {
    const auto valid = [&](const char* key) {
        const auto field = value.find(key);
        if (field == value.end() || !field->is_string()) return false;
        const auto& text = field->get_ref<const std::string&>();
        return text.size() == 64 && text.find_first_not_of("0123456789abcdef") == std::string::npos;
    };
    if (!valid("delivery") || !valid("reference")) return std::nullopt;
    return ReplyPush{value.at("delivery").get<std::string>(), value.at("reference").get<std::string>()};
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
    static std::array<std::future<void>, 4> requests;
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
