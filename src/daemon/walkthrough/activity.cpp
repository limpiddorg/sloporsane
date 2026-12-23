#include "walkthrough.hpp"
#include <agent-runtime/conversation/messages/message_json.hpp>
#include <set>

namespace walkthrough {
namespace fs = std::filesystem;
using Statement = SessionDatabase::Statement;
using Json = nlohmann::json;

std::string repository(const GitSnapshot& git) {
    return fs::canonical(git.root() / git.readSource({"rev-parse", "--git-common-dir"})).string();
}

void initialize(SessionDatabase& db) {
    db.execute("CREATE TABLE IF NOT EXISTS mutations("
        "repo TEXT,branch TEXT,head TEXT,path TEXT,prior TEXT,result TEXT,session TEXT,message TEXT,"
        "activity TEXT,reason TEXT,created INTEGER DEFAULT(unixepoch()));"
        "CREATE INDEX IF NOT EXISTS by_result ON mutations(repo,path,result);"
        "CREATE INDEX IF NOT EXISTS by_session ON mutations(session,message);");
}

// Discussion undo records editing tools only. Shell observations retain names and
// fingerprints, not file bodies; never read the live checkout to fill that gap.
std::vector<std::string> changedPaths(const fs::path& sessions, const std::string& session, const std::string& message) {
    const auto path = sessions / "walkthrough.sqlite";
    if (!fs::is_regular_file(path)) return {};
    SessionDatabase db(path, true);
    Statement paths(db, "WITH bounds AS (SELECT min(rowid) AS first, max(rowid) AS last FROM mutations "
        "WHERE session=?1 AND (?2='' OR message=?2) GROUP BY repo,path) "
        "SELECT a.path FROM bounds JOIN mutations a ON a.rowid=bounds.first JOIN mutations b ON b.rowid=bounds.last "
        "WHERE a.prior<>b.result ORDER BY a.rowid LIMIT 100");
    paths.bind(1, session);
    paths.bind(2, message);
    std::vector<std::string> result;
    while (paths.step()) result.push_back(paths.text(0));
    return result;
}

void forget(const fs::path& sessions, const std::string& session) {
    const auto path = sessions / "walkthrough.sqlite";
    if (!fs::exists(path)) return;
    SessionDatabase db(path);
    initialize(db);
    Statement remove(db, "DELETE FROM mutations WHERE session=?");
    remove.bind(1, session);
    remove.step();
}

namespace {
using Files = std::map<fs::path, GitSnapshotFile>;
std::string identity(const Files& files, const fs::path& path) {
    auto found = files.find(path);
    return found == files.end() ? "" : found->second.mode + ":" + found->second.blob;
}

struct Observation {
    fs::path sessions;
    std::string repo, branch, head, session, message, activity, reason;
    std::int64_t created = 0;

