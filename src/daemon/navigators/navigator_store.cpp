#include "navigator_store.hpp"
#include "../flows/flow_store.hpp"
#include "../memory/memory_store.hpp"
#include <agent-runtime/tools/fs/version.hpp>
#include <algorithm>
#include <cerrno>
#include <chrono>
#include <fcntl.h>
#include <limits>
#include <map>
#include <set>
#include <stdexcept>
#include <sys/stat.h>
#include <unistd.h>

namespace {
using nlohmann::json;
using Statement = SessionDatabase::Statement;
using Transaction = SessionDatabase::Transaction;
using Strings = std::vector<std::string>;
constexpr std::size_t MAX_NAME = 128, MAX_PROMPT = 32768, MAX_TEXT = 8192, MAX_LINKS = 32;
constexpr int MAX_LISTENERS = 64, MAX_MEMORIES = 128, MAX_MINUTES = 525600;
constexpr std::int64_t MINUTE_MS = 60000;

std::int64_t nowMs() {
    using namespace std::chrono;
    return duration_cast<milliseconds>(system_clock::now().time_since_epoch()).count();
}

std::filesystem::path storage(const std::filesystem::path& directory) {
    std::filesystem::create_directories(directory);
    const auto path = directory / "navigators.sqlite";
    // SQLite inherits this mode for its WAL and shared memory files.
    const int fd = ::open(path.c_str(), O_CREAT | O_EXCL | O_RDWR | O_CLOEXEC | O_NOFOLLOW, 0600);
    if (fd >= 0) ::close(fd);
    else if (errno != EEXIST) throw std::runtime_error("Cannot create navigator storage");
    struct stat status{};
    if (::lstat(path.c_str(), &status) != 0 || !S_ISREG(status.st_mode) || status.st_nlink != 1 ||
        status.st_uid != ::geteuid() || (status.st_mode & 0777) != 0600)
        throw std::runtime_error("Navigator storage must be an owner-only regular file");
    return path;
}

void execute(SessionDatabase& db, const char* sql, const auto&... args) {
    Statement statement(db, sql);
    int index = 1;
    (statement.bind(index++, args), ...);
    statement.step();
}

void validate(const std::string& value, const std::string& field, std::size_t limit = MAX_NAME) {
    if (value.size() > limit || value.find_first_not_of(" \t\r\n") == std::string::npos || !fs_tools::editableText(value))
        throw std::invalid_argument("Invalid " + field + ": expected nonblank text up to " + std::to_string(limit) + " bytes");
}

std::string field(const json& input, const std::string& name, std::size_t limit = MAX_NAME, bool allowEmpty = false) {
    const auto it = input.find(name);
    if (it == input.end() || !it->is_string()) throw std::invalid_argument("Expected text for " + name);
    const auto& value = it->get_ref<const std::string&>();
    if (!allowEmpty || !value.empty()) validate(value, name, limit);
    return value;
}

std::string optionalId(const json& input, const std::string& key) {
    return input.contains(key) ? field(input, key) : std::string{};
}

int positive(const json& input, const std::string& name, int maximum) {
    const auto it = input.find(name);
    if (it == input.end() || !it->is_number_integer() || *it < 1 || *it > maximum)
        throw std::invalid_argument("Invalid " + name);
    return it->get<int>();
}

Strings ids(const json& input, const std::string& key) {
    const auto it = input.find(key);
    if (it == input.end() || !it->is_array() || it->size() > MAX_LINKS)
        throw std::invalid_argument("Expected up to " + std::to_string(MAX_LINKS) + " links for " + key);
    Strings result;
    for (const auto& item : *it) {
        if (!item.is_string()) throw std::invalid_argument("Invalid ID for " + key);
        const auto& id = item.get_ref<const std::string&>();
        validate(id, key);
        if (std::ranges::contains(result, id)) throw std::invalid_argument("Duplicate ID for " + key);
        result.push_back(id);
    }
    return result;
}

void requireNavigator(SessionDatabase& db, const std::string& workspace, const std::string& id) {
    Statement query(db, "SELECT 1 FROM navigators WHERE workspace=? AND id=?");
    query.bind(1, workspace);
    query.bind(2, id);
    if (!query.step()) throw std::invalid_argument("Unknown navigator");
}

void requireVoyage(SessionDatabase& db, const std::string& navigator, const std::string& session) {
    Statement query(db, "SELECT 1 FROM voyages WHERE navigator=? AND session=?");
    query.bind(1, navigator);
    query.bind(2, session);
    if (!query.step()) throw std::invalid_argument("Unknown voyage for this navigator");
}

struct Link {
    std::string id, digest;
    bool owned;
    bool operator==(const Link&) const = default;
};

struct Config {
    int revision = 0;
    std::string name, prompt;
    Strings peers;
    std::vector<Link> links;
    bool operator==(const Config&) const = default;
};

Config current(SessionDatabase& db, const std::string& id) {
    // Partial indexes find the last edit of each field without replaying the history.
    Statement row(db, "SELECT revision,"
        "(SELECT name FROM revisions WHERE navigator=?1 AND name IS NOT NULL ORDER BY revision DESC LIMIT 1),"
        "(SELECT prompt FROM revisions WHERE navigator=?1 AND prompt IS NOT NULL ORDER BY revision DESC LIMIT 1),"
        "(SELECT peers FROM revisions WHERE navigator=?1 AND peers IS NOT NULL ORDER BY revision DESC LIMIT 1) "
        "FROM revisions WHERE navigator=?1 ORDER BY revision DESC LIMIT 1");
    row.bind(1, id);
    if (!row.step()) throw std::invalid_argument("Unknown navigator");
    Config config{static_cast<int>(row.integer(0)), row.text(1), row.text(2), json::parse(row.text(3)).get<Strings>(), {}};
    Statement links(db, "SELECT flow,digest,owned FROM links WHERE navigator=? AND removed IS NULL ORDER BY position");
    links.bind(1, id);
    while (links.step()) config.links.push_back({links.text(0), links.text(1), links.integer(2) != 0});
    return config;
}

struct FlowCatalog {
    const std::string& workspace;
    const FlowStore& flows;
    json entries;
    std::set<std::string> users;
    std::map<std::string, std::vector<std::size_t>> owned;

