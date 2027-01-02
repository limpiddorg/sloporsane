#ifndef SOS_WEBHOOK_HPP
#define SOS_WEBHOOK_HPP

#include <nlohmann/json.hpp>
#include <functional>
#include <memory>
#include <string>
#include <vector>

namespace mcp { class Connections; }
struct WebhookReplyGrant;

struct WebhookEvent {
    std::string account, crewmateId, source, eventId, sender, text;
    std::vector<std::string> conversation;
    nlohmann::json context() const;

    // Only verified events can carry a reply grant. Copies share its single use.
    std::shared_ptr<WebhookReplyGrant> replyGrant;
    bool managed = false;
};

// Even when the owner is missing, validate the managed request and any
// existing pins before reporting a stale binding. Never provision in that case.
void configureWebhook(const nlohmann::json& input, bool activeOwner = true);
void removeManagedWebhook(const std::string& owner);
WebhookEvent verifyWebhook(const nlohmann::json& input, bool managedBridge = false);
using WebhookReply = std::function<nlohmann::json(const std::string&, const std::function<void()>&)>;
WebhookReply webhookReply(const WebhookEvent& event, std::shared_ptr<mcp::Connections> connections,
    const std::string& workspace);

#endif // SOS_WEBHOOK_HPP
