#ifndef SOS_INTEGRATION_HPP
#define SOS_INTEGRATION_HPP

#include "../session/session_registry.hpp"
#include "../flows/flow_store.hpp"
#include "../walkthrough/walkthrough.hpp"
#include "../memory/memory_store.hpp"
#include "../session/session_title.hpp"
#include "../transport/connection_socket.hpp"
#include "integration_peer.hpp"
#include "../transport/async_queue.hpp"
#include "../config.hpp"
#include "../permissions/permission_manager.hpp"
#include "../providers/provider_connection.hpp"
#include "../mcp/management.hpp"
#include "../mcp/oauth.hpp"
#include "question_state.hpp"
#include "reply_push.hpp"
#include "../session/implementation_run.hpp"
#include <asio/io_context.hpp>
#include <asio/steady_timer.hpp>
#include <variant>
#include <functional>
#include <future>
#include <map>
#include <set>
class Desktop;
struct WebhookEvent;
// Shared by the originating turn, its routers and their automated assignments.
// Only the daemon owner thread mutates this budget, never the model or a client.
struct CoordinationChain {
    std::set<std::string> needs;
    std::set<std::pair<std::string, std::string>> assignments;
    static std::string normalized(const std::string& text);
};
struct IntegrationRequest {
    std::string type;
    std::string requestId;
    std::string sessionId;
    std::optional<std::string> expectedSessionId;
    std::string crewmateId;
    bool crewmateSession = false;
    std::string validationId, diveDecision;
    nlohmann::json crewmateCommand;
    bool legacyCrewmateProtocol = false;
    std::string messageId, imageId;
    std::string direction = "latest";
    std::string anchor;
    std::string groupId;
    std::size_t activityIndex = 0;
    bool clean = false;
    std::string pingId;
    std::string text;
    std::string previousQueueId;
    std::string afterRequestId;
    std::string replyWatchId;
    std::string steeringToken;
    std::optional<ReplyPush> replyPush;
    std::optional<FlowPush> flowPush;
    std::string flowPushReference;
    bool interpretCommands = true;
    bool retractable = false;
    bool saneRequest = false;
    bool implementationRequest = false;
    std::string implementationPace;
    std::string repositoryTree, repositoryPath;
    std::uint64_t fileOffset = 0;
    std::string desktopAction, desktopId, desktopImage, afterFrame;
    std::size_t subsessionOffset = 0;
    std::optional<bool> subsessionsEnabled;
    std::optional<std::uint64_t> maxSubsessionDepth;
    std::optional<std::size_t> reviewHunk;
    std::string reviewPath;
    std::size_t stepIndex = 0, substepIndex = 0;
    std::uint64_t revision = 0;
    bool revisionProvided = false;
    bool historyAll = false;
    bool implementationSummaries = false;
    bool watchSessions = false;
    std::vector<std::string> tags;
    bool pinned = false;
    bool pinIfUnset = false;
    bool stopRunning = false;
    bool ephemeral = false;
    std::string knownCatalogVersion;
    std::string integrationKind = "unknown";
    std::uint64_t detailGeneration = 0;
    std::int64_t detailBoundary = 0;
    bool chunkedDiff = false;
    std::string diffField;
    std::size_t diffOffset = 0;
    std::string questionId;
    std::optional<std::size_t> questionChoice;
    std::optional<BashPromptValues> bashPromptValues;
    std::vector<SkillInvocation> skills;
    std::string branchId;
    std::string objectiveId;
    std::string worktreeName, worktreePath, worktreeCleanup;
    bool setWorkspaceDefault = false;
    std::vector<std::string> worktreePaths;
    std::string confirmation;
    bool acceptLoss = false;
    bool deleteSessions = false;
    bool progressiveSizes = false;
    std::string sizeScan;
    walkthrough::Request walkthrough;
    std::string explanationTurn;
    std::string flowId, flowRunId, flowAgentId, flowReadStatus, switchActivation;
    bool validationChat = false, flowApproved = false, inboxDecision = false;
    std::vector<std::string> flowRunIds;
    nlohmann::json flowDefinition;
    std::optional<FlowRetention> flowRetention;
    std::vector<Image> images;
    bool hasImages = false;
    std::string workspace;
    std::string terminalSessionId;
    std::string model = daemon_config::DEFAULT_MODEL;
    std::string reasoningProvider;
    std::optional<std::string> reasoning;
    std::string memoryMode;
    MemoryEntry memory;
    std::optional<ExecutionMode> mode;
    std::optional<ExecutionMode> messageMode;
    std::string permissionId;
    PermissionMode permissionMode = PermissionMode::ASK;
    std::string permissionKey;
    std::optional<int> permissionConfidence;
    std::optional<PermissionVerifierConfig> permissionModel;
    std::string refusedMessageId;
    bool manuallyApproved = false;
    PermissionDecision decision = PermissionDecision::NO;
    bool cancelApplied = false; // Internal; never read from client JSON.
    bool blockedBySummary = false;
    std::optional<ProviderRequest> providerRequest;
    std::optional<mcp::ManagementRequest> mcpRequest;
    bool invalidMcp = false; // Internal parse failure, never read from the wire.
    std::size_t remoteQueueCharge = 0;
    std::weak_ptr<IntegrationPeer> remoteSource;
    std::filesystem::path queuedRoot; // Captured by the daemon, never from client JSON.
    std::filesystem::path queuedLaunchWorkspace;
    bool queuedByTurnSender = false; // Captured at submission, not inferred from a later viewer.
    std::optional<std::string> navigationUserRequest; // Permission verifier only. Never parsed from client JSON.
    bool automatedDive = false; // Internal routing only, never parsed from the wire.
    std::shared_ptr<CoordinationChain> coordination;
    std::shared_ptr<const WebhookEvent> webhook; // Verified by the daemon, never from a model assignment.
    bool passiveObservation = false;
    std::string diveEventId; // Internal delivery key from the flow store, never from clients.
    bool preparedAtIngress = false;
};
void from_json(const nlohmann::json& json, IntegrationRequest& request);