    FlowCatalog(const std::string& workspace, const FlowStore& flows)
        : workspace(workspace), flows(flows), entries(flows.catalog(workspace).at("flows")) {
        for (std::size_t i = 0; i < entries.size(); ++i) {
            auto& flow = entries[i];
            flow.erase("inputs");
            if (flow.contains("navigatorId")) owned[flow.at("navigatorId").get<std::string>()].push_back(i);
            else users.insert(flow.at("id").get<std::string>());
        }
    }

    Strings linkedIds(const Config& config) const {
        Strings ids;
        for (const auto& link : config.links)
            if (!link.owned && users.contains(link.id)) ids.push_back(link.id);
        return ids;
    }

    std::vector<Link> snapshot(SessionDatabase& db, const std::string& navigator, const Strings& requested,
        const std::vector<Link>& previous);
};

std::size_t humanValidationCount(const json& definition) {
    std::size_t count = 0;
    for (const auto& stage : definition.at("stages"))
        for (const auto& node : stage)
            if (node.value("humanValidation", false) && node.value("humanValidationEnabled", true)) ++count;
    return count;
}

// FlowStore's etag covers the full definition, including live notification edits
// that do not advance its execution version. Never snapshot jobs or run outputs.
std::vector<Link> FlowCatalog::snapshot(SessionDatabase& db, const std::string& navigator, const Strings& requested,
    const std::vector<Link>& previous) {
    std::vector<Link> links;
    auto add = [&](const std::string& id, bool isOwned) {
        const auto definition = flows.definition(workspace, id);
        Link link{id, definition.at("etag").get<std::string>(), isOwned};
        if (!std::ranges::contains(previous, link))
            execute(db, "INSERT INTO definitions(digest,body) VALUES(?,?) ON CONFLICT(digest) DO NOTHING",
                link.digest, definition.at("flow").dump());
        links.push_back(std::move(link));
        return isOwned ? humanValidationCount(definition.at("flow")) : 0;
    };
    for (const auto& id : requested) {
        if (!users.contains(id)) throw std::invalid_argument("Choose an existing user flow to link");
        add(id, false);
    }
    for (const auto index : owned[navigator]) {
        auto& flow = entries[index];
        flow["humanValidationCount"] = add(flow.at("id").get<std::string>(), true);
    }
    return links;
}

// Null fields inherit the previous value. An explicit empty list is stored as []
// so removing the last peer is distinguishable from leaving peers untouched.
void append(SessionDatabase& db, const std::string& id, const Config& previous, const std::string& summary,
    const Config* edited = nullptr) {
    const auto& config = edited ? *edited : previous;
    const int revision = previous.revision + 1;
    execute(db, "INSERT INTO revisions(navigator,revision,at,summary,name,prompt,peers) "
        "VALUES(?,?,?,?,nullif(?,''),nullif(?,''),nullif(?,''))", id, revision, nowMs(), summary,
        config.name != previous.name ? config.name : "", config.prompt != previous.prompt ? config.prompt : "",
        revision == 1 || config.peers != previous.peers ? json(config.peers).dump() : "");
    if (!edited) return;
    // Keep each ordered link until the flow or its definition at that position changes.
    for (std::size_t i = 0; i < std::max(previous.links.size(), config.links.size()); ++i) {
        if (i < previous.links.size() && i < config.links.size() && previous.links[i] == config.links[i]) continue;
        if (i < previous.links.size())
            execute(db, "UPDATE links SET removed=? WHERE navigator=? AND position=? AND removed IS NULL", revision, id, i);
        if (i < config.links.size())
            execute(db, "INSERT INTO links(navigator,added,position,flow,digest,owned) VALUES(?,?,?,?,?,?)",
                id, revision, i, config.links[i].id, config.links[i].digest, config.links[i].owned);
    }
}

void note(SessionDatabase& db, const std::string& navigator, const json& request) {
    const auto session = optionalId(request, "sessionId");
    if (!session.empty()) requireVoyage(db, navigator, session);
    const auto id = optionalId(request, "id");
    const auto text = field(request, "text", MAX_TEXT, !id.empty());
    if (!text.empty()) validateMemoryText(text, "note", MAX_TEXT);
    if (id.empty()) {
        Statement count(db, "SELECT count(*) FROM memories WHERE navigator=? AND session IS nullif(?,'')");
        count.bind(1, navigator);
        count.bind(2, session);
        if (count.step() && count.integer(0) >= MAX_MEMORIES) throw std::invalid_argument("Too many memories");
        execute(db, "INSERT INTO memories(navigator,session,text) VALUES(?,nullif(?,''),?)", navigator, session, text);
        return;
    }
    Statement existing(db, "SELECT 1 FROM memories WHERE navigator=? AND session IS nullif(?,'') AND id=?");
    existing.bind(1, navigator);
    existing.bind(2, session);
    existing.bind(3, id);
    if (!existing.step()) throw std::invalid_argument("Unknown memory");
    if (text.empty()) execute(db, "DELETE FROM memories WHERE id=?", id);
    else execute(db, "UPDATE memories SET text=? WHERE id=?", text, id);
}

json memories(SessionDatabase& db, const std::string& id, const std::string& session) {
    Statement rows(db, "SELECT id,text FROM memories WHERE navigator=? AND session IS nullif(?,'') ORDER BY rowid");
    rows.bind(1, id);
    rows.bind(2, session);
    auto result = json::array();
    while (rows.step()) result.push_back({{"id", rows.text(0)}, {"text", rows.text(1)}});
    return result;
}

// Listener membership is an interval of revisions. A moving timer deadline is
// deliberately separate from the configuration shown in historical views.
void listen(SessionDatabase& db, const std::string& id, const Config& config, const json& request) {
    const auto& input = request.at("listener");
    const auto author = request.contains("addedBy") ? field(request, "addedBy") : "You";
    if (request.contains("addedBy") && (author != config.name || request.contains("requestId")))
        throw std::invalid_argument("Invalid listener author");
    const auto kind = field(input, "kind");
    const auto name = field(input, "name");
    const auto text = field(input, "text", MAX_TEXT);
    const auto target = optionalId(input, "targetSessionId");
    if (!target.empty()) requireVoyage(db, id, target);
    if (kind != "interval" && kind != "voyage" && kind != "webhook") throw std::invalid_argument("Unknown listener kind");
    if ((kind == "interval") != input.contains("minutes") || (kind == "voyage") != input.contains("sourceSessionId"))
        throw std::invalid_argument("Invalid listener settings");
    const auto minutes = kind == "interval" ? positive(input, "minutes", MAX_MINUTES) : 0;
    const auto source = optionalId(input, "sourceSessionId");
    if (!source.empty()) {
        Statement row(db, "SELECT navigator FROM voyages WHERE session=?");
        row.bind(1, source);
        if (!row.step() || !std::ranges::contains(config.peers, row.text(0)))
            throw std::invalid_argument("Choose a voyage of a linked conavigator");
    }
    Statement count(db, "SELECT count(*) FROM listeners WHERE navigator=? AND removed IS NULL");
    count.bind(1, id);
    if (count.step() && count.integer(0) >= MAX_LISTENERS) throw std::invalid_argument("Too many listeners");
    append(db, id, config, "Added listener: " + name);
    execute(db, "INSERT INTO listeners(navigator,added,kind,name,text,source,target,minutes,deadline,author) "
        "VALUES(?,?,?,?,?,?,?,?,nullif(?,0),?)", id, config.revision + 1, kind, name, text, source, target,
        minutes, minutes ? nowMs() + minutes * MINUTE_MS : 0, author);
}

json listeners(SessionDatabase& db, const std::string& id, int revision) {
    Statement rows(db, "SELECT id,kind,name,text,source,target,minutes,author FROM listeners "
        "WHERE navigator=? AND added<=? AND (removed IS NULL OR removed>?) ORDER BY rowid");
    rows.bind(1, id);
    rows.bind(2, revision);
    rows.bind(3, revision);
    auto result = json::array();
    while (rows.step()) {
        json listener = {{"id", rows.text(0)}, {"kind", rows.text(1)}, {"name", rows.text(2)},
            {"text", rows.text(3)}, {"addedBy", rows.text(7)}};
        if (!rows.text(4).empty()) listener["sourceSessionId"] = rows.text(4);
        if (!rows.text(5).empty()) listener["targetSessionId"] = rows.text(5);
        if (rows.integer(6)) listener["minutes"] = rows.integer(6);
        result.push_back(std::move(listener));
    }
    return result;
}

json history(SessionDatabase& db, const std::string& id) {
    Statement rows(db, "SELECT revision,at,summary,name,prompt,peers FROM revisions WHERE navigator=? ORDER BY revision");
    rows.bind(1, id);
    auto result = json::array();
    std::string name, prompt;
    json peers;
    while (rows.step()) {
        const int revision = static_cast<int>(rows.integer(0));
        if (const auto value = rows.text(3); !value.empty()) name = value;
        if (const auto value = rows.text(4); !value.empty()) prompt = value;
        if (const auto value = rows.text(5); !value.empty()) peers = json::parse(value);
        auto flows = json::array();
        Statement links(db, "SELECT flow,body,owned FROM links JOIN definitions USING(digest) "
            "WHERE navigator=?1 AND added<=?2 AND (removed IS NULL OR removed>?2) ORDER BY position");
        links.bind(1, id);
        links.bind(2, revision);
        while (links.step()) {
            auto definition = json::parse(links.text(1));
            flows.push_back({{"id", links.text(0)}, {"name", definition.at("name")}, {"definition", std::move(definition)}});
            if (links.integer(2)) flows.back()["navigatorId"] = id;
        }
        result.push_back({{"revision", revision}, {"at", rows.integer(1)}, {"summary", rows.text(2)},
            {"name", name}, {"prompt", prompt}, {"conavigatorIds", peers},
            {"listeners", listeners(db, id, revision)}, {"flows", std::move(flows)}});
    }
    return result;
}

json exchanges(SessionDatabase& db, const std::string& session) {
    Statement rows(db, "SELECT peer.navigator,peer.session,sender.navigator,m.text FROM messages m "
        "JOIN voyages sender ON sender.session=m.sender "
        "JOIN voyages peer ON peer.session=CASE WHEN m.sender=?1 THEN m.receiver ELSE m.sender END "
        "WHERE m.sender=?1 OR m.receiver=?1 ORDER BY m.rowid");
    rows.bind(1, session);
    auto result = json::array();
    std::map<std::string, std::size_t> index;
    while (rows.step()) {
        auto [it, inserted] = index.emplace(rows.text(1), result.size());
        if (inserted) result.push_back({{"navigatorId", rows.text(0)}, {"sessionId", rows.text(1)}, {"messages", json::array()}});
        result[it->second]["messages"].push_back({{"navigatorId", rows.text(2)}, {"text", rows.text(3)}});
    }
    return result;
}

json voyages(SessionDatabase& db, const std::string& id) {
    Statement rows(db, "SELECT session,title,source,updated,navigation FROM voyages WHERE navigator=? ORDER BY updated DESC,rowid DESC");
    rows.bind(1, id);
    auto result = json::array();
    while (rows.step()) {
        const auto session = rows.text(0);
        json voyage{{"sessionId", session}, {"title", rows.text(1)}, {"source", rows.text(2)},
            {"updatedAt", rows.integer(3)}, {"running", false}, {"turns", json::array()}, {"navigationTurns", json::array()},
            {"memories", memories(db, id, session)}, {"exchanges", exchanges(db, session)}};
        if (const auto navigation = rows.text(4); !navigation.empty()) voyage["navigationSessionId"] = navigation;
        Statement anchors(db, "SELECT anchor,revision,navigation FROM turns WHERE session=? ORDER BY rowid");
        anchors.bind(1, session);
        while (anchors.step()) {
            auto& turns = voyage[anchors.integer(2) ? "navigationTurns" : "turns"];
            turns.push_back({{"anchor", anchors.text(0)}, {"revision", anchors.integer(1)}});
        }
        result.push_back(std::move(voyage));
    }
    return result;
}
}