    void save(const Files& before, const Files& after) const {
        std::set<fs::path> paths;
        for (const auto* files : {&before, &after}) for (const auto& [path, file] : *files)
            if (identity(before, path) != identity(after, path)) paths.insert(path);
        if (paths.empty()) return;
        SessionDatabase db(sessions / "walkthrough.sqlite");
        initialize(db);
        SessionDatabase::Transaction transaction(db);
        for (const auto& path : paths) {
            Statement insert(db, "INSERT INTO mutations(repo,branch,head,path,prior,result,session,message,activity,reason)"
                " VALUES(?,?,?,?,?,?,?,?,?,?)");
            insert.bind(1, repo); insert.bind(2, branch); insert.bind(3, head); insert.bind(4, path.string());
            insert.bind(5, identity(before, path)); insert.bind(6, identity(after, path));
            insert.bind(7, session); insert.bind(8, message); insert.bind(9, activity); insert.bind(10, reason);
            insert.step();
        }
        transaction.commit();
    }
};
}

MutationObserver observe(const fs::path& sessions, const SessionInfo& info, const std::string& message) {
    // Implement runs in a disposable checkout, but attribution belongs to the source repository.
    return [sessions, session = info.id, source = info.executionWorkspace.empty() ? fs::path{} : info.workspace, message]
        (const fs::path& workspace, const std::vector<fs::path>& paths, const std::string& activity,
         const std::string& explanation) -> std::function<void()> {
        try {
            GitSnapshot checkout(workspace);
            const auto scope = fs::canonical(workspace);
            const auto origin = source.empty() ? checkout : GitSnapshot(source);
            Observation entry{sessions, repository(origin), origin.readSource({"branch", "--show-current"}),
                {}, session, message, activity, explanation.substr(0, 2048)};
            try { entry.head = origin.readSource({"rev-parse", "--verify", "HEAD"}); }
            catch (const std::exception&) {} // Unborn branch.
            auto before = checkout.fingerprints(paths, scope);
            return [entry = std::move(entry), before = std::move(before), paths, scope, checkout = std::move(checkout)] {
                try { entry.save(before, checkout.fingerprints(paths, scope)); }
                catch (const std::exception&) {} // Observation must never replace a tool result or its error.
            };
        } catch (const std::exception&) { return {}; }
    };
}

Context context(SessionDatabase& db, const fs::path& sessions, const std::string& repo, const std::vector<Change>& changes) {
    Context result;
    std::set<std::pair<std::string,std::string>> seen;
    for (const auto& change : changes) {
        // Walk backwards through exact transitions. Reject ambiguous predecessors and broken chains.
        auto hash = change.after;
        std::int64_t ceiling = INT64_MAX;
        std::vector<Observation> chain;
        while (hash != change.before && chain.size() < 64) {
            Statement previous(db, "SELECT rowid,prior,session,message,reason,activity,created FROM mutations WHERE repo=? AND path=?"
                " AND result=? AND rowid<? ORDER BY rowid DESC LIMIT 2");
            previous.bind(1, repo); previous.bind(2, change.path); previous.bind(3, hash); previous.bind(4, ceiling);
            if (!previous.step()) break;
            ceiling = previous.integer(0);
            hash = previous.text(1);
            chain.push_back({{}, {}, {}, {}, previous.text(2), previous.text(3), previous.text(5), previous.text(4), previous.integer(6)});
            if (previous.step()) { chain.clear(); break; }
        }
        if (hash != change.before) continue;
        for (const auto& entry : chain) {
            const auto key = std::pair{entry.session, entry.message};
            if (seen.contains(key)) {
                auto& source = result.sources.at(entry.session);
                source.date = std::max(source.date, entry.created);
                source.activities.emplace(entry.message,entry.activity);
                continue;
            }
            if (result.requests.size() >= 16) continue;
            const auto path = sessions / entry.session / "session.sqlite";
            if (!fs::is_regular_file(path) || fs::is_symlink(path) || fs::is_symlink(path.parent_path())) continue;
            SessionDatabase history(path);
            Statement lookup(history, "SELECT body FROM messages WHERE id=? AND role=?");
            lookup.bind(1, entry.message); lookup.bind(2, static_cast<int>(MessageRole::USER));
            if (!lookup.step()) continue; // Undone or discarded.
            const auto message = Json::parse(lookup.text(0)).get<Message>();
            for (const auto& part : message.content) if (const auto* text = std::get_if<TextContent>(&part)) {
                seen.insert(key);
                result.requests.push_back({{"path", change.path}, {"intent", text->text.substr(0, 1200)}, {"rationale", entry.reason}});
                auto& source = result.sources[entry.session];
                if (source.activities.empty()) {
                    Statement title(history, "SELECT json_extract(data,'$.title') FROM session_info WHERE singleton=1");
                    if (title.step()) source.title = title.text(0);
                }
                source.activities.emplace(entry.message,entry.activity);
                source.date = std::max(source.date, entry.created);
                break;
            }
        }
    }
    return result;
}
}
