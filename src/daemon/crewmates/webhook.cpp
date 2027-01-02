#include "webhook.hpp"
#include "../mcp/connections.hpp"
#include "../mcp/fingerprint.hpp"
#include <agent-runtime/common/path_resolution.hpp>
#include <openssl/crypto.h>
#include <openssl/hmac.h>
#include <algorithm>
#include <array>
#include <atomic>
#include <cerrno>
#include <chrono>
#include <fcntl.h>
#include <regex>
#include <set>
#include <sys/stat.h>
#include <unistd.h>

struct WebhookReplyGrant {
    std::string policyDigest, server, identity, tool, textField;
    nlohmann::json arguments;
    std::atomic<bool> used{false};
};

namespace {
using Json = nlohmann::json;
constexpr auto MAX_BYTES = 64 * 1024;
constexpr std::size_t MAX_CONVERSATION_PARTS = 8;
constexpr std::string_view HEX = "0123456789abcdef";

void require(bool valid) {
    if (!valid) throw std::invalid_argument("Webhook rejected");
}

std::string readPolicy() {
    struct Descriptor {
        int fd;
        ~Descriptor() { if (fd >= 0) ::close(fd); }
    } input{::open(PathResolution::webhooksFile().c_str(), O_RDONLY | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC)};
    struct stat status{};
    require(input.fd >= 0 && ::fstat(input.fd, &status) == 0 && S_ISREG(status.st_mode) &&
        status.st_uid == ::geteuid() && (status.st_mode & 07777) == 0600);
    std::string bytes;
    std::array<char, 4096> buffer;
    for (;;) {
        const auto count = ::read(input.fd, buffer.data(), buffer.size());
        if (count < 0 && errno == EINTR) continue;
        if (!count) return bytes;
        require(count > 0 && bytes.size() + count <= MAX_BYTES);
        bytes.append(buffer.data(), count);
    }
}

Json parse(const std::string& bytes) {
    // Reject ambiguous keys rather than silently accepting the last destination or sender list.
    std::vector<std::set<std::string>> keys;
    require(!bytes.contains('\0'));
    return Json::parse(bytes, [&](int depth, Json::parse_event_t event, Json& value) {
        require(depth <= 8);
        if (event == Json::parse_event_t::object_start) keys.emplace_back();
        if (event == Json::parse_event_t::key) require(keys.back().insert(value.get<std::string>()).second);
        if (event == Json::parse_event_t::object_end) keys.pop_back();
        return true;
    });
}

bool hexDigest(const std::string& text) {
    return text.size() == 64 && text.find_first_not_of(HEX) == std::string::npos;
}

void authenticate(const std::string& key, const std::string& body, const std::string& signature) {
    require(hexDigest(key) && hexDigest(signature) && body.size() <= MAX_BYTES);
    unsigned char digest[SHA256_DIGEST_LENGTH];
    require(HMAC(EVP_sha256(), key.data(), static_cast<int>(key.size()),
        reinterpret_cast<const unsigned char*>(body.data()), body.size(), digest, nullptr) != nullptr);
    std::string expected;
    for (const auto byte : digest) {
        expected += HEX[byte >> 4];
        expected += HEX[byte & 15];
    }
    require(CRYPTO_memcmp(signature.data(), expected.data(), expected.size()) == 0);
}

bool validId(const std::string& id) {
    static const std::regex ID("[a-zA-Z0-9_-]{1,128}");
    return std::regex_match(id, ID);
}

bool validConversationPart(const std::string& id) {
    static const std::regex ID("[a-zA-Z0-9_.-]{1,128}");
    return std::regex_match(id, ID);
}

bool validText(const std::string& text) {
    return text.size() <= 8000 && !text.contains('\0') && text.find_first_not_of(" \t\r\n\v\f") != std::string::npos;
}

WebhookEvent decode(const Json& body) {
    using namespace std::chrono;
    const auto now = floor<seconds>(system_clock::now()).time_since_epoch().count();
    const auto& time = body.at("timestamp");
    require(body.size() == 8 && time.is_number_integer() && time >= now - 300 && time <= now + 300);
    WebhookEvent event;
    event.account = body.at("account").get<std::string>();
    event.crewmateId = body.at("crewmateId").get<std::string>();
    event.source = body.at("source").get<std::string>();
    event.eventId = body.at("eventId").get<std::string>();
    event.sender = body.at("sender").get<std::string>();
    event.text = body.at("text").get<std::string>();
    event.conversation = body.at("conversation").get<std::vector<std::string>>();
    require(validId(event.account) && validId(event.crewmateId) && validId(event.source) &&
        validId(event.eventId) && validId(event.sender) && validText(event.text));
    const auto& parts = event.conversation;
    require(!parts.empty() && parts.size() <= MAX_CONVERSATION_PARTS && std::ranges::all_of(parts, validConversationPart));
    return event;
}

// A scope fixes every component except the final conversation/thread ID. Substitutions
// are whole values, never string interpolation, JSON fragments or model-supplied keys.
std::shared_ptr<WebhookReplyGrant> replyGrant(const Json& reply, const std::vector<std::string>& parts,
        const std::string& policy) {
    auto grant = std::make_shared<WebhookReplyGrant>();
    grant->server = reply.at("server").get<std::string>();
    grant->identity = reply.at("identity").get<std::string>();
    grant->tool = reply.at("tool").get<std::string>();
    const auto scope = reply.at("scope").get<std::vector<std::string>>();
    grant->arguments = reply.at("arguments");
    require(reply.size() == 5 && !grant->server.empty() && hexDigest(grant->identity) && !grant->tool.empty() &&
        scope.size() < MAX_CONVERSATION_PARTS && std::ranges::all_of(scope, validConversationPart) && grant->arguments.is_object());
    if (scope.size() + 1 != parts.size() || !std::equal(scope.begin(), scope.end(), parts.begin())) return {};
    std::set<std::size_t> mapped;
    for (auto& [field, value] : grant->arguments.items()) {
        require(!field.empty() && value.is_string());
        const auto placeholder = value.get<std::string>();
        if (placeholder == "$text") {
            require(grant->textField.empty());
            grant->textField = field;
        } else if (placeholder.starts_with('$')) {
            require(placeholder.size() == 2 && placeholder[1] >= '0' && placeholder[1] <= '9');
            const auto index = static_cast<std::size_t>(placeholder[1] - '0');
            require(index < parts.size() && mapped.insert(index).second);
            value = parts[index];
        }
    }
    // Bind the final ID and its immediate parent destination, when present.
    require(!grant->textField.empty() && mapped.contains(parts.size() - 1) &&
        (scope.empty() || mapped.contains(scope.size() - 1)));
    grant->policyDigest = mcp::fingerprint(policy);
    return grant;
}
}