NavigatorStore::NavigatorStore(std::filesystem::path sessionsDirectory) : db(storage(sessionsDirectory)) {
    Transaction transaction(db);
    std::int64_t version;
    {
        Statement query(db, "PRAGMA user_version");
        if (!query.step() || query.integer(0) > 3) throw std::runtime_error("Unsupported navigator database format");
        version = query.integer(0);
    }
    if (version == 0) db.execute(R"(
        CREATE TABLE navigators(id TEXT PRIMARY KEY NOT NULL DEFAULT(lower(hex(randomblob(16)))), workspace TEXT NOT NULL);
        CREATE INDEX by_workspace ON navigators(workspace);
        CREATE TABLE revisions(navigator TEXT NOT NULL REFERENCES navigators, revision INTEGER NOT NULL,
            at INTEGER NOT NULL, summary TEXT NOT NULL, name TEXT, prompt TEXT, peers TEXT,
            PRIMARY KEY(navigator,revision));
        CREATE INDEX name_edits ON revisions(navigator,revision) WHERE name IS NOT NULL;
        CREATE INDEX prompt_edits ON revisions(navigator,revision) WHERE prompt IS NOT NULL;
        CREATE INDEX peer_edits ON revisions(navigator,revision) WHERE peers IS NOT NULL;
        CREATE TABLE definitions(digest TEXT PRIMARY KEY NOT NULL, body TEXT NOT NULL);
        CREATE TABLE links(navigator TEXT NOT NULL, added INTEGER NOT NULL, removed INTEGER,
            position INTEGER NOT NULL, flow TEXT NOT NULL, digest TEXT NOT NULL REFERENCES definitions,
            PRIMARY KEY(navigator,added,position), FOREIGN KEY(navigator,added) REFERENCES revisions,
            FOREIGN KEY(navigator,removed) REFERENCES revisions);
        CREATE UNIQUE INDEX active_links ON links(navigator,position) WHERE removed IS NULL;
        CREATE TABLE voyages(session TEXT PRIMARY KEY NOT NULL, navigator TEXT NOT NULL REFERENCES navigators,
            title TEXT NOT NULL, source TEXT NOT NULL, updated INTEGER NOT NULL, UNIQUE(navigator,session));
        CREATE TABLE memories(id TEXT PRIMARY KEY NOT NULL DEFAULT(lower(hex(randomblob(16)))),
            navigator TEXT NOT NULL REFERENCES navigators, session TEXT, text TEXT NOT NULL,
            FOREIGN KEY(navigator,session) REFERENCES voyages(navigator,session) ON DELETE CASCADE);
        CREATE INDEX memory_scope ON memories(navigator,session);
        CREATE TABLE listeners(id TEXT PRIMARY KEY NOT NULL DEFAULT(lower(hex(randomblob(16)))),
            navigator TEXT NOT NULL, added INTEGER NOT NULL, removed INTEGER, kind TEXT NOT NULL, name TEXT NOT NULL,
            text TEXT NOT NULL, source TEXT NOT NULL, target TEXT NOT NULL, minutes INTEGER NOT NULL, deadline INTEGER,
            author TEXT NOT NULL,
            FOREIGN KEY(navigator,added) REFERENCES revisions, FOREIGN KEY(navigator,removed) REFERENCES revisions);
        CREATE INDEX listener_versions ON listeners(navigator,added);
        CREATE INDEX timers ON listeners(deadline) WHERE deadline IS NOT NULL;
        CREATE TABLE messages(sender TEXT NOT NULL REFERENCES voyages ON DELETE CASCADE,
            receiver TEXT NOT NULL REFERENCES voyages ON DELETE CASCADE, text TEXT NOT NULL);
        CREATE INDEX sent ON messages(sender);
        CREATE INDEX received ON messages(receiver);
    )");
    if (version < 2) db.execute("ALTER TABLE links ADD COLUMN owned INTEGER NOT NULL DEFAULT 0");
    if (version < 3) {
        // Both journals can use the same anchor. Keep the voyage foreign key and the original turn order.
        if (version != 0) db.execute("ALTER TABLE turns RENAME TO discussion_turns");
        db.execute(R"(
            ALTER TABLE voyages ADD COLUMN navigation TEXT;
            CREATE UNIQUE INDEX navigation_sessions ON voyages(navigation) WHERE navigation IS NOT NULL;
            CREATE TABLE turns(navigator TEXT NOT NULL, session TEXT NOT NULL, navigation INTEGER NOT NULL,
                anchor TEXT NOT NULL, revision INTEGER NOT NULL, PRIMARY KEY(session,navigation,anchor),
                FOREIGN KEY(navigator,session) REFERENCES voyages(navigator,session) ON DELETE CASCADE,
                FOREIGN KEY(navigator,revision) REFERENCES revisions);
        )");
        if (version != 0) db.execute(R"(
            INSERT INTO turns(navigator,session,navigation,anchor,revision)
                SELECT navigator,session,0,anchor,revision FROM discussion_turns ORDER BY rowid;
            DROP TABLE discussion_turns;
        )");
        db.execute("PRAGMA user_version=3");
    }
    transaction.commit();
}

