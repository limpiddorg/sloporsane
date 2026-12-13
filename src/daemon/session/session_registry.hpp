#ifndef SOS_SESSION_REGISTRY_HPP
#define SOS_SESSION_REGISTRY_HPP

#include "session.hpp"
#include <atomic>
#include <map>
#include <set>

class Integration;

struct CheckoutPreparationSettings {
    std::chrono::milliseconds timeout{60000};
    std::function<std::filesystem::path(const std::filesystem::path&, const std::filesystem::path&,
        const std::string&, const PreparationDeadline&)> prepare;
};

// Owned by the daemon and used on its io_context thread. Active sessions are weak references.
class SessionRegistry {
public:
    struct Attachment { std::string family; std::string integrationKind; };
    // Failed detached follow-ups are drafts, never part of model history.
    struct Draft { std::string text; std::vector<Image> images; bool interpretCommands; std::string error; };
    std::map<std::string, Draft> recoveredDrafts;
    SessionRegistry(std::filesystem::path directory, SessionAgentFactory factory, CheckoutPreparationSettings checkout = {});
    struct InterruptedTurn { std::string sessionId; bool construction; };
    std::vector<InterruptedTurn> takeInterruptedTurns(std::string epoch);
    const std::string& recoveryEpoch() const { return epoch; }
    const CheckoutPreparationSettings& checkoutSettings() const { return checkout; }
    void requireCheckoutIdle(const std::string& id) const;
    std::shared_ptr<std::atomic<bool>> claimCheckoutPreparation(const std::string& id);
    std::shared_ptr<Session> create(SessionInfo info);
    std::shared_ptr<Session> createFork(Session& source, const std::string& anchor);
    std::shared_ptr<Session> createImplementation(Session& discussion, const std::string& objectiveId = {});
    void freezeImplementation(Session& discussion, Session& implementation);
    std::string resumeTarget(const Session& discussion) const;
    std::shared_ptr<Session> load(const std::string& id, std::optional<ProviderSelection> selection = {});
    asio::awaitable<std::shared_ptr<Session>> loadAsync(const std::string& id,
        std::optional<ProviderSelection> selection, core::CancellationCheck cancelled = {});
    asio::awaitable<std::string> previewAsync(const std::string& id, core::CancellationCheck cancelled = {});
    SessionInfo inspect(const std::string& id) const;
    std::string renameSession(const std::string& id, std::string title, Session* current);
    void deleteSession(const std::string& id);
    std::vector<SessionInfo> list() const;
    void retainExecution(std::shared_ptr<Integration> context);
    void releaseExecution(const Integration* context);
    void closeExecutions();
    void onExecutionsDrained(std::function<void()> callback) { drained = std::move(callback); }
    std::shared_ptr<Integration> detachedExecution(const std::string& family, const Integration* exclude) const;
    std::shared_ptr<const Attachment> claimAttachment(const std::string& sessionId,
        const std::shared_ptr<const Attachment>& current = {}, const std::string& integrationKind = "unknown");
    nlohmann::json sessionActivity() const;
    void publishSessionActivity(bool catalogChanged = false);
    void watchWorkspace(const void* owner, std::function<std::filesystem::path()> workspace);
    void unwatchWorkspace(const void* owner);
    std::vector<std::filesystem::path> openedWorkspaces() const;
    void requireWorkspaceAvailable(const std::filesystem::path& workspace) const;
    void beginWorktreeDeletion(const std::filesystem::path& path);
    void endWorktreeDeletion(const std::filesystem::path& path);
    std::string lastUserMessage(const std::string& id, core::CancellationCheck cancelled = {}) const;

private:
    std::shared_ptr<Session> createJournal(SessionInfo info, std::vector<Message> snapshot);
    std::shared_ptr<Session> readSession(const std::string& id, std::optional<ProviderSelection> selection,
        core::CancellationCheck cancelled = {}) const;
    std::filesystem::path directory;
    std::string epoch;
    SessionAgentFactory factory;
    CheckoutPreparationSettings checkout;
    std::map<std::string, std::weak_ptr<std::atomic<bool>>> checkoutPreparations;
    std::map<std::string, std::weak_ptr<Session>> active;
    std::map<const Integration*, std::shared_ptr<Integration>> executions;
    std::function<void()> drained;
    std::map<std::string, std::weak_ptr<const Attachment>> attachments;
    struct SessionActivity {
        std::string openedBy;
        bool working = false;
        std::string waitingFor;
        bool operator==(const SessionActivity&) const = default;
    };
    std::map<std::string, SessionActivity> collectSessionActivity() const;
    std::map<std::string, SessionActivity> publishedActivity;
    std::set<std::string> loading;
    std::map<const void*, std::function<std::filesystem::path()>> workspaceObservers;
    std::set<std::filesystem::path> deletingWorktrees;
};

#endif // SOS_SESSION_REGISTRY_HPP
