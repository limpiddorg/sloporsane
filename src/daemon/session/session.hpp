#ifndef SOS_SESSION_HPP
#define SOS_SESSION_HPP

#include "session_state.hpp"
#include "compaction_service.hpp"
#include "session_history_service.hpp"
#include "session_journal.hpp"
#include "../snapshots/turn_files.hpp"
#include <agent-runtime/skills/skill_catalog.hpp>
#include <asio/awaitable.hpp>

class TurnSubsessions;

class Session {
public:
    static std::optional<Conversation> compactBeforeGeneration(const CompactionContext& context, Provider& provider,
        const SessionInfo& info, const std::string& id, const AgentEventHandler& emit, core::CancellationCheck cancelled);

    struct LoadedSkill {
        SkillInvocation invocation;
        std::string content;
        nlohmann::json metadata = nlohmann::json::object();
    };
    Session(SessionState state, std::filesystem::path directory, SessionAgentFactory factory = {});
    Session(SessionInfo info, std::filesystem::path directory, SessionAgentFactory factory,
        std::shared_ptr<SessionJournal> journal);

    const SessionInfo& getInfo() const;
    void setMemoryMode(MemoryMode mode);
    void updateLabels(const std::string& title, const std::vector<std::string>& tags, std::optional<bool> pinned);
    void setExecutionWorkspace(const std::filesystem::path& workspace);
    void setWorkspaceHandler(Agent::WorkspaceHandler handler);
    void setFlowTools(Agent::FlowHandler handler, ExecutionMode mode);
    // Consumed by the next Discussion turn only, never stored in SessionInfo or the journal.
    void setCrewmate(std::string context, Agent::CrewmateHandler handler, bool automated = false, std::string notes = {},
        bool coordinator = false, std::filesystem::path launchWorkspace = {}, bool completed = false,
        bool passiveObservation = false, bool coordinationRouting = false, std::set<std::string> disabledMcps = {});
    void setWebhook(bool routing, Agent::WebhookReply reply);
    void recordFlow(FlowChange change, const std::function<void()>& commit) {
        if (!turnFiles) throw std::logic_error("No active Discussion turn");
        turnFiles->recordFlow(std::move(change), commit);
    }
    bool isValidation() const { return journal->validationBoundary(getInfo().id).has_value(); }
    std::string validationDiscussion() const { return journal->validationDiscussion(getInfo().id); }
    asio::awaitable<void> switchWorkspace(const std::filesystem::path& workspace, const std::filesystem::path& root,
        bool replacingSource = false, std::string creationIdentity = {}, std::function<void()> saveDefault = {});
    void recordOpen(const std::string& terminalSessionId, std::uint64_t openedAt = 0, bool working = false);
    void recordWorkEnded();
    void recordUnseenCompletion();
    std::vector<Message> getMessages() const;
    std::vector<Message> getHistory() const;
    std::size_t messageCount() const;
    std::string lastUserMessage() const;
    bool objectivePlanReady() const;
    bool implementationPlanReady() const;
    std::optional<Message> latestImplementationPlan(bool requireReady = true) const;
    std::optional<Message> latestObjectivePlan() const;
    std::vector<Message> objectivePlans() const;
    struct ObjectivePlanTurn {
        std::string messageId, objectiveId;
        bool updated = false;
    };
    std::vector<ObjectivePlanTurn> objectivePlanTurns() const;
    void linkImplementation(const std::string& id);
    void freezeImplementation();
    void returnToDiscussion();
    bool agentReady() const;
    const Agent* discussionAgent() const { return state.discussionAgent.get(); }
    std::shared_ptr<Agent> liveSubsession(const std::string& turn, const std::string& id) const;
    asio::awaitable<bool> prepareAgent(core::CancellationCheck cancelled);
    SessionHistoryService& history();
    nlohmann::json subsessionSummary(const std::string& message, bool continuation = false) const;
    SessionJournal::SubsessionHistory subsessionHistory(const std::string& turn, const std::string& id, std::size_t offset) const;
    bool lastHistoryIsRecap() const;
    bool hasStoredImages() const;
    bool hasActiveImages() const;
    std::vector<Message> btwSnapshot() const;
    std::shared_ptr<SessionJournal> btwStore() const { return journal; }
    const std::filesystem::path& storageDirectory() const { return directory; }
    Conversation activeConversation();
    std::vector<Message> reviewSnapshot(std::optional<std::size_t> end = {}) const;
    std::string incorporateAcceptedReview(const std::string& branchId, const std::string& request);
    TurnSnapshot completedSnapshot() const;
    std::optional<TurnSnapshot> latestSnapshot() const { return journal->navigationTurn(false); }
    const std::optional<ImplementationCompletion>& implementationCompletion() const { return completedImplementation; }
    void inspectImplementationChanges(std::function<nlohmann::json()> inspect) { implementationInspector = std::move(inspect); }
    void captureImplementationProgress(std::function<std::int64_t(const nlohmann::json&, const TurnSnapshot&)> capture,
        std::function<void(bool)> mutationGuard = {}) {
        implementationProgress = std::move(capture);
        implementationMutationGuard = std::move(mutationGuard);
    }
    void applyCompaction(CompactionResult result);
    void saveRecap(const Message& recap);
    std::string navigationAnswer(std::optional<Message>& objective) const;
    Message saveNavigationResult(const std::string& text, std::optional<Message> objective);
    void setEventHandler(AgentEventHandler handler);
    void setSubsessionDepth(std::uint64_t depth) { subsessionDepth = depth; }
    struct SentTurn { std::int64_t id; std::string userId; };
    SentTurn sendMessage(const std::string& text, ExecutionMode mode,
        std::chrono::steady_clock::time_point startedAt = std::chrono::steady_clock::now(), std::vector<Image> images = {},
        std::vector<LoadedSkill> loadedSkills = {}, bool saneRequest = false, bool implementationRequest = false,
        ImplementationPhase phase = ImplementationPhase::PLANNING, const std::string& recoveryEpoch = {},
        std::chrono::steady_clock::time_point graceUntil = {}, std::string flowPrompt = {},
        nlohmann::json switchConditions = nullptr, const std::string& diveDecision = {}, const std::string& diveEventId = {});
    bool receivedDiveEvent(const std::string& eventId) const;
    void setPendingInput(const std::string& text = {}, const std::vector<Image>& images = {},
        const std::vector<LoadedSkill>& skills = {}, bool enabled = true);
    void enablePendingInput();
    void acknowledgeInput();
    bool cancelDuringGrace();
    asio::awaitable<void> retract(std::int64_t turn, SessionInfo previous);
    void continueTurn();
    void setWaitingForInput(bool waiting);
    bool isExecuting() const;
    const std::string& getExecutionReasoning() const;
    GenerationMetadata executionGeneration() const;
    void cancel(bool restarting = false);
    void setReasoningEffort(const std::string& effort);
    void applySelection(const ProviderSelection& selection, std::unique_ptr<Provider> replacement = {});
    void setPermissionHandler(ToolPermissionHandler handler, const std::filesystem::path& root);
    void setBashPromptHandler(BashPromptHandler handler);
    void setQuestionHandler(std::function<std::string(const std::string&, const std::vector<std::string>&,
        const std::function<void()>&)> handler);
    // Called by the Asio event consumer, never by the agent's worker.
    std::optional<Message> record(const AgentEvent& event);
    void save(bool publish = true);
    void setAutoPlan(std::string pace, std::string error = {});
    void setManualApproval(const std::string& refusedMessageId, bool approved);
    nlohmann::json manualApprovalStates() const;
    std::vector<nlohmann::json> manualActions() const;
    asio::awaitable<void> finishExecution();
    asio::awaitable<void> prepareTurn(ExecutionMode mode, ImplementationPhase phase = ImplementationPhase::PLANNING);
    asio::awaitable<Message> navigate(bool redo);
    struct Navigation { Message draft; std::string warning; };
    asio::awaitable<Navigation> navigate(bool redo, const std::string& anchor, TurnFiles::NavigateFlows navigateFlows = {});
    bool canRedo() const;

private:
    std::string configureTurnTools(ExecutionMode mode, ImplementationPhase phase);
    void runAgent(std::chrono::steady_clock::time_point startedAt, const std::string& userId,
        std::chrono::steady_clock::time_point graceUntil = {}, bool flowTurn = false, nlohmann::json switchConditions = nullptr,
        std::optional<Agent::Crewmate> crewmate = {});
    // The worker claims a revision exactly once. Until its event reaches the
    // session mailbox, neither recall nor replacement may succeed.
    struct DiscussionInput {
        std::mutex mutex;
        std::vector<Message> messages;
        bool enabled = false;
        bool claimed = false;
    };
    std::shared_ptr<DiscussionInput> input;
    void captureSubmittedPlans(const std::vector<Message>& messages);
    void appendFinalizedPlans();
    void appendSkillCalls(const std::string& userId, const std::vector<LoadedSkill>& skills);
    void announceMode(ExecutionMode mode);
    void announceManualApprovals();
    void prepareApprovedReplay();
    std::vector<nlohmann::json> replayApprovals() const;
    std::unique_ptr<Agent> buildAgent(core::CancellationCheck cancelled) const;
    Conversation loadConversation(core::CancellationCheck cancelled, std::optional<std::size_t> end = {}) const;
    void installAgent(std::unique_ptr<Agent> agent);
    void ensureAgent();
    void prepareAutomaticCompaction();
    void saveCompaction(Message summary);
    void publishInfo() const;
    SessionState state;
    std::shared_ptr<std::atomic<MemoryMode>> memoryAccess = std::make_shared<std::atomic<MemoryMode>>(state.info.memoryMode);
    std::optional<Agent::Crewmate> pendingCrewmate;
    std::shared_ptr<TurnSubsessions> subsessions;
    std::uint64_t subsessionDepth = 1;
    std::filesystem::path directory;
    std::shared_ptr<SessionJournal> journal;
    SessionAgentFactory factory;
    std::optional<std::uint64_t> contextLimit;
    ToolPermissionHandler permissionHandler;
    Agent::WorkspaceHandler workspaceHandler;
    std::function<std::string(const std::string&, const std::vector<std::string>&,
        const std::function<void()>&)> questionHandler;
    BashPromptHandler bashPromptHandler;
    std::filesystem::path permissionRoot;
    SessionHistoryService displayHistory;
    std::vector<Message> pending;
    AgentEventHandler eventHandler;
    std::shared_future<void> execution;
    bool executing = false;
    bool restarting = false;
    std::chrono::steady_clock::time_point executionStartedAt;
    std::string executionReasoning;
    std::optional<ProviderSelection> pendingSelection;
    std::unique_ptr<Provider> pendingProvider;
    std::shared_ptr<TurnFiles> turnFiles;
    std::optional<TurnSnapshot> preparedTurn;
    bool saneTurn = false;
    bool implementationTurn = false;
    bool constructionTurn = false;
    std::optional<ImplementationCompletion> completedImplementation;
    std::function<nlohmann::json()> implementationInspector;
    std::function<std::int64_t(const nlohmann::json&, const TurnSnapshot&)> implementationProgress;
    std::function<void(bool)> implementationMutationGuard;
    std::optional<ImplementationPlan> submittedImplementationPlan;
    std::optional<Message> finalizedImplementationPlan;
};

#endif // SOS_SESSION_HPP
