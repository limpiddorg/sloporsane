#ifndef SOS_SUBSESSIONS_HPP
#define SOS_SUBSESSIONS_HPP

#include "session_state.hpp"
#include "session_database.hpp"
#include "subsession_report.hpp"
#include <map>

// One parent turn. Only its worker starts/joins agents; children publish under the lock.
class TurnSubsessions final : public Agent::Subsessions {
public:
    TurnSubsessions(std::filesystem::path directory, SessionInfo info, std::string turn,
        SessionAgentFactory factory, ToolPermissionHandler permissions, AgentEventHandler emit, Agent& parent);
    std::vector<std::unique_ptr<Tool>> tools() override;
    bool pending() const override;
    std::vector<Message> receive(bool wait, const std::function<void()>& check) override;
    void stop() override;
    void advance();
    nlohmann::json summary() const;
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
        std::string id, name, answer, after;
        SubsessionReport report;
        std::vector<std::pair<std::int64_t, std::int64_t>> intervals;
        Timer timer;
        std::size_t count = 0, revision = 0;
        std::unique_ptr<Agent> agent;
        std::shared_future<void> job;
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
    mutable std::mutex mutex;
    std::unique_ptr<SessionDatabase> db;
    Timer timer;
    std::string tail;
    std::map<std::string, Child> children;
};

#endif // SOS_SUBSESSIONS_HPP
