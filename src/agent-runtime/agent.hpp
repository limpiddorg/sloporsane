#ifndef SOS_AGENT_HPP
#define SOS_AGENT_HPP

#include "conversation/conversation.hpp"
#include "conversation/compaction_context.hpp"
#include "providers/provider.hpp"
#include "tools/registry.hpp"
#include "agent_event.hpp"
#include "conversation/messages/implementation_completion.hpp"
#include "skills/skill_catalog.hpp"
#include <atomic>
#include <chrono>
#include <cstddef>

#include <future>
#include <memory>
#include <mutex>
#include <set>
#include <string>
#include <variant>

class Agent {
public:
    using ContextPreparation = std::function<std::optional<Conversation>(const CompactionContext&, Provider&, core::CancellationCheck)>;
    Agent(std::unique_ptr<Provider> provider, std::string model,
        ToolRegistry tools = {}, ToolContext toolContext = {}, std::string reasoningEffort = "medium");
    ~Agent();

    void append(const Message& message);
    void enableProjectContext(const std::filesystem::path& workspace, const std::filesystem::path& configuration = {});
    using WorkspaceHandler = std::function<nlohmann::json(const nlohmann::json&, const std::function<void()>&)>;
    void setWorkspaceHandler(WorkspaceHandler handler);
    struct FlowTask { std::string flowId, inputId, request; };
    struct FlowCreation { std::string name; nlohmann::json inputs, agents; bool crewmateOwned = false; };
    struct FlowDefinition { std::string flowId; };
    struct FlowJobs { std::string flowId, taskId; std::size_t offset = 0, limit = 20; };
    struct FlowJob { std::string flowId, runId, taskId; };
    struct FlowEdit { std::string flowId, etag; nlohmann::json patch; };
    struct FlowDelete { std::string flowId, etag; };
    using FlowAction = std::variant<std::monostate, FlowCreation, FlowTask, FlowDefinition, FlowJobs, FlowJob, FlowEdit, FlowDelete>;
    using FlowHandler = std::function<nlohmann::json(FlowAction, const std::function<void()>&)>;
    void setFlowTools(FlowHandler handler, bool canWrite);
    using CrewmateHandler = std::function<nlohmann::json(const nlohmann::json&, const std::function<void()>&)>;
    using WebhookReply = std::function<nlohmann::json(const std::string&, const std::function<void()>&)>;
    struct Crewmate {
        std::string context;
        CrewmateHandler handler;
        std::function<bool()> canNote;
        bool slop = false;
        bool automated = false;
        std::function<std::string()> notes;
        bool coordinator = false; // Direct conversation or automated routing, never a dive.
        std::filesystem::path launchWorkspace;
        bool completed = false; // Follow-ups do not reopen a completed dive.
        bool passiveObservation = false; // Read-only notification, never an assignment or an outcome.
        bool coordinationRouting = false; // Internal signals must not reach direct Sessions.
        bool webhook = false;
        WebhookReply reply; // Bound to the originating event for this automated dive turn only.
        std::set<std::string> disabledMcps;
    };
    void switchWorkspace(const std::filesystem::path& workspace, const std::filesystem::path& root);
    std::vector<Message> getMessages() const;
    bool hasImages() const;
    void replaceConversation(Conversation replacement);
    std::shared_future<void> run(std::chrono::steady_clock::time_point startedAt = std::chrono::steady_clock::now(),
        bool flowTurn = false, core::CancellationCheck parentCancelled = {}, nlohmann::json switchConditions = nullptr,
        std::optional<Crewmate> crewmate = {}, std::set<std::string> inheritedDisabledMcps = {});
    std::set<std::string> getDisabledMcps() const;
    bool isRunning() const;
    void setEventHandler(AgentEventHandler handler);
    void setContextPreparation(ContextPreparation prepare);
    using ToolSource = std::function<std::vector<std::unique_ptr<Tool>>(core::CancellationCheck)>;
    // Refresh on each generation, release turn resources once before any terminal event.
    void setToolSource(ToolSource source, std::function<void()> finishTurn = {});
    struct MemoryContext {
        std::string catalog;
        std::vector<std::unique_ptr<Tool>> tools;
    };
    using MemorySource = std::function<MemoryContext(const std::filesystem::path&)>;
    void setMemorySource(MemorySource source);
    struct Subsessions {
        virtual ~Subsessions() = default;
        virtual std::vector<std::unique_ptr<Tool>> tools() = 0;
        virtual bool pending() const = 0;
        // A paused flow still owns the workspace but cannot wake us without a decision.
        virtual bool canWait() const { return pending(); }
        // A foreground shell can yield to a report without consuming it mid-batch.
        virtual bool reportsReady() const { return false; }
        // Non-consuming provider cancellation check, true until receive(). Multi-child
        // sources must distinguish the last direct reports from partial or flow progress.
        virtual bool finalReportsReady() const { return reportsReady(); }
        virtual std::vector<Message> receive(bool wait, const std::function<void()>& check) = 0;
        virtual void stop() = 0;
    };
    void setSubsessions(std::shared_ptr<Subsessions> sessions);
    // Installed while idle for the principal Discussion worker only.
    void setDiscussionInput(std::function<bool()> pending, std::function<std::vector<Message>()> take,
        std::chrono::steady_clock::time_point graceUntil);
    bool cancelled() const { return cancellationRequested || (parentCancelled && parentCancelled()); }
    void setContextLimit(std::optional<std::uint64_t> limit);
    void cancel();
    bool cancelDuringGrace();
    void setReasoningEffort(std::string effort);
    void setSessionId(std::string id);
    void setGenerationSettings(std::string model, std::string effort, std::size_t portableBefore,
        std::unique_ptr<Provider> replacement = {});
    void queueGenerationSettings(std::string model, std::string effort, std::optional<std::uint64_t> limit,
        std::unique_ptr<Provider> replacement = {});
    void finishGenerationSettings();
    GenerationMetadata executionGeneration() const;
    void setPermissionHandler(ToolPermissionHandler handler, const std::filesystem::path& root);
    ContextUsage getContextUsage() const;
    void restoreContextUsage(ContextUsage usage);
    void setImageReader(std::function<Image(const std::string&)> reader);
    void setFileMutationHandler(FileMutationHandler handler);
    void setMutationObserver(MutationObserver observer) { toolContext.observeMutation = std::move(observer); }
    void setApprovedActionResolver(std::function<ApprovedToolAction(const std::string&)> resolver);
    void setQuestionHandler(std::function<std::string(const std::string&, const std::vector<std::string>&,
        const std::function<void()>&)> handler);
    void setSanePlanning(bool enabled, std::string plan = {}, std::string stack = {});
    void setBashPromptHandler(BashPromptHandler handler);
    void setBashPromptAvailable(bool enabled);
    void setFileEditingAvailable(bool enabled);
    void setImplementationPlanning(bool enabled);
    using ImplementationProgressHandler = std::function<std::int64_t(const nlohmann::json&)>;
    void setImplementationExecution(bool enabled, std::function<nlohmann::json()> inspect = {},
        ImplementationProgressHandler progress = {});

private:
    void updateBackgroundJobTool();
    void adoptWorkspace(const std::filesystem::path& workspace, const std::filesystem::path& root);
    std::filesystem::path projectWorkspace;
    std::filesystem::path skillsWorkspace;
    bool workspaceMoved = false;
    std::shared_ptr<SkillCatalog> skillCatalog;
    struct PendingSettings {
        std::string model, reasoning;
        std::optional<std::uint64_t> limit;
        std::unique_ptr<Provider> provider;
    };
    bool applyPendingSettings(); // Requires mutex; only the worker may call it while running.
    std::optional<PendingSettings> pendingSettings;
    std::string activeReasoning;
    std::unique_ptr<Provider> provider;
    std::string model;
    std::string sessionId;
    std::string reasoningEffort;
    ContextUsage contextUsage;
    std::optional<std::uint64_t> contextLimit;
    std::size_t measuredMessages = 0;
    ContextPreparation prepareContext;
    ToolSource toolSource;
    std::set<std::string> disabledMcps;
    FlowHandler flowHandler;
    bool canWriteFlows = false;
    MemorySource memorySource;
    std::function<void()> finishToolTurn;
    std::shared_ptr<Subsessions> subsessions;
    std::function<bool()> discussionPending;
    std::function<std::vector<Message>()> takeDiscussionInput;
    std::chrono::steady_clock::time_point graceUntil{};
    Conversation conversation;
    ToolRegistry tools;
    ToolContext toolContext;
    ToolPermissionHandler permissionHandler;
    mutable std::mutex mutex;
    bool running = false;
    std::shared_future<void> execution;
    AgentEventHandler eventHandler;
    std::atomic<bool> cancellationRequested = false;
    core::CancellationCheck parentCancelled;
    bool sanePlanning = false;
    bool implementationPlanning = false;
    bool implementationExecution = false;
    bool fileEditingAvailable = true;
};

#endif // SOS_AGENT_HPP