json NavigatorStore::state(const std::string& workspace, FlowStore& flows) {
    FlowCatalog catalog(workspace, flows);
    auto navigators = json::array();
    Transaction transaction(db);
    Statement rows(db, "SELECT id FROM navigators WHERE workspace=? ORDER BY rowid");
    rows.bind(1, workspace);
    while (rows.step()) {
        const auto id = rows.text(0);
        auto config = current(db, id);
        const auto flowIds = catalog.linkedIds(config);
        auto links = catalog.snapshot(db, id, flowIds, config.links);
        if (links != config.links) {
            const bool removed = links.size() < config.links.size();
            auto next = config;
            next.links = std::move(links);
            append(db, id, config, removed ? "Unlinked deleted flows" : "Updated flows", &next);
            ++config.revision;
        }
        auto revisions = history(db, id);
        navigators.push_back({{"id", id}, {"name", config.name}, {"prompt", config.prompt}, {"revision", config.revision},
            {"conavigatorIds", config.peers}, {"flowIds", flowIds}, {"listeners", revisions.back().at("listeners")},
            {"memories", memories(db, id, {})}, {"voyages", voyages(db, id)}, {"revisions", std::move(revisions)}});
    }
    transaction.commit();
    return {{"navigators", std::move(navigators)}, {"flows", std::move(catalog.entries)}};
}

