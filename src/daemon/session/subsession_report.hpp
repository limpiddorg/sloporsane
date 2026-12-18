#ifndef SOS_SUBSESSION_REPORT_HPP
#define SOS_SUBSESSION_REPORT_HPP

#include "session_database.hpp"
#include <agent-runtime/conversation/messages/message.hpp>
#include <map>

// One child turn. Keep only assistant prose and allowlisted tool labels while
// the full transcript streams independently to the read-only UI.
class SubsessionReport {
public:
    explicit SubsessionReport(std::filesystem::path workspace = {}) : workspace(std::move(workspace)) {}
    void append(const Message& message);
    std::string publish(SessionDatabase& db, const std::string& child, const std::string& turn) const;

private:
    struct Call {
        std::string name, detail;
    };
    struct Block {
        std::vector<Call> calls;
        std::string text;
    };
    std::filesystem::path workspace;
    std::vector<Block> blocks;
    std::multimap<std::string, std::pair<std::size_t, std::size_t>> pending;
    bool startActivity = true;
    bool hasAnswer = false;
};

#endif // SOS_SUBSESSION_REPORT_HPP
