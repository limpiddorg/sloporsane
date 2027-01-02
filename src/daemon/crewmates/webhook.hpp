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
};

WebhookEvent verifyWebhook(const nlohmann::json& input);
using WebhookReply = std::function<nlohmann::json(const std::string&, const std::function<void()>&)>;
WebhookReply webhookReply(const WebhookEvent& event, std::shared_ptr<mcp::Connections> connections,
    const std::string& workspace);

#endif // SOS_WEBHOOK_HPP
