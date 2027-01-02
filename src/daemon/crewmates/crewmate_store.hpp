#ifndef SOS_CREWMATE_STORE_HPP
#define SOS_CREWMATE_STORE_HPP

#include "../session/session_database.hpp"
#include "webhook.hpp"
#include <cstdint>
#include <filesystem>
#include <nlohmann/json.hpp>
#include <optional>
#include <set>
#include <functional>
#include <string>
#include <unordered_set>
#include <utility>
#include <vector>

class FlowStore;

// Owned by the daemon's io_context thread. Only the caller supplies the launch workspace.
class CrewmateStore {
public:
    explicit CrewmateStore(std::filesystem::path sessionsDirectory);
    static bool exists(const std::filesystem::path& directory);
    // Select the current router explicitly when preparing a turn, even during a burst of triggers.
    nlohmann::json state(const std::string& workspace, FlowStore& flows, const std::string& routingId = {});
    std::string apply(const std::string& workspace, const nlohmann::json& request, FlowStore& flows);
    // Only a replacement returns the previous note, for the calling tool's Activity.
    std::optional<std::string> applyNote(const std::string& workspace, const nlohmann::json& request);
    void linkFlow(const std::string& workspace, const std::string& crewmateId, const std::string& flowId, FlowStore& flows);

    void requireActive(const std::string& workspace, const std::string& id);
    bool isActive(const std::string& id);
    bool isDeleted(const std::string& id);
    // Keep ownership discoverable until the registry has purged sessions and flows.
    std::vector<std::pair<std::string, std::string>> pendingDeletions();
    std::set<std::string> ownedSessions(const std::string& id);
    void finishDeletion(const std::string& id);

    std::string owner(const std::string& workspace, const std::string& sessionId);
    std::string kind(const std::string& sessionId);
    bool diveCompleted(const std::string& sessionId);
    bool followUpAllowed(const std::string& sessionId);
    std::string validationId(const std::string& sessionId);
    void setDiveRunning(const std::string& sessionId, bool running);
    std::string workspaceFor(const std::string& sessionId);
    std::unordered_set<std::string> diveSessionIds();
    void bind(const std::string& workspace, const std::string& crewmateId, const std::string& sessionId,
        const std::string& title, const std::string& source, const std::string& kind = "dive");
    void bindNavigation(const std::string& workspace, const std::string& diveId, const std::string& navigationSessionId);
    std::string navigationFor(const std::string& diveId);
    std::string discussionFor(const std::string& navigationSessionId);
    std::set<std::string> navigationSessionIds();
    void record(const std::string& workspace, const std::string& sessionId, const std::string& anchor, int revision,
        const std::string& decisionFor = {}, bool directHuman = false);
    void retract(const std::string& sessionId, const std::string& anchor);
    void exchange(const std::string& workspace, const std::string& fromSessionId, const std::string& toSessionId,
        const std::string& text);
    void renameDive(const std::string& sessionId, const std::string& title);
    void eraseDive(const std::string& sessionId);

    std::string log(const std::string& workspace, const std::string& crewmateId, const nlohmann::json& entry,
        const std::function<void(const std::string&)>& beforeCommit = {});
    std::string lastEvent(const std::string& contextId);
    std::string sessionRequest(const std::string& sessionId);
    nlohmann::json logbook(const std::string& workspace, const std::string& crewmateId, const std::string& before = {});

    std::string webhookStatus(const std::string& workspace, const WebhookEvent& event);
    std::string webhookDive(const std::string& workspace, const WebhookEvent& event);
    // Called inside log's beforeCommit so the receipt or routing decision commits with its Logbook entry.
    void claimWebhook(const std::string& workspace, const WebhookEvent& event, const std::string& routingId);
    void resolveWebhook(const std::string& workspace, const WebhookEvent& event, const std::string& routingId,
        const std::string& diveId);

    // Private to unfinished dives. These never change the Crewmate's configured listeners.
    nlohmann::json coordinateDive(const std::string& workspace, const std::string& observer,
        const nlohmann::json& args, std::int64_t nowMs);
    void observeDive(const std::string& source, const std::string& turnId, const std::string& finalText, std::int64_t nowMs);
    void expireDiveObservations(std::int64_t nowMs);
    // True if a registration or an undelivered event was removed.
    bool cancelDiveObservations(const std::string& observer);
    std::vector<std::string> pendingDiveObservers();
    nlohmann::json takeDiveEvents(const std::string& observer);

    std::optional<std::int64_t> nextDeadline();
    // Consume each elapsed interval once, even after downtime. Returns (workspace, listener ID).
    std::vector<std::pair<std::string, std::string>> due(std::int64_t nowMs);

private:
    SessionDatabase db;
};

#endif // SOS_CREWMATE_STORE_HPP