std::string NavigatorStore::apply(const std::string& workspace, const json& request, FlowStore& flows) {
    const auto type = field(request, "type");
    if (type != "navigator.save" && type != "navigator.note" && type != "navigator.listen" && type != "navigator.unlisten")
        throw std::invalid_argument("Unknown navigator action");
    const bool create = type == "navigator.save" && !request.contains("navigatorId");
    Transaction transaction(db);
    std::string id;
    Config config;
    if (create) {
        if (workspace.empty() || request.contains("revision")) throw std::invalid_argument("Invalid new navigator");
        Statement insert(db, "INSERT INTO navigators(workspace) VALUES(?) RETURNING id");
        insert.bind(1, workspace);
        if (!insert.step()) throw std::runtime_error("Cannot create navigator");
        id = insert.text(0);
        insert.step();
    } else {
        id = field(request, "navigatorId");
        requireNavigator(db, workspace, id);
        if (type == "navigator.note") {
            note(db, id, request);
            transaction.commit();
            return id;
        }
        config = current(db, id);
        if (positive(request, "revision", std::numeric_limits<int>::max()) != config.revision)
            throw std::invalid_argument("Navigator changed. Refresh and try again.");
    }
    if (type == "navigator.save") {
        auto next = config;
        next.name = field(request, "name");
        next.prompt = field(request, "prompt", MAX_PROMPT);
        next.peers = ids(request, "conavigatorIds");
        for (const auto& peer : next.peers) {
            if (peer == id) throw std::invalid_argument("A navigator cannot link to itself");
            requireNavigator(db, workspace, peer);
        }
        FlowCatalog catalog(workspace, flows);
        next.links = catalog.snapshot(db, id, ids(request, "flowIds"), config.links);
        if (next != config) append(db, id, config, create ? "Created navigator" : "Updated navigator", &next);
        for (const auto& peer : config.peers) {
            if (std::ranges::contains(next.peers, peer)) continue;
            execute(db, "UPDATE listeners SET removed=? WHERE navigator=? AND removed IS NULL "
                "AND source IN (SELECT session FROM voyages WHERE navigator=?)", config.revision + 1, id, peer);
        }
    } else if (type == "navigator.listen") {
        if (!request.contains("listener")) throw std::invalid_argument("Missing listener");
        listen(db, id, config, request);
    } else {
        const auto listener = field(request, "id");
        Statement row(db, "SELECT name FROM listeners WHERE id=? AND navigator=? AND removed IS NULL");
        row.bind(1, listener);
        row.bind(2, id);
        if (!row.step()) throw std::invalid_argument("Unknown listener");
        append(db, id, config, "Removed listener: " + row.text(0));
        execute(db, "UPDATE listeners SET removed=?,deadline=NULL WHERE id=?", config.revision + 1, listener);
    }
    transaction.commit();
    return id;
}