// One serial execution context per session family. Peers share its worker and mailbox.
class Integration : public std::enable_shared_from_this<Integration> {
public:
    using BtwProviderFactory = std::function<std::unique_ptr<Provider>(const ProviderSelection&)>;
    using ReasoningEffortsLoader = std::function<std::vector<std::string>(const std::string& model)>;
    Integration(asio::io_context& io, ConnectionSocket connection, SessionRegistry& registry,
        SessionTitleGenerator titleGenerator = {}, ReasoningEffortsLoader reasoningEffortsLoader = {},
        IntegrationHealthSettings health = {}, std::shared_ptr<ProviderConnections> providers = {},
        CompactionService::ProviderFactory summaryProvider = {}, BtwProviderFactory btwProvider = {},
        std::shared_ptr<mcp::Connections> mcps = {});
    Integration(asio::io_context& io, std::unique_ptr<MessageChannel> connection, SessionRegistry& registry,
        SessionTitleGenerator titleGenerator, ReasoningEffortsLoader reasoningEffortsLoader = {},
        IntegrationHealthSettings health = {}, std::shared_ptr<ProviderConnections> providers = {},
        CompactionService::ProviderFactory summaryProvider = {}, BtwProviderFactory btwProvider = {},
        std::shared_ptr<mcp::Connections> mcps = {}, std::filesystem::path remoteWorkspace = {},
        std::function<void(ReplyPush)> notifyReply = ReplyPush::schedule);
    asio::awaitable<void> run(std::optional<SessionRegistry::InterruptedTurn> recovery = {});
    ~Integration();
    void close(bool restarting = false);
    bool ownsFamily(const std::string& family) const;
    std::string workingSessionFamily() const;
    std::string waitingFor() const;
    void notifySessionsChanged(bool catalogChanged);
    void dispatchTriggeredJobs();
    void dispatchDueCrewmates();

private:
    struct Disconnected {};
    struct SessionsChanged {};
    struct WorkspaceChanged { bool reset; };
    struct WorktreeReply { std::weak_ptr<IntegrationPeer> source; nlohmann::json reply; };
    struct DesktopFrame {
        std::weak_ptr<IntegrationPeer> source;
        std::string requestId, sessionId, anchor, groupId, desktopId;
        nlohmann::json image;
    };
    struct Reattach { std::weak_ptr<IntegrationPeer> source; IntegrationRequest request; bool live; };
    struct Ping { std::weak_ptr<IntegrationPeer> source; };
    struct CodexQuotaReady {};
    struct McpRestored { std::vector<std::string> errors; bool hasServers = false; };
    struct BtwRun {
        std::shared_ptr<Session> owner;
        BtwConversation branch;
        std::unique_ptr<Agent> agent;
        std::size_t reviewStep = 0;
        std::uint64_t reviewRevision = 0;
        std::optional<ImplementationRevisionProposal> reworkProposal;
        std::shared_future<void> execution;
        std::filesystem::path reviewDirectory;
        ~BtwRun() { if (!reviewDirectory.empty()) { std::error_code error; std::filesystem::remove_all(reviewDirectory, error); } }
    };
    struct BtwEvent { std::shared_ptr<BtwRun> run; AgentEvent event; };
    struct AgentUpdate { AgentEvent event; bool journaled; };
    struct ImplementationNext {};
    struct WorkspaceRequest {
        nlohmann::json arguments;
        std::shared_ptr<std::promise<nlohmann::json>> result;
        std::filesystem::path defaultKey;
    };
    struct NavigationMission { IntegrationRequest request; ProviderSelection selection; };
    struct NavigationResult {
        std::string destinationId, text;
        std::optional<Message> objective;
    };
    using Event = std::variant<IntegrationRequest, AgentUpdate, PermissionEvent, QuestionEvent, BtwEvent, Disconnected, SessionsChanged, WorkspaceChanged, Ping, CodexQuotaReady, McpRestored, ImplementationNext, WorkspaceRequest, Reattach, WorktreeReply, DesktopFrame, NavigationMission, NavigationResult>;
    bool dispatching = false;
    asio::awaitable<nlohmann::json> workspaceBrowser(const IntegrationRequest& request);
    void readWorktrees(const IntegrationRequest& request);
    nlohmann::json deletedSession(const IntegrationRequest& request, const SessionInfo& deleted);
    asio::awaitable<nlohmann::json> listWorktrees(std::filesystem::path source);
    asio::awaitable<nlohmann::json> manageDeletion(IntegrationRequest request, std::shared_ptr<IntegrationPeer> sender);
    asio::awaitable<nlohmann::json> removeWorktrees(std::filesystem::path primary, nlohmann::json targets);
    asio::awaitable<void> collectImpact(nlohmann::json& plan, const std::vector<std::string>& paths) const;
    asio::awaitable<nlohmann::json> handleWorkspace(const WorkspaceRequest& request);
    asio::awaitable<void> recoverMissingWorktree();
    asio::awaitable<nlohmann::json> workspaceFile(const IntegrationRequest& request);
    asio::awaitable<nlohmann::json> desktopRequest(const IntegrationRequest& request);
    std::shared_ptr<Desktop> liveDesktop(const DesktopFrame& target) const;
    asio::awaitable<void> sendDesktopFrame(DesktopFrame& frame);
    asio::awaitable<nlohmann::json> autoPlan(const IntegrationRequest& request);
    asio::awaitable<void> finishAutoPlan(const AgentEvent& event);
    void acceptImplementationPlan(const std::string& pace);
    asio::awaitable<void> annotateWorktrees(nlohmann::json& entries, const std::filesystem::path& current) const;
    asio::awaitable<nlohmann::json> deleteWorktree(const std::filesystem::path& source, const std::filesystem::path& target);
    std::filesystem::path pendingWorkspace;
    std::filesystem::path idleWorkspace;
    std::filesystem::path currentWorkspace() const;
    std::filesystem::path newConversationWorkspace() const;
    MemoryMode currentMemoryMode() const;
    MemoryMode draftMemoryMode = MemoryMode::OFF;
    asio::awaitable<nlohmann::json> handleMemory(const IntegrationRequest& request);
    std::shared_ptr<QuestionState> questions = std::make_shared<QuestionState>();
    std::map<std::string, std::shared_ptr<BtwRun>> btwRuns;
    std::uint64_t btwTransfer = 0;
    BtwProviderFactory btwProvider;
    asio::awaitable<nlohmann::json> handleBtw(const IntegrationRequest& request);
    std::shared_ptr<BtwRun> startBtw(const IntegrationRequest& request);
    asio::awaitable<nlohmann::json> recordBtwEvent(const BtwEvent& event);
    asio::awaitable<void> acceptImplementationRevision(const IntegrationRequest& request);
    asio::awaitable<void> seedImplementationRevision();
    asio::awaitable<void> sendBtw(const BtwConversation& branch, const std::string& sessionId, bool live = true);
    static asio::awaitable<void> readRequests(std::shared_ptr<IntegrationPeer> source);
    asio::awaitable<nlohmann::json> handle(const IntegrationRequest& request);
    void subscribe(bool journalStart = false);
    void startReader();
    void disconnectPeer(std::shared_ptr<IntegrationPeer> source);
    void releasePeer(const std::shared_ptr<IntegrationPeer>& source);
    void selectSender(const IntegrationRequest& request);
    void cancelClientOperations();
    void prepareRequest(IntegrationRequest& request);
    std::optional<IntegrationRequest> queuedMessage;
    struct Retraction {
        std::weak_ptr<IntegrationPeer> sender;
        std::chrono::steady_clock::time_point deadline;
        SessionInfo previous;
        Session::SentTurn turn;
    };
    std::optional<Retraction> retraction;
    bool retracting = false;
    asio::awaitable<nlohmann::json> retractMessage(const IntegrationRequest& request);
    std::function<void(ReplyPush)> notifyReply;
    ReplyWatch replyWatch;
    // This turn's sender may reconnect without becoming the permission owner.
    struct SteeringResume {
        std::string token;
        std::weak_ptr<IntegrationPeer> sender;
    } steeringResume;
    bool isTurnSender() const;
    std::string turnRequestId;
    bool turnCompleted = false;
    asio::awaitable<void> finishQueuedMessage(nlohmann::json& reply, bool success);
    bool pingPending() const { return peer && peer->pingDue(); }
    nlohmann::json runtimeInfo(const std::shared_ptr<IntegrationPeer>& destination = {}, std::string_view type = {});
    std::optional<int> codexRemaining(const ProviderSelection& selection, bool afterTurn = false);
    bool waitingForQuota = false;
    nlohmann::json queuedSnapshot() const;
    mutable nlohmann::json skillInfo = {{"skills", nlohmann::json::array()}, {"skill_errors", nlohmann::json::array()}};
    asio::awaitable<nlohmann::json> dispatch(Event& event);
    asio::awaitable<nlohmann::json> handleRequest(const IntegrationRequest& request);
    asio::awaitable<nlohmann::json> recordAgentEvent(const AgentUpdate& update);
    asio::awaitable<void> sendReply(nlohmann::json reply);
    asio::awaitable<void> sendTo(std::shared_ptr<IntegrationPeer> destination, nlohmann::json reply);
    asio::awaitable<nlohmann::json> handleProvider(const IntegrationRequest& request);
    asio::awaitable<nlohmann::json> handleMcp(const IntegrationRequest& request);
    asio::awaitable<void> reportMcpRestoration(std::shared_future<void> restoration, std::filesystem::path workspace);
    void restoreWorkspaceMcps(const std::filesystem::path& workspace);
    asio::awaitable<nlohmann::json> startMcpOAuth(const IntegrationRequest& request);
    asio::awaitable<nlohmann::json> pollMcpOAuth(const IntegrationRequest& request);
    asio::awaitable<nlohmann::json> cancelMcpOAuth(const IntegrationRequest& request);
    std::shared_ptr<mcp::Connections> mcps;
    std::shared_ptr<std::atomic<bool>> mcpCancellation;
    bool mcpRestoring = false;
    std::unique_ptr<mcp::OAuthFlow> mcpOAuth;
    std::string mcpOAuthName, mcpOAuthIdentity;
    nlohmann::json handlePermissions(const IntegrationRequest& request);
    asio::awaitable<nlohmann::json> selectPermissions(const IntegrationRequest& request);
    nlohmann::json newSession(const IntegrationRequest& request, std::filesystem::path workspace);
    asio::awaitable<nlohmann::json> attachSession(const IntegrationRequest& request);
    asio::awaitable<void> prepareAttachment(const std::string& sessionId, bool remote, core::CancellationCheck cancelled);
    asio::awaitable<void> recoverTurn(const SessionRegistry::InterruptedTurn& turn);
    void handoffPeer(Integration& target, std::shared_ptr<SessionRegistry::Attachment> lease,
        const IntegrationRequest& request, bool live);
    asio::awaitable<void> sendAttachedHistory(const IntegrationRequest& request, bool live);
    asio::awaitable<void> restorePeer(const Reattach& request);
    asio::awaitable<nlohmann::json> switchImplementation(const IntegrationRequest& request);
    asio::awaitable<nlohmann::json> handleImplementation(const IntegrationRequest& request);
    asio::awaitable<void> prepareImplementationCheckout();
    asio::awaitable<void> importImplementationStep(std::size_t step, const TurnSnapshot& boundary);
    std::filesystem::path configurationRoot(const std::shared_ptr<IntegrationPeer>& source) const;
    std::filesystem::path executionPermissionRoot(const std::shared_ptr<IntegrationPeer>& source = {}) const;
    asio::awaitable<nlohmann::json> startImplementationStep(bool recovering = false);
    void configureImplementationEvidence(const ImplementationRun& run);
    asio::awaitable<void> finishImplementationStep(const AgentEvent& event);
    ImplementationRun& ensureImplementationRun();
    std::unique_ptr<ImplementationRun> implementationRun;
    std::string runSessionId;
    bool implementationExecuting = false, implementationStopping = false;
    std::shared_ptr<std::atomic<bool>> checkoutCancellation;
    std::shared_ptr<Session> discussion;
    std::shared_ptr<Session> implementation;
    bool viewingArchive = false;
    bool implementationSummaries() const { return peer && peer->implementationSummaries; }
    asio::awaitable<void> sendHistory(const IntegrationRequest& request, const std::optional<Message>& draft = {},
        std::shared_ptr<Session> source = {}, nlohmann::json live = nullptr, const std::string& navigationWarning = {});
    asio::awaitable<nlohmann::json> navigateSession(const IntegrationRequest& request);
    asio::awaitable<nlohmann::json> forkSession(const IntegrationRequest& request);
    std::optional<std::size_t> historyEnd(const std::string& sessionId) const;
    asio::awaitable<nlohmann::json> messageImage(const IntegrationRequest& request);
    asio::awaitable<void> sendHistoryFrame(nlohmann::json frame, std::shared_ptr<IntegrationPeer> destination = {});
    asio::awaitable<nlohmann::json> nextReasoningEffort(const IntegrationRequest& request);
    asio::awaitable<nlohmann::json> listReasoningLevels(const IntegrationRequest& request);
    nlohmann::json setReasoningLevel(const IntegrationRequest& request);
    std::optional<std::vector<std::string>> cachedReasoningLevels(const ProviderSelection& selection) const;
    asio::awaitable<nlohmann::json> sendMessage(const IntegrationRequest& request);
    std::vector<Session::LoadedSkill> loadSkills(const IntegrationRequest& request) const;
    asio::awaitable<void> checkImageInput(bool hasNewImages);
    asio::awaitable<ImageSupport> loadImageSupport();
    asio::awaitable<nlohmann::json> compactSession(const IntegrationRequest& request);
    asio::awaitable<nlohmann::json> recapSession(const IntegrationRequest& request);
    asio::awaitable<nlohmann::json> handleWalkthrough(const IntegrationRequest& request);
    asio::awaitable<nlohmann::json> handleFlow(const IntegrationRequest& request);
    nlohmann::json handleCrewmate(const IntegrationRequest& request);
    bool deleteCrewmate(const std::string& workspace, const nlohmann::json& input);
    void resetDeletedCrewmate();
    std::string preparingCrewmateId; // First message, before a session exists.
    nlohmann::json crewmateAction(const std::string& workspace, const std::string& sessionId,
        const nlohmann::json& args);
    int prepareDive(const std::string& workspace, bool recovering = false, const std::string& decisionFor = {});
    void triggerCrewmate(const std::string& workspace, const std::string& crewmateId, const std::string& listenerId);
    void shareDive(const std::string& workspace, const std::string& sessionId,
        const std::string& peerId, const std::string& text);
    void finishDive(const std::string& workspace, const std::string& sessionId);
    bool webhookDiveBusy(const std::string& id);
    void routeCrewmateEvent(const std::string& workspace, const std::string& crewmateId, nlohmann::json event,
        std::shared_ptr<const WebhookEvent> incoming = {});
    nlohmann::json routeDive(const std::string& workspace, const std::string& sessionId, const nlohmann::json& args);
    void observeDive(bool final = false);
    void dispatchDiveObservations();
    bool cancelDiveObservations(const std::string& id);
    void dispatchDiveEvents(const std::string& destination = {});
    asio::awaitable<void> launchDiveTurn(std::string eventId = {}, bool passive = false, ExecutionMode mode = ExecutionMode::SANE);
    std::string diveRequest;
    std::shared_ptr<CoordinationChain> coordination;
    bool coordinationRouting = false;
    std::shared_ptr<const WebhookEvent> webhook;
    bool webhookResolved = false; // Only the hidden router decides; the destination never routes again.
    std::string completedRouting;
    bool automaticDiveTurn = false;
    bool passiveDiveTurn = false;
    bool deferredDiveEvents = false;
    std::string diveTurnId;
    std::string automaticCheck; // Only a trusted check wake can resolve work on an automated turn.
    enum class DiveOutcome { UNSPECIFIED, WAITING, VALIDATION, COMPLETED };
    DiveOutcome diveOutcome = DiveOutcome::UNSPECIFIED;
    std::string validationCheck;
    struct DiveReview {
        bool followUpAllowed;
        std::string lastEvent; // Invalidate a webhook read if human work intervenes.
    };
    std::map<std::string, DiveReview> reviewedDives;
    std::string navigationParent;
    std::weak_ptr<IntegrationPeer> navigationSender;
    std::vector<NavigationResult> deferredReports;
    asio::awaitable<nlohmann::json> startNavigation(const NavigationMission& mission);
    asio::awaitable<void> recordCrewmateEvent(std::string action, std::string text = {});
    asio::awaitable<void> finishCrewmateTurn(const AgentEvent& event);
    void resumeAfterInput();
    void deliverNavigationResult(NavigationResult result);
    Message saveNavigationResult(Session& destination, NavigationResult& result);
    nlohmann::json receiveNavigationResult(NavigationResult result);
    asio::awaitable<void> decideFlow(const IntegrationRequest& request, const std::string& workspace);
    Agent::FlowHandler flowHandler(const IntegrationRequest& request, const std::string& crewmateId);
    TurnFiles::NavigateFlows flowNavigation();
    FlowSubmission submitFlowTask(const std::string& workspace, const Agent::FlowTask& task,
        const ProviderSelection& selection, const std::string& diveId = {});
    void dispatchFlows(const std::string& workspace);
    void dispatchJobs(std::vector<FlowLaunch> jobs);
    void pushFlowEvent(const std::string& workspace, const std::string& runId, FlowDelivery channels);
    void recordFlowResult(const std::string& workspace, const std::string& runId, std::optional<bool> verdict, const std::string& output);
    asio::awaitable<void> launchFlowTurn();
    void finishFlowTurn(std::string error, bool cancelled = false);
    std::string flowRunId, flowWorkspace, flowRequest, flowPrompt;
    nlohmann::json switchConditions;
    FlowSelectionSource flowSelectionSource{};
    std::optional<FlowResult> flowResult;
    asio::awaitable<nlohmann::json> explainChanges(const IntegrationRequest& request);
    asio::awaitable<std::optional<CompactionResult>> generateCompaction(const SessionInfo& info, const std::string& requestId);
    SessionInfo makeSessionInfo(const IntegrationRequest& request);
    asio::awaitable<bool> createSession(SessionInfo info, const std::string& text);
    asio::awaitable<std::optional<std::string>> generateTitle(const SessionInfo& info, const std::string& text);
    nlohmann::json cancelledReply(const IntegrationRequest& request, const SessionInfo& info,
        std::chrono::steady_clock::time_point startedAt) const;
    bool consumePreparationCancellation();
    void requireIdleSession() const;
    asio::awaitable<void> stopExecution(bool drainBtw = false);
    void saveSession();
    nlohmann::json listSessions(const IntegrationPeer& destination) const;
    void detachSession();
    void resetConversationDefaults();
    void applyCurrentSelection();

