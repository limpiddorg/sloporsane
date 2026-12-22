#ifndef SOS_SUBSESSIONS_HPP
#define SOS_SUBSESSIONS_HPP

#include "session_state.hpp"
#include "session_database.hpp"
#include "subsession_report.hpp"
#include <map>

// Each parent owns its own jobs. All branches share one turn journal and clock.
class TurnSubsessions final : public Agent::Subsessions {
public:
    TurnSubsessions(std::filesystem::path directory, SessionInfo info, std::string turn,
        SessionAgentFactory factory, ToolPermissionHandler permissions, AgentEventHandler emit, Agent& parent,
        std::uint64_t depth = 1);
    TurnSubsessions(const TurnSubsessions& parent, std::string owner);
    std::vector<std::unique_ptr<Tool>> tools() override;
    bool pending() const override;
    std::vector<Message> receive(bool wait, const std::function<void()>& check) override;
    void stop() override;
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
        std::size_t count = 0, revision = 0;
        bool cancelled = false;
    };
    struct Job {
        std::shared_ptr<Agent> agent;
        std::shared_future<void> completion;
        Child* child = nullptr;
    };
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
    struct Tree {
        std::mutex mutex;
        std::unique_ptr<SessionDatabase> db;
        Timer timer;
        std::string tail;
        std::map<std::string, Child> children;
    };
    std::shared_ptr<Tree> tree;
    std::uint64_t depth;
    std::string owner;
    std::map<std::string, Job> jobs;
};

#endif // SOS_SUBSESSIONS_HPP