nlohmann::json WebhookEvent::context() const {
    return {{"source", source}, {"eventId", eventId}, {"conversation", conversation}, {"sender", sender}, {"text", text}};
}

WebhookEvent verifyWebhook(const Json& input) {
    try {
        static const std::regex UUID("[a-fA-F0-9]{8}(-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}");
        require(input.size() == 4 && input.at("type") == "crewmate.ingest" &&
            std::regex_match(input.at("requestId").get_ref<const std::string&>(), UUID));
        const auto bytes = readPolicy();
        const auto policy = parse(bytes);
        const auto& key = policy.at("key").get_ref<const std::string&>();
        const auto& body = input.at("body").get_ref<const std::string&>();
        authenticate(key, body, input.at("signature").get_ref<const std::string&>());
        auto event = decode(parse(body));
        require(policy.size() == 3 && policy.at("account") == event.account && policy.at("sources").is_array() &&
            !event.context().dump().contains(key));
        bool allowed = false;
        std::set<std::pair<std::string, std::string>> routes;
        for (const auto& source : policy.at("sources")) {
            const auto owner = source.at("crewmateId").get<std::string>();
            const auto name = source.at("source").get<std::string>();
            const auto senders = source.at("senders").get<std::vector<std::string>>();
            require(source.size() == (source.contains("reply") ? 4 : 3) && validId(owner) && validId(name) &&
                routes.emplace(owner, name).second && !senders.empty() && std::ranges::all_of(senders, validId));
            if (owner != event.crewmateId || name != event.source) continue;
            require(std::ranges::find(senders, event.sender) != senders.end());
            allowed = true;
            if (source.contains("reply")) event.replyGrant = replyGrant(source.at("reply"), event.conversation, bytes);
        }
        require(allowed);
        return event;
    } catch (const std::exception&) {
        // JSON diagnostics can contain signed payloads or credentials.
        throw std::invalid_argument("Webhook rejected");
    }
}

WebhookReply webhookReply(const WebhookEvent& event, std::shared_ptr<mcp::Connections> connections,
        const std::string& workspace) {
    const auto grant = event.replyGrant;
    if (!grant || !connections || grant->used.load()) return {};
    // Do not run prepare/connect or surface a generic MCP tool. Freeze the precise
    // definition here; Manager::call checks it and trust again under the operation lock.
    const auto manager = connections->forWorkspace(workspace);
    for (const auto& server : manager->list().servers) {
        if (server.server.name != grant->server || server.identity != grant->identity || !server.server.enabled ||
            server.state != mcp::ConnectionState::CONNECTED) continue;
        for (const auto& tool : server.tools) {
            if (tool.name != grant->tool) continue;
            return [grant, manager, tool](const std::string& text, const std::function<void()>& check) -> Json {
                if (grant->used.exchange(true)) throw std::runtime_error("Webhook reply already attempted");
                try {
                    require(validText(text));
                    auto arguments = grant->arguments;
                    arguments[grant->textField] = text;
                    const auto cancelled = [&] {
                        if (check) check();
                        // Includes time spent waiting behind another operation on the client.
                        require(mcp::fingerprint(readPolicy()) == grant->policyDigest);
                        return false;
                    };
                    const auto result = manager->call(grant->server, grant->identity, tool, arguments, cancelled);
                    require(result.is_object() && !result.value("isError", false) &&
                        ((result.contains("content") && result.at("content").is_array()) ||
                         (result.contains("structuredContent") && result.at("structuredContent").is_object())));
                    return {{"sent", true}};
                } catch (const core::Cancelled&) {
                    throw;
                } catch (const std::exception&) {
                    // A transport failure may occur after publication. Never retry or forward server data.
                    throw std::runtime_error("Webhook reply not confirmed; do not retry");
                }
            };
        }
    }
    return {};
}
