#ifndef SOS_FLOW_STORE_HPP
#define SOS_FLOW_STORE_HPP

#include "../memory/memory_mode.hpp"
#include "../permissions/execution_mode.hpp"
#include "../providers/provider_selection.hpp"
#include <cstddef>
#include <cstdint>
#include <filesystem>
#include <functional>
#include <map>
#include <set>
#include <memory>
#include <nlohmann/json.hpp>
#include <optional>
#include <string>
#include <unordered_map>
#include <unordered_set>
#include <vector>

class SessionRegistry;

struct FlowRetention {
    std::int64_t amount = 30;
    std::string unit = "days";
    bool automatic = false;
    bool operator==(const FlowRetention&) const = default;
    std::int64_t cutoff(std::int64_t now) const;
};

struct FlowChange;
enum class FlowSelectionSource { TASK, AGENT_MODEL, AGENT_MODEL_AND_REASONING };
struct FlowDelivery { bool push = false, inbox = false; };

struct FlowSubmission {
    std::string taskId, flowName, inputName;
    std::size_t taskNumber;
};

struct FlowLaunch {
    std::string runId, flowId, taskId, agentId, agentName, workspace;
    std::string instructions, request, prompt;
    ExecutionMode mode;
    ProviderSelection selection;
    std::size_t runNumber;
    FlowSelectionSource selectionSource;
    // Bind a fresh validation journal with this source's settings; do not start a turn.
    std::optional<std::string> validationSource;
    nlohmann::json switchConditions;
    std::optional<MemoryMode> memoryMode;
};

// One owner on the daemon's io_context thread. The caller supplies the authorized workspace.
class FlowStore {
public:
    using Clock = std::function<std::int64_t()>; // Unix milliseconds, including time spent offline.
    using CrewmateDeleted = std::function<bool(const std::string&)>;
    // Only Discussion tool writes participate in the sender's undo journal.
    using Journal = std::function<void(FlowChange, const std::function<void()>& commit)>;
    explicit FlowStore(std::filesystem::path sessionsDirectory, Clock clock = {}, CrewmateDeleted crewmateDeleted = {});
    ~FlowStore();
    nlohmann::json list(const std::string& workspace) const;
    nlohmann::json catalog(const std::string& workspace) const;
    std::string crewmateId(const std::string& workspace, const std::string& flowId) const;
    std::string sessionCrewmateId(const std::string& sessionId) const;
    bool hasActiveCrewmateRuns(const std::string& crewmateId) const;
    std::set<std::string> crewmateSessions(const std::string& id) const;
    // The registry removes the journals first, while their ownership is still discoverable.
    void purgeCrewmate(const std::string& id);
    nlohmann::json definition(const std::string& workspace, const std::string& flowId) const;
    void edit(const std::string& workspace, const std::string& flowId,
        const std::string& etag, const nlohmann::json& patch, const Journal& journal = {});
    nlohmann::json jobs(const std::string& workspace, const std::string& flowId,
        const std::string& taskId = {}, std::size_t offset = 0, std::size_t limit = 20) const;
    nlohmann::json job(const std::string& workspace, const std::string& flowId,
        const std::string& runId, const std::string& taskId = {}) const;
    bool ownsSession(const std::string& sessionId) const;
    std::string exportBlueprint(const std::string& workspace, const std::string& flowId) const;
    std::string importBlueprint(const std::string& workspace, const std::string& blueprint);
    // Only the daemon can assign an owner, and only at creation. Editor data is portable.
    std::string save(const std::string& workspace, const nlohmann::json& flow,
        const Journal& journal = {}, std::string crewmateId = {});
    std::string submit(const std::string& workspace, const std::string& flowId,
        const std::string& request, const ProviderSelection& selection = {}, const std::string& inputId = {}) {
        return submitWithReceipt(workspace, flowId, request, selection, inputId).taskId;
    }
    FlowSubmission submitWithReceipt(const std::string& workspace, const std::string& flowId,
        const std::string& request, const ProviderSelection& selection, const std::string& inputId,
        const std::string& diveId = {});
    // The daemon supplies the origin at submission, never the editor or model.
    struct DiveEvent { std::string id, workspace, crewmateId, diveId, prompt; };
    std::vector<DiveEvent> diveEvents() const;
    void acknowledgeDiveEvent(const std::string& id);
    bool hasDiveWork(const std::string& diveId) const;
    std::set<std::string> pendingReviews(const std::string& workspace, const std::string& diveId) const;
    // Only the daemon's dive validation path may bind a validation or relay its decision.
    std::string resolveCheck(const std::string& workspace, const std::string& diveId, const std::string& runId,
        const std::string& action, const std::string& instructions = {});
    std::string validationRun(const std::string& diveId, const std::string& validationId) const;
    std::optional<std::int64_t> nextDeadline() const;
    void expireTimers();
    std::vector<FlowLaunch> readyTriggeredJobs(const std::string& workspace = {}, const std::string& flowId = {}) const;
    void trigger(const std::string& workspace, const std::string& flowId, const std::string& agentId,
        const std::vector<std::string>& runIds, const std::function<void(const std::string&)>& requireAuth = {});
    void read(const std::string& workspace, const std::string& runId, const std::string& status = {});
    void deleteRun(const std::string& workspace, const std::string& runId);
    void saveRetention(const FlowRetention& policy);
    void initializeRetention(SessionRegistry& registry);
    void noteActivity(const std::string& id, std::int64_t timestamp);
    std::size_t purge(SessionRegistry& registry, const FlowRetention& threshold);
    void beforeLaunch(SessionRegistry& registry);
    void deleteFlow(const std::string& workspace, const std::string& flowId, const Journal& journal = {});
    void navigate(const std::string& workspace, const std::vector<FlowChange>& changes, bool redo, bool resume);