void NavigatorStore::linkFlow(const std::string& workspace, const std::string& navigatorId,
    const std::string& flowId, FlowStore& flows) {
    Transaction transaction(db);
    requireNavigator(db, workspace, navigatorId);
    const auto config = current(db, navigatorId);
    FlowCatalog catalog(workspace, flows);
    auto ids = catalog.linkedIds(config);
    if (!std::ranges::contains(ids, flowId)) {
        if (ids.size() >= MAX_LINKS) throw std::invalid_argument("Too many linked flows");
        ids.push_back(flowId);
        auto next = config;
        next.links = catalog.snapshot(db, navigatorId, ids, config.links);
        append(db, navigatorId, config, "Linked user flow", &next);
    }
    transaction.commit();
}

std::string NavigatorStore::owner(const std::string& workspace, const std::string& sessionId) {
    Statement row(db, "SELECT navigator FROM voyages JOIN navigators ON id=navigator WHERE workspace=? AND session=?");
    row.bind(1, workspace);
    row.bind(2, sessionId);
    return row.step() ? row.text(0) : std::string{};
}

std::string NavigatorStore::workspaceFor(const std::string& sessionId) {
    Statement row(db, "SELECT workspace FROM voyages JOIN navigators ON id=navigator WHERE session=?1 OR navigation=?1");
    row.bind(1, sessionId);
    return row.step() ? row.text(0) : std::string{};
}

