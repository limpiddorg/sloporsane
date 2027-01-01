#ifndef SOS_SUBSESSIONS_HPP
#define SOS_SUBSESSIONS_HPP

#include "session_state.hpp"
#include "session_database.hpp"
#include "subsession_report.hpp"
#include <condition_variable>
#include <map>

class OneOffFlow;

// Each parent owns its own jobs. All branches share one turn journal and clock.
class TurnSubsessions final : public Agent::Subsessions {
public:
    TurnSubsessions(std::filesystem::path directory, SessionInfo info, std::string turn,
        SessionAgentFactory factory, ToolPermissionHandler permissions, AgentEventHandler emit, Agent& parent,
        std::uint64_t depth = 1, bool allowFlows = true);
    TurnSubsessions(const TurnSubsessions& branch, std::string owner, Agent& parent);
    ~TurnSubsessions() override;
    std::vector<std::unique_ptr<Tool>> tools() override;
    bool pending() const override;
    bool canWait() const override;
    bool reportsReady() const override;
    bool finalReportsReady() const override;
    std::vector<Message> receive(bool wait, const std::function<void()>& check) override;
    void stop() override;
    std::unique_lock<std::mutex> lockJournal() const { return std::unique_lock(tree->mutex); }
    void advance();
    nlohmann::json summary() const;
    std::shared_ptr<Agent> liveAgent(const std::string& id) const;
    const std::string turn;
private:
    using Clock = std::chrono::steady_clock;
    struct Timer {
        std::optional<Clock::time_point> start;
        std::int64_t elapsed = 0;
        std::int64_t value(Clock::time_point now) const;
        void finish(Clock::time_point now);
    };
    struct Child {
        std::weak_ptr<Agent> agent;
        std::string id, name, owner, answer, after;
        SubsessionReport report;
        std::vector<std::pair<std::int64_t, std::int64_t>> intervals;
        Timer timer;
        std::size_t count = 0, revision = 0, displayRecords = 0;
        bool cancelled = false;
        std::optional<FlowResult> verdict;
        std::string preview;
        nlohmann::json summary(Clock::time_point now) const;
    };
    struct Job {
        std::shared_ptr<Agent> agent;
        std::shared_future<void> completion;
        Child* child = nullptr;
        bool ready() const;
    };
    struct Node {
        std::string id, name;
        std::vector<std::string> dependencies;
        std::string status = "waiting", jobId, followUp, error;
    };
    struct Flow {
        std::string id, name, owner, after, status = "running";
        std::size_t afterOffset = 0;
        Timer timer;
        std::vector<Node> nodes;
        bool stopping = false, awaitingDecision = false;
        Node& node(const std::string& id);
    };
    using Lock = std::unique_lock<std::mutex>;
    std::string reserveId(const std::string& prefix);
    Job launch(Lock& lock, const std::string& id, const std::string& name, const std::string& message,
        const ToolContext& context, bool followUp, bool flowJob);
    ToolResult flowTool(Lock& lock, const std::string& tool, const nlohmann::json& args, const ToolContext& context);
    void runFlow(Flow& flow, OneOffFlow& engine, const ToolContext& context);
    std::size_t callerTail(const Flow& flow) const;
    nlohmann::json flowSummary(const Flow& flow, Clock::time_point now) const;
    bool activeFlows(bool runnableOnly = false) const;
    ToolResult execute(const std::string& tool, const nlohmann::json& args, const ToolContext& context);
    void record(Child& child, AgentEvent event);
    nlohmann::json snapshot(Clock::time_point now, bool persist = false) const;
    void save(Clock::time_point now) const;
    void notify() const;
    std::filesystem::path directory;
    SessionInfo info;
    SessionAgentFactory factory;
    ToolPermissionHandler permissions;
    AgentEventHandler emit;
    Agent& parent;
    Agent& root;
    struct Tree {
        std::mutex mutex;
        std::unique_ptr<SessionDatabase> db;
        Timer timer;
        std::string tail;
        std::map<std::string, Child> children;
        std::condition_variable changed;
        std::map<std::string, Flow> flows;
        nlohmann::json archivedFlows = nlohmann::json::array();
    };
    std::shared_ptr<Tree> tree;
    std::uint64_t depth;
    std::string owner;
    bool allowFlows;
    // The tree shares display history, not ownership. Under its mutex, this caller
    // retains both completed jobs and queued flow reports until delivery.
    std::map<std::string, std::shared_future<void>> flowWorkers;
    std::vector<Message> reports;
    std::size_t directJobs = 0;
    std::map<std::string, Job> jobs;
};

#endif // SOS_SUBSESSIONS_HPP