    // Persist the session binding before starting any tools. Only queued runs are dispatchable.
    std::vector<FlowLaunch> ready(const std::string& workspace) const;
    // Return both channels selected at commit, before later reads or preference changes.
    FlowDelivery start(const std::string& runId, const std::string& sessionId);
    struct ResumeSettings { ExecutionMode mode; ProviderSelection selection; FlowSelectionSource selectionSource; };
    enum class FollowUp { RESUME, VALIDATION_CHAT };
    ResumeSettings resumeSettings(const std::string& workspace, const std::string& runId, const std::string& sessionId,
        FollowUp kind = FollowUp::RESUME, const std::string& switchActivation = {}) const;
    FlowDelivery resume(const std::string& workspace, const std::string& runId, const std::string& sessionId,
        FollowUp kind = FollowUp::RESUME);
    struct SwitchTurn { std::string activation; nlohmann::json conditions; };
    SwitchTurn reevaluateSwitch(const std::string& workspace, const std::string& runId, const std::string& sessionId,
        const std::string& previousActivation, const std::string& message);
    void discardSwitchTurn(const std::string& activation);
    void requireWaitingValidation(const std::string& workspace, const std::string& runId, const std::string& sessionId) const;
    void decide(const std::string& workspace, const std::string& runId, const std::string& sessionId,
        bool approved, const std::string& discussion, const std::string& decisionText = {});
    void setAnchor(const std::string& runId, const std::string& userId);
    // nullopt denotes an execution error, not a negative verdict from the agent.
    FlowDelivery finish(const std::string& runId, std::optional<bool> success, const std::string& output,
        const std::string& resultWorkspace = {});
    void finishSwitch(const std::string& runId, const nlohmann::json& results);
    void cancelSwitch(const std::string& runId);

private:
    friend class OneOffFlow;
    FlowStore(); // Private, memory-only store for a single Discussion graph.
    struct State;
    void commit(State&& next);
    std::filesystem::path path;
    Clock now;
    std::unique_ptr<State> state;
    std::map<std::string, std::int64_t> activity;
    std::set<std::pair<std::int64_t, std::string>> oldest;
    std::string retentionError;
    bool cleanupPending = false;
    void recoverCleanup();
    const std::unordered_map<std::string, std::string>& ownedSessions() const;
    std::unordered_set<std::string> neededSessions() const;
    void forgetSessions(const std::vector<std::string>& ids);
};

class OneOffFlow {
public:
    explicit OneOffFlow(const nlohmann::json& args);
    std::vector<FlowLaunch> ready() const;
    void start(const std::string& agentId, const std::string& jobId);
    // Only a negative verdict is resumable. Technical errors are terminal.
    void finish(const std::string& agentId, std::optional<bool> success, const std::string& output);
    void resume(const std::string& agentId);

private:
    FlowStore store;
};

#endif // SOS_FLOW_STORE_HPP
