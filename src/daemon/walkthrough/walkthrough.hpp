#ifndef SOS_WALKTHROUGH_HPP
#define SOS_WALKTHROUGH_HPP

#include "../session/session_state.hpp"
#include "../session/session_database.hpp"
#include "../snapshots/git_snapshot.hpp"

namespace walkthrough {
struct Request {
    std::string action, scope, base;
    std::int64_t id = 0, version = 0;
    std::string query;
    std::int64_t offset = 0;
    std::string confirmation, end, after;
};

struct Change {
    std::string path, before, after, patch;
};

MutationObserver observe(const std::filesystem::path& sessions, const SessionInfo& info, const std::string& message);
// An empty message selects the session's net observed changes across turns.
std::vector<std::string> changedPaths(const std::filesystem::path& sessions, const std::string& session,
    const std::string& message = {});
void forget(const std::filesystem::path& sessions, const std::string& session);
std::string repository(const GitSnapshot& git);
void initialize(SessionDatabase& db);
struct Conversation {
    std::string title;
    std::int64_t date = 0;
    std::set<std::pair<std::string,std::string>> activities;
};
struct Context {
    nlohmann::json requests = nlohmann::json::array();
    std::map<std::string,Conversation> sources;
};
Context context(SessionDatabase& db, const std::filesystem::path& sessions, const std::string& repo,
    const std::vector<Change>& changes);

// The provider is lazy: opening a revision, listing and no-op updates are entirely offline.
using Generate = std::function<std::string(const std::string&, const std::string&)>;
nlohmann::json run(const std::filesystem::path& sessions, const std::filesystem::path& workspace,
    const Request& request, const Generate& generate);
}
#endif