std::unordered_set<std::string> NavigatorStore::voyageSessionIds() {
    std::unordered_set<std::string> ids;
    Statement rows(db, "SELECT session FROM voyages");
    while (rows.step()) ids.insert(rows.text(0));
    return ids;
}

void NavigatorStore::bind(const std::string& workspace, const std::string& navigatorId, const std::string& sessionId,
    const std::string& title, const std::string& source) {
    requireNavigator(db, workspace, navigatorId);
    validate(sessionId, "session ID");
    if (!title.empty()) validate(title, "title", MAX_TEXT);
    validate(source, "source", MAX_TEXT);
    if (!workspaceFor(sessionId).empty()) throw std::invalid_argument("Voyage already bound");
    execute(db, "INSERT INTO voyages(session,navigator,title,source,updated) VALUES(?,?,?,?,?)",
        sessionId, navigatorId, title, source, nowMs());
}

void NavigatorStore::bindNavigation(const std::string& workspace, const std::string& voyageId,
    const std::string& navigationSessionId) {
    validate(navigationSessionId, "navigation session ID");
    if (owner(workspace, voyageId).empty()) throw std::invalid_argument("Unknown voyage");
    if (!navigationFor(voyageId).empty() || !workspaceFor(navigationSessionId).empty())
        throw std::invalid_argument("Navigation already bound");
    execute(db, "UPDATE voyages SET navigation=? WHERE session=?", navigationSessionId, voyageId);
}

std::string NavigatorStore::navigationFor(const std::string& voyageId) {
    Statement row(db, "SELECT navigation FROM voyages WHERE session=?");
    row.bind(1, voyageId);
    return row.step() ? row.text(0) : std::string{};
}

std::string NavigatorStore::discussionFor(const std::string& navigationSessionId) {
    Statement row(db, "SELECT session FROM voyages WHERE navigation=?");
    row.bind(1, navigationSessionId);
    return row.step() ? row.text(0) : std::string{};
}