    asio::io_context& io;
    std::vector<std::shared_ptr<IntegrationPeer>> peers;
    std::shared_ptr<IntegrationPeer> peer; // Current request's destination, never replaced during a suspended write.
    std::weak_ptr<IntegrationPeer> permissionOwner;
    std::shared_ptr<SessionRegistry::Attachment> attachment;
    bool temporaryDraft = false;
    std::weak_ptr<IntegrationPeer> providerAuthOwner, mcpAuthOwner;
    bool sessionsChangedQueued = false;
    bool sessionCatalogChanged = false;
    bool replacingView = false;
    bool reattaching = false;
    nlohmann::json pendingPermission = nullptr, pendingQuestion = nullptr;
    std::size_t queuedRemoteRequestBytes = 0;
    SessionRegistry& registry;
    SessionTitleGenerator titleGenerator;
    ReasoningEffortsLoader reasoningEffortsLoader;
    std::map<std::string, std::vector<std::string>> reasoningLevels;
    std::shared_ptr<Session> session;
    std::shared_ptr<AsyncQueue<Event>> events;
    std::shared_ptr<PermissionManager> permissions;
    std::optional<ExecutionMode> selectedMode;
    std::shared_ptr<std::atomic<bool>> preparingCancellation;
    std::shared_ptr<std::atomic<bool>> btwPreparationCancellation;
    std::shared_ptr<std::atomic<bool>> summaryCancellation;
    std::shared_ptr<std::atomic<bool>> historyCancellation;
    std::shared_ptr<std::atomic<bool>> permissionCancellation;
    CompactionService::ProviderFactory summaryProvider;
    bool closing = false;
    std::shared_ptr<ProviderConnections> providers;
    ProviderConnection providerConnection;
};

#endif // SOS_INTEGRATION_HPP
