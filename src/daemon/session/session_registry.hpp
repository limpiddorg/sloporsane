#ifndef SOS_SESSION_REGISTRY_HPP
#define SOS_SESSION_REGISTRY_HPP

#include "session.hpp"
#include "../integration/reply_push.hpp"
#include <asio/steady_timer.hpp>
#include <asio/system_timer.hpp>
#include <atomic>
#include <map>
#include <set>

class Integration;
class IntegrationPeer;
class FlowStore;
class CrewmateStore;

struct CheckoutPreparationSettings {
    std::chrono::milliseconds timeout{60000};
    std::function<std::filesystem::path(const std::filesystem::path&, const std::filesystem::path&,
        const std::string&, const PreparationDeadline&)> prepare;
};

// Owned by the daemon and used on its io_context thread. Active sessions are weak references.
class SessionRegistry {
public:
    // One writer for the Discussion/Implement family, regardless of peer count.
    struct Attachment { const std::string family; std::string integrationKind; };
    // Failed detached follow-ups are drafts, never part of model history.
    struct Draft { std::string text; std::vector<Image> images; bool interpretCommands; std::string error; };
    std::map<std::string, Draft> recoveredDrafts;
    // Busy or loading destinations retry delivery on their next idle mailbox boundary.
    std::set<std::string> deferredFlowDives;
    SessionRegistry(std::filesystem::path directory, SessionAgentFactory factory, CheckoutPreparationSettings checkout = {});
    struct InterruptedTurn { std::string sessionId; bool construction; };
    std::vector<InterruptedTurn> takeInterruptedTurns(std::string epoch);
    const std::string& recoveryEpoch() const { return epoch; }
    const CheckoutPreparationSettings& checkoutSettings() const { return checkout; }
    void requireCheckoutIdle(const std::string& id) const;
    std::shared_ptr<std::atomic<bool>> claimCheckoutPreparation(const std::string& id);
    std::shared_ptr<Session> create(SessionInfo info, const std::string& flowInstructions = {});
    FlowStore& flows();
    CrewmateStore& crewmates();
    std::string diveWorkspace(const std::string& sessionId);
    std::string crewmateOwner(const SessionInfo& info);
    void requireCrewmateWritable(const SessionInfo& info);
    // Validate the journals before marking the Crewmate deleted and releasing idle viewers.
    void purgeCrewmate(const std::string& id, const std::function<void(const std::set<std::string>&)>& begin = {});
    void startCrewmateTimers(asio::io_context& io, std::function<void()> dispatch);
    void scheduleCrewmateTimer(bool reconcile = false);
    bool deferDiveWhileLoading(const std::string& id);
    FlowPushSubscriptions flowPushes;
    void startFlowTimers(asio::io_context& io, std::function<void()> dispatch);
    void publishFlows();
    std::uint64_t flowRevision() const { return flowsVersion; }
    std::optional<std::int64_t> flowActivity(const std::string& id) const;
    // Check on the owner thread immediately before staging a verified job directory.
    bool canPurgeFlowSession(const std::string& id) const;
    std::shared_ptr<Session> createFork(Session& source, const std::string& anchor);
    std::shared_ptr<Session> createValidation(const std::string& sourceId, const std::string& title,
        const std::string& context);
    std::shared_ptr<Session> createImplementation(Session& discussion, const std::string& objectiveId = {});
    void freezeImplementation(Session& discussion, Session& implementation);
    std::string resumeTarget(const Session& discussion) const;
    std::shared_ptr<Session> load(const std::string& id, std::optional<ProviderSelection> selection = {});
    asio::awaitable<std::shared_ptr<Session>> loadAsync(const std::string& id,
        std::optional<ProviderSelection> selection, core::CancellationCheck cancelled = {}, std::filesystem::path launch = {});
    asio::awaitable<std::string> previewAsync(const std::string& id, core::CancellationCheck cancelled = {});
    SessionInfo inspect(const std::string& id) const;
    std::string renameSession(const std::string& id, std::string title, Session* current);
    std::vector<std::string> setTags(const std::string& id, std::vector<std::string> tags, Session* current, bool append = false);
    bool setPinned(const std::string& id, bool pinned, bool ifUnset, Session* current);
    SessionInfo deleteSession(const std::string& id, bool closeImplementation = false);
    void startExpiry(asio::io_context& io, std::chrono::milliseconds grace = daemon_config::TEMPORARY_CHAT_GRACE);
    void scheduleExpiry(const SessionInfo& discussion);
    bool pendingExpiry() const { return !expiryTimers.empty() || flowTimer || crewmateTimer; }
    bool hasExecutions() const { return !executions.empty(); }
    std::vector<SessionInfo> list(bool authoritative = false) const;
    asio::awaitable<std::vector<SessionInfo>> worktreeSessions(bool authoritative) const;
    // A worker may open any journal while resolving worktree or walkthrough history.
    struct CatalogRead {
        explicit CatalogRead(const SessionRegistry& registry) : registry(registry) { ++registry.catalogReaders; }
        CatalogRead(const CatalogRead&) = delete;
        ~CatalogRead() { --registry.catalogReaders; }
    private:
        const SessionRegistry& registry;
    };
    std::string catalogVersion() const;
    void retainExecution(std::shared_ptr<Integration> context);
    void releaseExecution(const Integration* context);
    void closeExecutions();
    void onExecutionsDrained(std::function<void()> callback) { drained = std::move(callback); }
    std::shared_ptr<Integration> sessionExecution(const std::string& sessionId, const Integration* exclude) const;
    std::shared_ptr<Integration> familyExecution(const std::string& family, const Integration* exclude) const;
    bool isLoading(const std::string& sessionId) const { return loading.contains(sessionId); }
    std::shared_ptr<Attachment> claimAttachment(const std::string& sessionId,
        const std::shared_ptr<Attachment>& current = {}, const std::string& integrationKind = "unknown");
    nlohmann::json sessionActivity() const;
    void publishSessionActivity(bool catalogChanged = false);
    using Clock = std::chrono::steady_clock;
    void recordSend(const std::string& family, const std::weak_ptr<IntegrationPeer>& sender, Clock::time_point now = Clock::now());
    std::chrono::milliseconds sendWait(const std::string& family, const std::shared_ptr<IntegrationPeer>& sender,
        Clock::time_point now = Clock::now()) const;
    void watchWorkspace(const void* owner, std::function<std::filesystem::path()> workspace);
    void unwatchWorkspace(const void* owner);
    std::vector<std::filesystem::path> openedWorkspaces() const;
    void requireWorkspaceAvailable(const std::filesystem::path& workspace) const;
    void beginWorktreeDeletion(const std::filesystem::path& path);
    void reserveWorktrees(const std::vector<std::string>& paths);
    std::vector<std::shared_ptr<Integration>> workspaceClients() const;
    asio::awaitable<void> moveDiscussion(const std::string& id, const std::filesystem::path& destination);
    void endWorktreeDeletion(const std::filesystem::path& path);
    const std::filesystem::path& storageDirectory() const { return directory; }
    std::string lastUserMessage(const std::string& id, core::CancellationCheck cancelled = {}) const;

private:
    SessionInfo removeFamily(const std::string& id, bool automatic, bool closeImplementation = false);
    void notifyDrained();
    asio::io_context* expiryContext = nullptr;
    std::chrono::milliseconds expiryGrace{};
    std::map<std::string, std::shared_ptr<asio::steady_timer>> expiryTimers;
    std::shared_ptr<Session> editableSession(const std::string& id, Session* current);
    std::shared_ptr<Session> copyDiscussion(const SessionInfo& original, std::vector<Message> snapshot,
        const std::string& title, ExecutionMode mode);
    std::shared_ptr<Session> createJournal(SessionInfo info, std::vector<Message> snapshot, bool validation = false);
    std::shared_ptr<Session> readSession(const std::string& id, std::optional<ProviderSelection> selection,
        core::CancellationCheck cancelled = {}, const std::filesystem::path& launch = {}) const;
    std::filesystem::path directory;
    std::shared_ptr<FlowStore> flowStore;
    std::shared_ptr<CrewmateStore> crewmateStore;
    std::shared_ptr<asio::system_timer> crewmateTimer;
    std::function<void()> dispatchCrewmateTimers;
    void scheduleFlowTimer(bool retry = false);
    std::shared_ptr<asio::system_timer> flowTimer;
    std::function<void()> dispatchTriggeredJobs;
    std::uint64_t flowsVersion = 0;
    std::string catalogId;
    mutable std::size_t catalogReaders = 0;
    std::string epoch;
    SessionAgentFactory factory;
    CheckoutPreparationSettings checkout;
    std::map<std::string, std::weak_ptr<std::atomic<bool>>> checkoutPreparations;
    std::map<std::string, std::weak_ptr<Session>> active;
    std::map<const Integration*, std::shared_ptr<Integration>> executions;
    std::function<void()> drained;
    std::map<std::string, std::weak_ptr<Attachment>> attachments;
    struct SendWindow { std::weak_ptr<IntegrationPeer> sender; Clock::time_point until; };
    std::map<std::string, SendWindow> sendWindows;
    struct SessionActivity {
        std::string openedBy;
        bool working = false;
        std::string waitingFor;
        std::optional<Clock::time_point> expiry;
        bool operator==(const SessionActivity&) const = default;
    };
    std::map<std::string, SessionActivity> collectSessionActivity() const;
    std::map<std::string, SessionActivity> publishedActivity;
    std::set<std::string> loading;
    std::set<std::string> deferredDiveLoads;
    void finishLoading(const std::string& id);
    std::set<std::string> deletingSessions;
    std::map<const void*, std::function<std::filesystem::path()>> workspaceObservers;
    std::set<std::filesystem::path> deletingWorktrees;
};

#endif // SOS_SESSION_REGISTRY_HPP