std::set<std::string> NavigatorStore::navigationSessionIds() {
    Statement rows(db, "SELECT navigation FROM voyages WHERE navigation IS NOT NULL");
    std::set<std::string> result;
    while (rows.step()) result.insert(rows.text(0));
    return result;
}

void NavigatorStore::record(const std::string& workspace, const std::string& sessionId, const std::string& anchor, int revision) {
    validate(anchor, "turn anchor");
    const auto discussion = discussionFor(sessionId);
    const auto& voyage = discussion.empty() ? sessionId : discussion;
    const auto id = owner(workspace, voyage);
    if (id.empty() || revision < 1 || revision > current(db, id).revision)
        throw std::invalid_argument("Unknown voyage or navigator revision");
    Transaction transaction(db);
    execute(db, "INSERT INTO turns(navigator,session,navigation,anchor,revision) VALUES(?,?,?,?,?)",
        id, voyage, !discussion.empty(), anchor, revision);
    execute(db, "UPDATE voyages SET updated=? WHERE session=?", nowMs(), voyage);
    transaction.commit();
}

void NavigatorStore::retract(const std::string& sessionId, const std::string& anchor) {
    const auto discussion = discussionFor(sessionId);
    execute(db, "DELETE FROM turns WHERE session=? AND navigation=? AND anchor=?",
        discussion.empty() ? sessionId : discussion, !discussion.empty(), anchor);
}

void NavigatorStore::exchange(const std::string& workspace, const std::string& fromSessionId,
    const std::string& toSessionId, const std::string& text) {
    validate(text, "exchange message", MAX_TEXT);
    const auto from = owner(workspace, fromSessionId);
    const auto to = owner(workspace, toSessionId);
    if (from.empty() || to.empty() || from == to) throw std::invalid_argument("Invalid voyage exchange");
    if (!std::ranges::contains(current(db, from).peers, to)) throw std::invalid_argument("Unknown conavigator");
    execute(db, "INSERT INTO messages(sender,receiver,text) VALUES(?,?,?)", fromSessionId, toSessionId, text);
}

void NavigatorStore::renameVoyage(const std::string& sessionId, const std::string& title) {
    execute(db, "UPDATE voyages SET title=? WHERE session=?", title, sessionId);
}

void NavigatorStore::eraseVoyage(const std::string& sessionId) {
    Transaction transaction(db);
    if (sessionId.empty()) throw std::invalid_argument("Missing voyage ID");
    Statement active(db, "SELECT DISTINCT navigator FROM listeners WHERE removed IS NULL AND (source=?1 OR target=?1)");
    active.bind(1, sessionId);
    Strings affected;
    while (active.step()) affected.push_back(active.text(0));
    for (const auto& id : affected) {
        const auto config = current(db, id);
        append(db, id, config, "Removed listeners for deleted voyage");
        execute(db, "UPDATE listeners SET removed=?,deadline=NULL WHERE navigator=? AND removed IS NULL AND (source=? OR target=?)",
            config.revision + 1, id, sessionId, sessionId);
    }
    execute(db, "DELETE FROM voyages WHERE session=?", sessionId);
    transaction.commit();
}

std::optional<std::int64_t> NavigatorStore::nextDeadline() {
    Statement row(db, "SELECT deadline FROM listeners WHERE deadline IS NOT NULL ORDER BY deadline LIMIT 1");
    if (row.step()) return row.integer(0);
    return std::nullopt;
}

std::vector<std::pair<std::string, std::string>> NavigatorStore::due(std::int64_t now) {
    if (now < 0 || now > std::numeric_limits<std::int64_t>::max() - MAX_MINUTES * MINUTE_MS)
        throw std::invalid_argument("Invalid navigator timer timestamp");
    Transaction transaction(db);
    Statement rows(db, "SELECT workspace,listeners.id FROM listeners JOIN navigators ON navigators.id=navigator "
        "WHERE deadline<=? ORDER BY deadline,listeners.rowid");
    rows.bind(1, now);
    std::vector<std::pair<std::string, std::string>> result;
    while (rows.step()) result.emplace_back(rows.text(0), rows.text(1));
    // Coalesce missed ticks without shifting future deadlines on every wakeup.
    if (!result.empty()) execute(db, "UPDATE listeners SET deadline=?1+minutes*60000-((?1-deadline)%(minutes*60000)) WHERE deadline<=?1", now);
    transaction.commit();
    return result;
}
