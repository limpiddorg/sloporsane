#include "crewmate_store.hpp"
#include "../flows/flow_store.hpp"
#include "../mcp/config.hpp"
#include "../memory/memory_store.hpp"
#include <agent-runtime/tools/fs/version.hpp>
#include <algorithm>
#include <cctype>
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
constexpr int LOGBOOK_PAGE_SIZE = 50;
constexpr int MAX_RECENT_ROUTERS = 50;
constexpr std::int64_t MINUTE_MS = 60000;
constexpr int MAX_WAIT_TARGETS = 16, MAX_OBSERVATION_SECONDS = 86400, DEFAULT_OBSERVATION_SECONDS = 3600;

std::int64_t nowMs() {
    using namespace std::chrono;
    return duration_cast<milliseconds>(system_clock::now().time_since_epoch()).count();
}

// Keep an existing database and its WAL together. Never silently shadow an older
// catalog, even if its path is a dangling symlink or has invalid permissions.
constexpr auto DATABASE = "crewmates.sqlite";
std::optional<std::filesystem::path> existingStorage(const std::filesystem::path& directory) {
    namespace fs = std::filesystem;
    const auto current = directory / DATABASE;
    const auto legacy = directory / "navigators.sqlite";
    if (fs::exists(fs::symlink_status(legacy))) {
        if (fs::exists(fs::symlink_status(current)))
            throw std::runtime_error("Ambiguous Crewmate storage: both crewmates.sqlite and navigators.sqlite exist");
        return legacy;
    }
    if (fs::exists(fs::symlink_status(current))) return current;
    return std::nullopt;
}

std::filesystem::path storage(const std::filesystem::path& directory) {
    std::filesystem::create_directories(directory);
    auto path = existingStorage(directory);
    if (!path) {
        path = directory / DATABASE;
        // SQLite inherits this mode for its WAL and shared memory files.
        const int fd = ::open(path->c_str(), O_CREAT | O_EXCL | O_RDWR | O_CLOEXEC | O_NOFOLLOW, 0600);
        if (fd >= 0) ::close(fd);
        else if (errno != EEXIST) throw std::runtime_error("Cannot create crewmate storage");
    }
    struct stat status{};
    if (::lstat(path->c_str(), &status) != 0 || !S_ISREG(status.st_mode) || status.st_nlink != 1 ||
        status.st_uid != ::geteuid() || (status.st_mode & 0777) != 0600)
        throw std::runtime_error("Crewmate storage must be an owner-only regular file");
    return *path;
}

// Preserve the v6 CHECK constraint on conversation kind.
// Only the SQLite boundary uses its historical names, never the API or model context.
std::string_view storedKind(std::string_view kind) {
    return kind == "dive" ? "voyage" : kind;
}

std::string publicKind(std::string kind) {
    return kind == "voyage" ? "dive" : kind;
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

std::string logExcerpt(const json& entry) {
    const auto it = entry.find("text");
    if (it == entry.end() || !it->is_string()) throw std::invalid_argument("Expected text for Logbook");
    const auto& text = it->get_ref<const std::string&>();
    if (text.size() <= MAX_TEXT) return text;
    auto end = MAX_TEXT - 3;
    while (end && (static_cast<unsigned char>(text[end]) & 0xC0) == 0x80) --end;
    return text.substr(0, end) + "...";
}

std::string lifecycleStatus(std::string action) {
    std::ranges::transform(action, action.begin(), [](unsigned char ch) { return std::tolower(ch); });
    if (action == "completed" || action == "paused" || action == "failed" || action == "stopped") return action;
    if (action == "awaiting validation") return "validation";
    if (action == "cancelled") return "stopped";
    if (action == "waiting for input" || action == "waiting for you") return "waiting";
    return {};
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

void requireCrewmate(SessionDatabase& db, const std::string& workspace, const std::string& id) {
    Statement query(db, "SELECT deleted FROM navigators WHERE workspace=? AND id=?");
    query.bind(1, workspace);
    query.bind(2, id);
    if (!query.step()) throw std::invalid_argument("Unknown crewmate");
    if (query.integer(0)) throw std::invalid_argument("Crewmate has been deleted");
}

void requireBinding(SessionDatabase& db, const std::string& crewmate, const std::string& session, const std::string& kind) {
    Statement query(db, "SELECT 1 FROM voyages WHERE navigator=? AND session=? AND kind=?");
    query.bind(1, crewmate);
    query.bind(2, session);
    query.bind(3, storedKind(kind));
    if (!query.step()) throw std::invalid_argument("Unknown " + kind + " for this crewmate");
}

void bindWebhookConversation(Statement& query, const WebhookEvent& event) {
    query.bind(1, event.crewmateId);
    query.bind(2, event.account);
    query.bind(3, event.source);
    // Keep component boundaries even when an external ID contains separators.
    query.bind(4, json(event.conversation).dump());
}

std::int64_t eventSequence(SessionDatabase& db, const std::string& crewmate, const std::string& eventId) {
    Statement row(db, "SELECT seq FROM logbook WHERE navigator=? AND id=?");
    row.bind(1, crewmate);
    row.bind(2, eventId);
    if (!row.step()) throw std::invalid_argument("Unknown Logbook event for this crewmate");
    return row.integer(0);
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
    if (!row.step()) throw std::invalid_argument("Unknown crewmate");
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
            if (flow.contains("crewmateId")) owned[flow.at("crewmateId").get<std::string>()].push_back(i);
            else users.insert(flow.at("id").get<std::string>());
        }
    }

    Strings linkedIds(const Config& config) const {
        Strings ids;
        for (const auto& link : config.links)
            if (!link.owned && users.contains(link.id)) ids.push_back(link.id);
        return ids;
    }

    std::vector<Link> snapshot(SessionDatabase& db, const std::string& crewmate, const Strings& requested,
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
std::vector<Link> FlowCatalog::snapshot(SessionDatabase& db, const std::string& crewmate, const Strings& requested,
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
    for (const auto index : owned[crewmate]) {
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

void removePeerListeners(SessionDatabase& db, const std::string& id, int revision, const std::string& peer) {
    execute(db, "UPDATE listeners SET removed=? WHERE navigator=? AND removed IS NULL "
        "AND source IN (SELECT session FROM voyages WHERE navigator=?)", revision, id, peer);
}

void beginDeletion(SessionDatabase& db, const std::string& workspace, const std::string& id, const Config& config) {
    execute(db, "UPDATE navigators SET deleted=1 WHERE id=?", id);
    execute(db, "UPDATE listeners SET deadline=NULL WHERE navigator=?", id);
    execute(db, "DELETE FROM dive_observations WHERE observer IN (SELECT session FROM voyages WHERE navigator=?)", id);
    execute(db, "DELETE FROM dive_events WHERE observer IN (SELECT session FROM voyages WHERE navigator=?)", id);

    // Keep only the survivor's foreign key. Its eventual deletion will cascade to the shared history.
    execute(db, "UPDATE messages SET peer_session=sender,peer_id=?1,peer_name=?2,sender=NULL "
        "WHERE receiver IS NOT NULL AND sender IN (SELECT session FROM voyages WHERE navigator=?1)", id, config.name);
    execute(db, "UPDATE messages SET peer_session=receiver,peer_id=?1,peer_name=?2,receiver=NULL "
        "WHERE sender IS NOT NULL AND receiver IN (SELECT session FROM voyages WHERE navigator=?1)", id, config.name);

    // Links are directional. Advance each affected peer's revision so a stale save cannot restore the link.
    Statement peers(db, "SELECT id FROM navigators WHERE workspace=? AND deleted=0");
    peers.bind(1, workspace);
    while (peers.step()) {
        const auto peer = peers.text(0);
        const auto previous = current(db, peer);
        auto updated = previous;
        if (!std::erase(updated.peers, id)) continue;
        append(db, peer, previous, "Unlinked deleted Co-Crewmate", &updated);
        removePeerListeners(db, peer, previous.revision + 1, id);
    }
}

std::optional<std::string> note(SessionDatabase& db, const std::string& crewmate, const json& request) {
    const auto session = optionalId(request, "sessionId");
    if (!session.empty()) requireBinding(db, crewmate, session, "dive");
    const auto id = optionalId(request, "id");
    const auto text = field(request, "text", MAX_TEXT, !id.empty());
    if (!text.empty()) validateMemoryText(text, "note", MAX_TEXT);
    if (id.empty()) {
        Statement count(db, "SELECT count(*) FROM memories WHERE navigator=? AND session IS nullif(?,'')");
        count.bind(1, crewmate);
        count.bind(2, session);
        if (count.step() && count.integer(0) >= MAX_MEMORIES) throw std::invalid_argument("Too many memories");
        execute(db, "INSERT INTO memories(navigator,session,text) VALUES(?,nullif(?,''),?)", crewmate, session, text);
        return std::nullopt;
    }
    Statement existing(db, "SELECT text FROM memories WHERE navigator=? AND session IS nullif(?,'') AND id=?");
    existing.bind(1, crewmate);
    existing.bind(2, session);
    existing.bind(3, id);
    if (!existing.step()) throw std::invalid_argument("Unknown memory");
    if (text.empty()) {
        execute(db, "DELETE FROM memories WHERE id=?", id);
        return std::nullopt;
    }
    auto before = existing.text(0);
    execute(db, "UPDATE memories SET text=? WHERE id=?", text, id);
    return before;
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
    if (!target.empty()) requireBinding(db, id, target, "dive");
    if (kind != "interval" && kind != "dive" && kind != "webhook") throw std::invalid_argument("Unknown listener kind");
    if ((kind == "interval") != input.contains("minutes") || (kind == "dive") != input.contains("sourceSessionId"))
        throw std::invalid_argument("Invalid listener settings");
    const auto minutes = kind == "interval" ? positive(input, "minutes", MAX_MINUTES) : 0;
    const auto source = optionalId(input, "sourceSessionId");
    if (!source.empty()) {
        Statement row(db, "SELECT navigator FROM voyages WHERE session=? AND kind='voyage'");
        row.bind(1, source);
        if (!row.step() || !std::ranges::contains(config.peers, row.text(0)))
            throw std::invalid_argument("Choose a dive of a linked Co-Crewmate");
    }
    Statement count(db, "SELECT count(*) FROM listeners WHERE navigator=? AND removed IS NULL");
    count.bind(1, id);
    if (count.step() && count.integer(0) >= MAX_LISTENERS) throw std::invalid_argument("Too many listeners");
    append(db, id, config, "Added listener: " + name);
    execute(db, "INSERT INTO listeners(navigator,added,kind,name,text,source,target,minutes,deadline,author) "
        "VALUES(?,?,?,?,?,?,?,?,nullif(?,0),?)", id, config.revision + 1, storedKind(kind), name, text, source, target,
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
        json listener = {{"id", rows.text(0)}, {"kind", publicKind(rows.text(1))}, {"name", rows.text(2)},
            {"text", rows.text(3)}, {"addedBy", rows.text(7)}};
        if (!rows.text(4).empty()) listener["sourceSessionId"] = rows.text(4);
        if (!rows.text(5).empty()) listener["targetSessionId"] = rows.text(5);
        if (rows.integer(6)) listener["minutes"] = rows.integer(6);
        result.push_back(std::move(listener));
    }
    return result;
}

// Only rewrite complete system labels. Listener summaries include a user-supplied name.
std::string publicSummary(std::string summary) {
    if (summary == "Created navigator") return "Created crewmate";
    if (summary == "Updated navigator") return "Updated crewmate";
    if (summary == "Deleted navigator") return "Deleted crewmate";
    if (summary == "Unlinked deleted conavigator") return "Unlinked deleted Co-Crewmate";
    if (summary == "Removed listeners for deleted voyage") return "Removed listeners for deleted dive";
    return summary;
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
            if (links.integer(2)) flows.back()["crewmateId"] = id;
        }
        result.push_back({{"revision", revision}, {"at", rows.integer(1)}, {"summary", publicSummary(rows.text(2))},
            {"name", name}, {"prompt", prompt}, {"cocrewmateIds", peers},
            {"listeners", listeners(db, id, revision)}, {"flows", std::move(flows)}});
    }
    return result;
}

json exchanges(SessionDatabase& db, const std::string& session) {
    Statement rows(db, "SELECT coalesce(peer.navigator,m.peer_id),coalesce(peer.session,m.peer_session),"
        "coalesce(sender.navigator,m.peer_id),m.text,m.peer_name FROM messages m "
        "LEFT JOIN voyages sender ON sender.session=m.sender "
        "LEFT JOIN voyages peer ON peer.session=CASE WHEN m.sender=?1 THEN m.receiver ELSE m.sender END "
        "WHERE m.sender=?1 OR m.receiver=?1 ORDER BY m.rowid");
    rows.bind(1, session);
    auto result = json::array();
    std::map<std::string, std::size_t> index;
    while (rows.step()) {
        auto [it, inserted] = index.emplace(rows.text(1), result.size());
        if (inserted) {
            result.push_back({{"crewmateId", rows.text(0)}, {"sessionId", rows.text(1)}, {"messages", json::array()}});
            if (const auto name = rows.text(4); !name.empty()) result.back()["peerName"] = name;
        }
        result[it->second]["messages"].push_back({{"crewmateId", rows.text(2)}, {"text", rows.text(3)}});
    }
    return result;
}

// A listener can have the same name as a share. Verify the routing receipt
// by ID even if it is outside the visible Logbook page or the router is gone.
void projectShareSource(SessionDatabase& db, const std::string& owner, json& item,
    const std::string& routing, const std::string& receipt) {
    constexpr std::string_view PREFIX = "Co-navigator: ";
    auto& source = item.at("source").get_ref<std::string&>();
    if (routing.empty() || receipt.empty() || !source.starts_with(PREFIX)) return;
    Statement row(db, "SELECT 1 FROM logbook WHERE id=? AND navigator=? AND routing=? AND source=? "
        "AND action='Received message' AND trigger_id IS NULL AND session IS NULL AND voyage IS NULL");
    row.bind(1, receipt);
    row.bind(2, owner);
    row.bind(3, routing);
    row.bind(4, source);
    if (row.step()) source.replace(0, PREFIX.size(), "Co-Crewmate: ");
}

// The validation event and pause_reason are committed together. Its unique ID
// survives unrelated Logbook entries, pagination, restarts and ordinary replies.
std::string validationEvent(SessionDatabase& db, const std::string& session) {
    Statement row(db, "SELECT id FROM logbook WHERE voyage=? AND lower(action)='awaiting validation' ORDER BY seq DESC LIMIT 1");
    row.bind(1, session);
    return row.step() ? row.text(0) : "legacy:" + session;
}

json conversations(SessionDatabase& db, const std::string& id, const std::string& kind, const std::string& routingId = {}) {
    // Binding order survives clock ties and dives predating the Logbook. Resolve the
    // launch event independently of the visible page, never from subsequent activity.
    const bool specificRouter = kind == "routing" && !routingId.empty();
    const char* query = R"(
        SELECT v.session,v.title,v.source,v.updated,v.navigation,v.status,launch.text,launch.at,
            (SELECT json_group_array(session ORDER BY session) FROM subscriptions WHERE voyage=v.session),
            v.pause_reason,launch.routing,
            CASE WHEN launch.action IN ('Created dive','Created voyage') AND launch.source=v.source
                AND launch.trigger_id IS NULL AND launch.session IS NULL THEN launch.parent END,
            EXISTS(SELECT 1 FROM dive_follow_ups WHERE session=v.session)
        FROM voyages v LEFT JOIN logbook launch ON launch.seq=(
            SELECT seq FROM logbook WHERE voyage=v.session AND navigator=v.navigator
                AND action IN ('Created dive','Created voyage','Received message') ORDER BY seq LIMIT 1)
        WHERE v.navigator=? AND v.kind=? ORDER BY v.rowid DESC
    )";
    if (specificRouter)
        query = "SELECT session,title,source,updated,navigation,status FROM voyages WHERE navigator=? AND kind=? AND session=?";
    else if (kind != "dive")
        query = "SELECT session,title,source,updated,navigation,status FROM voyages WHERE navigator=? AND kind=? "
            "ORDER BY updated DESC,rowid DESC LIMIT ?";
    Statement rows(db, query);
    rows.bind(1, id);
    rows.bind(2, storedKind(kind));
    if (specificRouter) rows.bind(3, routingId);
    else if (kind != "dive") rows.bind(3, kind == "routing" ? MAX_RECENT_ROUTERS : -1);
    auto result = json::array();
    while (rows.step()) {
        if (kind == "routing" && rows.text(5) != "idle" && rows.text(5) != "waiting") continue;
        const auto session = rows.text(0);
        json dive{{"sessionId", session}, {"title", rows.text(1)}, {"source", rows.text(2)},
            {"updatedAt", rows.integer(3)}, {"running", false}, {"turns", json::array()}, {"navigationTurns", json::array()},
            {"memories", kind == "dive" ? memories(db, id, session) : json::array()},
            {"exchanges", kind == "dive" ? exchanges(db, session) : json::array()}};
        if (kind == "dive") {
            projectShareSource(db, id, dive, rows.text(10), rows.text(11));
            dive["status"] = rows.text(5);
            dive["running"] = dive.at("status") == "running";
            if (dive.at("status") == "completed") dive["followUpAllowed"] = rows.integer(12) != 0;
            const auto reason = rows.text(9);
            if (reason == "validation" && dive.at("status") != "completed") dive["validationId"] = validationEvent(db, session);
            if (!reason.empty() && dive.at("status") == "paused") dive["pauseReason"] = reason;
            if (const auto objective = rows.text(6); !objective.empty()) dive["objective"] = objective;
            if (const auto launchedAt = rows.integer(7); launchedAt > 0) dive["launchedAt"] = launchedAt;
            dive["sessionIds"] = json::parse(rows.text(8));
        }
        if (const auto navigation = rows.text(4); !navigation.empty()) dive["navigationSessionId"] = navigation;
        Statement anchors(db, "SELECT anchor,revision,navigation FROM turns WHERE session=? ORDER BY rowid");
        anchors.bind(1, session);
        while (anchors.step()) {
            auto& turns = dive[anchors.integer(2) ? "navigationTurns" : "turns"];
            turns.push_back({{"anchor", anchors.text(0)}, {"revision", anchors.integer(1)}});
        }
        result.push_back(std::move(dive));
    }
    return result;
}
}

bool CrewmateStore::exists(const std::filesystem::path& directory) {
    return existingStorage(directory).has_value();
}

CrewmateStore::CrewmateStore(std::filesystem::path sessionsDirectory) : db(storage(sessionsDirectory)) {
    Transaction transaction(db);
    std::int64_t version;
    {
        Statement query(db, "PRAGMA user_version");
        if (!query.step() || query.integer(0) > 7) throw std::runtime_error("Unsupported crewmate database format");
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
    )");
    if (version < 2) db.execute("ALTER TABLE links ADD COLUMN owned INTEGER NOT NULL DEFAULT 0");
    if (version < 3) {
        // Both journals can use the same anchor. Keep the dive foreign key and the original turn order.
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
    }
    if (version < 4) db.execute(R"(
        ALTER TABLE voyages ADD COLUMN kind TEXT NOT NULL DEFAULT 'voyage' CHECK(kind IN ('voyage','session','routing'));
        ALTER TABLE voyages ADD COLUMN status TEXT NOT NULL DEFAULT 'idle';
        CREATE INDEX conversation_order ON voyages(navigator,kind,updated);
        CREATE TABLE logbook(seq INTEGER PRIMARY KEY, id TEXT UNIQUE NOT NULL DEFAULT(lower(hex(randomblob(16)))),
            navigator TEXT NOT NULL REFERENCES navigators, at INTEGER NOT NULL,
            source TEXT NOT NULL, action TEXT NOT NULL, text TEXT NOT NULL,
            session TEXT, voyage TEXT, routing TEXT, trigger_id TEXT REFERENCES listeners, parent TEXT REFERENCES logbook(id));
        CREATE INDEX logbook_page ON logbook(navigator,seq);
        CREATE INDEX session_events ON logbook(session,seq) WHERE session IS NOT NULL;
        CREATE INDEX voyage_events ON logbook(voyage,seq) WHERE voyage IS NOT NULL;
        CREATE INDEX routing_events ON logbook(routing,seq) WHERE routing IS NOT NULL;
        CREATE TABLE subscriptions(voyage TEXT NOT NULL REFERENCES voyages ON DELETE CASCADE,
            session TEXT NOT NULL REFERENCES voyages ON DELETE CASCADE, PRIMARY KEY(voyage,session));
        CREATE INDEX by_subscriber ON subscriptions(session);
    )");
    if (version < 5) db.execute(R"(
        ALTER TABLE navigators ADD COLUMN deleted INTEGER NOT NULL DEFAULT 0;
    )");
    if (version < 6) db.execute(R"(
        ALTER TABLE voyages ADD COLUMN pause_reason TEXT;
    )");
    // One row per source, grouped by observer and subscription. A listen uses its
    // source ID as the subscription key; the single outstanding wait uses ''.
    // Keep the last states so a late transition cannot rewrite a timeout snapshot.
    db.execute(R"(
        CREATE TABLE IF NOT EXISTS dive_observations(
            observer TEXT NOT NULL REFERENCES voyages ON DELETE CASCADE,
            subscription TEXT NOT NULL, source TEXT NOT NULL REFERENCES voyages ON DELETE CASCADE,
            desired TEXT NOT NULL, mode TEXT NOT NULL, deadline INTEGER NOT NULL, status TEXT NOT NULL,
            PRIMARY KEY(observer,subscription,source));
        CREATE INDEX IF NOT EXISTS observation_source ON dive_observations(source);
        CREATE INDEX IF NOT EXISTS observation_deadline ON dive_observations(deadline);
        CREATE TABLE IF NOT EXISTS dive_events(
            observer TEXT NOT NULL REFERENCES voyages ON DELETE CASCADE,
            subscription TEXT NOT NULL, payload TEXT NOT NULL);
        CREATE INDEX IF NOT EXISTS event_observer ON dive_events(observer,subscription);
        CREATE TABLE IF NOT EXISTS dive_observed_turns(
            source TEXT NOT NULL REFERENCES voyages ON DELETE CASCADE,
            turn TEXT NOT NULL, PRIMARY KEY(source,turn));
    )");
    if (version < 7) {
        db.execute(R"(
            CREATE TABLE shared_messages(sender TEXT REFERENCES voyages ON DELETE CASCADE,
                receiver TEXT REFERENCES voyages ON DELETE CASCADE, text TEXT NOT NULL,
                peer_session TEXT, peer_id TEXT, peer_name TEXT, CHECK(sender IS NOT NULL OR receiver IS NOT NULL));
        )");
        if (version != 0) db.execute(R"(
            INSERT INTO shared_messages(sender,receiver,text) SELECT sender,receiver,text FROM messages ORDER BY rowid;
            DROP TABLE messages;
        )");
        db.execute(R"(
            ALTER TABLE shared_messages RENAME TO messages;
            CREATE INDEX sent ON messages(sender);
            CREATE INDEX received ON messages(receiver);
            PRAGMA user_version=7;
        )");
        // Earlier logical deletions still have both sides of their exchanges bound.
        for (const auto& [workspace, id] : pendingDeletions()) beginDeletion(db, workspace, id, current(db, id));
    }
    // Keep existing v7 catalogs readable in place. Only direct turns sent after completion
    // qualify. Never infer consent from historical messages or Logbook entries.
    db.execute(R"(
        CREATE TABLE IF NOT EXISTS dive_follow_ups(
            session TEXT NOT NULL REFERENCES voyages ON DELETE CASCADE,
            anchor TEXT NOT NULL, PRIMARY KEY(session,anchor));
    )");
    // Live restrictions are independent of historical profile revisions.
    db.execute(R"(
        CREATE TABLE IF NOT EXISTS disabled_mcps(
            navigator TEXT NOT NULL REFERENCES navigators ON DELETE CASCADE,
            server TEXT NOT NULL, PRIMARY KEY(navigator,server)) WITHOUT ROWID;
    )");
    // Routing sessions are disposable and never resumed. Keep accepted delivery IDs and
    // assigned dives across restarts, but release claims left by interrupted routers.
    db.execute(R"(
        CREATE TABLE IF NOT EXISTS webhook_receipts(
            navigator TEXT NOT NULL REFERENCES navigators ON DELETE CASCADE,
            account TEXT NOT NULL, source TEXT NOT NULL, event TEXT NOT NULL,
            conversation TEXT, routing TEXT REFERENCES voyages ON DELETE SET NULL,
            PRIMARY KEY(navigator,account,source,event)) WITHOUT ROWID;
        CREATE UNIQUE INDEX IF NOT EXISTS webhook_active ON webhook_receipts(navigator,account,source,conversation)
            WHERE routing IS NOT NULL;
        CREATE UNIQUE INDEX IF NOT EXISTS webhook_router ON webhook_receipts(routing) WHERE routing IS NOT NULL;
        UPDATE webhook_receipts SET routing=NULL,conversation=NULL WHERE routing IS NOT NULL;
        CREATE TABLE IF NOT EXISTS webhook_bindings(
            navigator TEXT NOT NULL, account TEXT NOT NULL, source TEXT NOT NULL, conversation TEXT NOT NULL,
            dive TEXT NOT NULL, PRIMARY KEY(navigator,account,source,conversation),
            FOREIGN KEY(navigator,dive) REFERENCES voyages(navigator,session) ON DELETE CASCADE) WITHOUT ROWID;
        CREATE INDEX IF NOT EXISTS webhook_dive ON webhook_bindings(navigator,dive);
    )");
    // Nothing is running at startup. Recovery marks only successfully resumed turns active.
    // Preserve completed objectives, including those recorded by earlier versions.
    db.execute(R"(
        UPDATE voyages SET status='paused',
            pause_reason=CASE WHEN pause_reason='validation' THEN pause_reason
                WHEN status IN ('running','stopped','cancelled','failed','waiting') THEN 'interrupted' END
        WHERE kind='voyage' AND status NOT IN ('completed','paused');
    )");
    transaction.commit();
}

json CrewmateStore::state(const std::string& workspace, FlowStore& flows, const std::string& routingId) {
    FlowCatalog catalog(workspace, flows);
    auto crewmates = json::array();
    Transaction transaction(db);
    Statement rows(db, "SELECT id FROM navigators WHERE workspace=? AND deleted=0 ORDER BY rowid");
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
        Strings disabledMcps;
        Statement disabled(db, "SELECT server FROM disabled_mcps WHERE navigator=? ORDER BY server");
        disabled.bind(1, id);
        while (disabled.step()) disabledMcps.push_back(disabled.text(0));
        crewmates.push_back({{"id", id}, {"name", config.name}, {"prompt", config.prompt}, {"revision", config.revision},
            {"cocrewmateIds", config.peers}, {"flowIds", flowIds}, {"listeners", revisions.back().at("listeners")},
            {"disabledMcps", std::move(disabledMcps)},
            {"memories", memories(db, id, {})}, {"dives", conversations(db, id, "dive")},
            {"sessions", conversations(db, id, "session")}, {"routing", conversations(db, id, "routing", routingId)},
            {"logbook", logbook(workspace, id)}, {"revisions", std::move(revisions)}});
    }
    transaction.commit();
    return {{"crewmates", std::move(crewmates)}, {"flows", std::move(catalog.entries)}};
}

std::optional<std::string> CrewmateStore::applyNote(const std::string& workspace, const json& request) {
    Transaction transaction(db);
    const auto id = field(request, "crewmateId");
    requireCrewmate(db, workspace, id);
    auto before = note(db, id, request);
    transaction.commit();
    return before;
}

std::string CrewmateStore::apply(const std::string& workspace, const json& request, FlowStore& flows) {
    const auto type = field(request, "type");
    if (type == "crewmate.note") {
        applyNote(workspace, request);
        return request.at("crewmateId");
    }
    if (type == "crewmate.mcps") {
        const auto id = field(request, "crewmateId");
        const auto server = field(request, "server");
        mcp::validateServerName(server);
        if (!request.contains("enabled") || !request.at("enabled").is_boolean())
            throw std::invalid_argument("Expected boolean for enabled");
        Transaction transaction(db);
        requireCrewmate(db, workspace, id);
        if (request.at("enabled").get<bool>())
            execute(db, "DELETE FROM disabled_mcps WHERE navigator=? AND server=?", id, server);
        else
            execute(db, "INSERT OR IGNORE INTO disabled_mcps(navigator,server) VALUES(?,?)", id, server);
        transaction.commit();
        return id;
    }
    if (type != "crewmate.save" && type != "crewmate.listen" && type != "crewmate.unlisten" &&
        type != "crewmate.delete")
        throw std::invalid_argument("Unknown crewmate action");
    const bool create = type == "crewmate.save" && !request.contains("crewmateId");
    Transaction transaction(db);
    std::string id;
    Config config;
    if (create) {
        if (workspace.empty() || request.contains("revision")) throw std::invalid_argument("Invalid new crewmate");
        Statement insert(db, "INSERT INTO navigators(workspace) VALUES(?) RETURNING id");
        insert.bind(1, workspace);
        if (!insert.step()) throw std::runtime_error("Cannot create crewmate");
        id = insert.text(0);
        insert.step();
    } else {
        id = field(request, "crewmateId");
        requireCrewmate(db, workspace, id);
        config = current(db, id);
        if (positive(request, "revision", std::numeric_limits<int>::max()) != config.revision)
            throw std::invalid_argument("Crewmate changed. Refresh and try again.");
    }
    if (type == "crewmate.save") {
        auto next = config;
        next.name = field(request, "name");
        next.prompt = field(request, "prompt", MAX_PROMPT);
        next.peers = ids(request, "cocrewmateIds");
        for (const auto& peer : next.peers) {
            if (peer == id) throw std::invalid_argument("A crewmate cannot link to itself");
            requireCrewmate(db, workspace, peer);
        }
        FlowCatalog catalog(workspace, flows);
        next.links = catalog.snapshot(db, id, ids(request, "flowIds"), config.links);
        if (next != config) append(db, id, config, create ? "Created crewmate" : "Updated crewmate", &next);
        for (const auto& peer : config.peers) {
            if (std::ranges::contains(next.peers, peer)) continue;
            removePeerListeners(db, id, config.revision + 1, peer);
        }
    } else if (type == "crewmate.delete") {
        beginDeletion(db, workspace, id, config);
    } else if (type == "crewmate.listen") {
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

void CrewmateStore::linkFlow(const std::string& workspace, const std::string& crewmateId,
    const std::string& flowId, FlowStore& flows) {
    Transaction transaction(db);
    requireCrewmate(db, workspace, crewmateId);
    const auto config = current(db, crewmateId);
    FlowCatalog catalog(workspace, flows);
    auto ids = catalog.linkedIds(config);
    if (!std::ranges::contains(ids, flowId)) {
        if (ids.size() >= MAX_LINKS) throw std::invalid_argument("Too many linked flows");
        ids.push_back(flowId);
        auto next = config;
        next.links = catalog.snapshot(db, crewmateId, ids, config.links);
        append(db, crewmateId, config, "Linked user flow", &next);
    }
    transaction.commit();
}

void CrewmateStore::requireActive(const std::string& workspace, const std::string& id) {
    requireCrewmate(db, workspace, id);
}

bool CrewmateStore::isActive(const std::string& id) {
    Statement row(db, "SELECT 1 FROM navigators WHERE id=? AND deleted=0");
    row.bind(1, id);
    return row.step();
}

bool CrewmateStore::isDeleted(const std::string& id) {
    Statement row(db, "SELECT deleted FROM navigators WHERE id=?");
    row.bind(1, id);
    return row.step() && row.integer(0) != 0;
}

std::vector<std::pair<std::string, std::string>> CrewmateStore::pendingDeletions() {
    Statement rows(db, "SELECT workspace,id FROM navigators WHERE deleted=1 ORDER BY rowid");
    std::vector<std::pair<std::string, std::string>> result;
    while (rows.step()) result.emplace_back(rows.text(0), rows.text(1));
    return result;
}

std::set<std::string> CrewmateStore::ownedSessions(const std::string& id) {
    Statement rows(db, "SELECT session,navigation FROM voyages WHERE navigator=?");
    rows.bind(1, id);
    std::set<std::string> result;
    while (rows.step()) {
        result.insert(rows.text(0));
        if (const auto navigation = rows.text(1); !navigation.empty()) result.insert(navigation);
    }
    return result;
}

void CrewmateStore::finishDeletion(const std::string& id) {
    Transaction transaction(db);
    if (!isDeleted(id)) return;
    execute(db, "DELETE FROM logbook WHERE navigator=?", id);
    execute(db, "DELETE FROM listeners WHERE navigator=?", id);
    execute(db, "DELETE FROM memories WHERE navigator=?", id);
    // Turns, follow-ups, subscriptions and exchanges without a surviving participant cascade here.
    execute(db, "DELETE FROM voyages WHERE navigator=?", id);
    execute(db, "DELETE FROM links WHERE navigator=?", id);
    execute(db, "DELETE FROM definitions WHERE digest NOT IN (SELECT digest FROM links)");
    execute(db, "DELETE FROM revisions WHERE navigator=?", id);
    execute(db, "DELETE FROM navigators WHERE id=?", id);
    transaction.commit();
}

std::string CrewmateStore::owner(const std::string& workspace, const std::string& sessionId) {
    Statement row(db, "SELECT navigator FROM voyages JOIN navigators ON id=navigator WHERE workspace=? AND session=?");
    row.bind(1, workspace);
    row.bind(2, sessionId);
    return row.step() ? row.text(0) : std::string{};
}

std::string CrewmateStore::kind(const std::string& sessionId) {
    Statement row(db, "SELECT kind FROM voyages WHERE session=?");
    row.bind(1, sessionId);
    return row.step() ? publicKind(row.text(0)) : std::string{};
}

bool CrewmateStore::diveCompleted(const std::string& sessionId) {
    Statement row(db, "SELECT 1 FROM voyages WHERE (session=?1 OR navigation=?1) AND kind='voyage' AND status='completed'");
    row.bind(1, sessionId);
    return row.step();
}

bool CrewmateStore::followUpAllowed(const std::string& sessionId) {
    Statement row(db, "SELECT 1 FROM dive_follow_ups WHERE session=? LIMIT 1");
    row.bind(1, sessionId);
    return row.step();
}

std::string CrewmateStore::validationId(const std::string& sessionId) {
    Statement row(db, "SELECT 1 FROM voyages WHERE session=? AND kind='voyage' AND status!='completed' AND pause_reason='validation'");
    row.bind(1, sessionId);
    return row.step() ? validationEvent(db, sessionId) : std::string{};
}

void CrewmateStore::setDiveRunning(const std::string& sessionId, bool running) {
    execute(db, "UPDATE voyages SET status=?,pause_reason=CASE WHEN pause_reason='validation' THEN pause_reason ELSE nullif(?,'') END "
        "WHERE session=? AND kind='voyage' AND status!='completed'",
        running ? "running" : "paused", running ? "" : "interrupted", sessionId);
}

std::string CrewmateStore::workspaceFor(const std::string& sessionId) {
    Statement row(db, "SELECT workspace FROM voyages JOIN navigators ON id=navigator WHERE session=?1 OR navigation=?1");
    row.bind(1, sessionId);
    return row.step() ? row.text(0) : std::string{};
}

std::unordered_set<std::string> CrewmateStore::diveSessionIds() {
    std::unordered_set<std::string> ids;
    Statement rows(db, "SELECT session FROM voyages");
    while (rows.step()) ids.insert(rows.text(0));
    return ids;
}

void CrewmateStore::bind(const std::string& workspace, const std::string& crewmateId, const std::string& sessionId,
    const std::string& title, const std::string& source, const std::string& kind) {
    requireCrewmate(db, workspace, crewmateId);
    if (kind != "dive" && kind != "session" && kind != "routing") throw std::invalid_argument("Unknown Crewmate context");
    validate(sessionId, "session ID");
    if (!title.empty()) validate(title, "title", MAX_TEXT);
    validate(source, "source", MAX_TEXT);
    if (!workspaceFor(sessionId).empty()) throw std::invalid_argument("Dive already bound");
    execute(db, "INSERT INTO voyages(session,navigator,title,source,updated,kind,status) VALUES(?,?,?,?,?,?,?)",
        sessionId, crewmateId, title, source, nowMs(), storedKind(kind), kind == "dive" ? "paused" : "idle");
}

void CrewmateStore::bindNavigation(const std::string& workspace, const std::string& diveId,
    const std::string& navigationSessionId) {
    validate(navigationSessionId, "navigation session ID");
    const auto id = owner(workspace, diveId);
    if (id.empty() || isDeleted(id) || kind(diveId) != "dive") throw std::invalid_argument("Unknown dive");
    if (!navigationFor(diveId).empty() || !workspaceFor(navigationSessionId).empty())
        throw std::invalid_argument("Navigation already bound");
    execute(db, "UPDATE voyages SET navigation=? WHERE session=?", navigationSessionId, diveId);
}

std::string CrewmateStore::navigationFor(const std::string& diveId) {
    Statement row(db, "SELECT navigation FROM voyages WHERE session=?");
    row.bind(1, diveId);
    return row.step() ? row.text(0) : std::string{};
}

std::string CrewmateStore::discussionFor(const std::string& navigationSessionId) {
    Statement row(db, "SELECT session FROM voyages WHERE navigation=?");
    row.bind(1, navigationSessionId);
    return row.step() ? row.text(0) : std::string{};
}

std::set<std::string> CrewmateStore::navigationSessionIds() {
    Statement rows(db, "SELECT navigation FROM voyages WHERE navigation IS NOT NULL");
    std::set<std::string> result;
    while (rows.step()) result.insert(rows.text(0));
    return result;
}

void CrewmateStore::record(const std::string& workspace, const std::string& sessionId, const std::string& anchor, int revision,
        const std::string& decisionFor, bool directHuman) {
    validate(anchor, "turn anchor");
    const auto discussion = discussionFor(sessionId);
    const auto& dive = discussion.empty() ? sessionId : discussion;
    const auto id = owner(workspace, dive);
    if (id.empty() || isDeleted(id) || revision < 1 || revision > current(db, id).revision)
        throw std::invalid_argument("Unknown dive or crewmate revision");
    Transaction transaction(db);
    if (diveCompleted(dive)) {
        if (!discussion.empty() || (!directHuman && !followUpAllowed(dive)))
            throw std::logic_error("This completed dive needs a direct human follow-up first");
        if (directHuman) execute(db, "INSERT INTO dive_follow_ups(session,anchor) VALUES(?,?)", dive, anchor);
    }
    if (!decisionFor.empty()) {
        if (validationId(sessionId) != decisionFor) throw std::logic_error("This dive validation is no longer pending");
        Statement consume(db, "UPDATE voyages SET pause_reason=NULL WHERE session=? AND status='paused' RETURNING session");
        consume.bind(1, sessionId);
        if (!consume.step()) throw std::logic_error("Wait for this dive to finish running");
    }
    execute(db, "INSERT INTO turns(navigator,session,navigation,anchor,revision) VALUES(?,?,?,?,?)",
        id, dive, !discussion.empty(), anchor, revision);
    execute(db, "UPDATE voyages SET updated=? WHERE session=?", nowMs(), dive);
    setDiveRunning(sessionId, true);
    transaction.commit();
}

void CrewmateStore::retract(const std::string& sessionId, const std::string& anchor) {
    const auto discussion = discussionFor(sessionId);
    Transaction transaction(db);
    execute(db, "DELETE FROM turns WHERE session=? AND navigation=? AND anchor=?",
        discussion.empty() ? sessionId : discussion, !discussion.empty(), anchor);
    if (discussion.empty()) execute(db, "DELETE FROM dive_follow_ups WHERE session=? AND anchor=?", sessionId, anchor);
    setDiveRunning(sessionId, false);
    transaction.commit();
}

void CrewmateStore::exchange(const std::string& workspace, const std::string& fromSessionId,
    const std::string& toSessionId, const std::string& text) {
    validate(text, "exchange message", MAX_TEXT);
    const auto from = owner(workspace, fromSessionId);
    const auto to = owner(workspace, toSessionId);
    if (from.empty() || to.empty() || from == to || isDeleted(from) || isDeleted(to) ||
        kind(fromSessionId) != "dive" || kind(toSessionId) != "dive")
        throw std::invalid_argument("Invalid dive exchange");
    if (!std::ranges::contains(current(db, from).peers, to)) throw std::invalid_argument("Unknown Co-Crewmate");
    execute(db, "INSERT INTO messages(sender,receiver,text) VALUES(?,?,?)", fromSessionId, toSessionId, text);
}

void CrewmateStore::renameDive(const std::string& sessionId, const std::string& title) {
    execute(db, "UPDATE voyages SET title=? WHERE session=?", title, sessionId);
}

void CrewmateStore::eraseDive(const std::string& sessionId) {
    Transaction transaction(db);
    if (sessionId.empty()) throw std::invalid_argument("Missing dive ID");
    Statement active(db, "SELECT DISTINCT navigator FROM listeners WHERE removed IS NULL AND (source=?1 OR target=?1)");
    active.bind(1, sessionId);
    Strings affected;
    while (active.step()) affected.push_back(active.text(0));
    for (const auto& id : affected) {
        const auto config = current(db, id);
        append(db, id, config, "Removed listeners for deleted dive");
        execute(db, "UPDATE listeners SET removed=?,deadline=NULL WHERE navigator=? AND removed IS NULL AND (source=? OR target=?)",
            config.revision + 1, id, sessionId, sessionId);
    }
    // Removing one target invalidates the entire wait, not just its missing member.
    execute(db, "DELETE FROM dive_observations WHERE subscription='' AND observer IN "
        "(SELECT observer FROM dive_observations WHERE subscription='' AND source=?)", sessionId);
    execute(db, "DELETE FROM dive_events WHERE EXISTS (SELECT 1 FROM json_each(payload,'$.states') "
        "WHERE value->>'sessionId'=?)", sessionId);
    execute(db, "DELETE FROM voyages WHERE session=?", sessionId);
    transaction.commit();
}

namespace {
bool clearObservations(SessionDatabase& db, const std::string& observer) {
    bool removed = false;
    for (const auto* sql : {"DELETE FROM dive_observations WHERE observer=? RETURNING 1",
                            "DELETE FROM dive_events WHERE observer=? RETURNING 1"}) {
        Statement rows(db, sql);
        rows.bind(1, observer);
        while (rows.step()) removed = true;
    }
    return removed;
}

struct DiveObservation {
    std::string observer, subscription, state, mode;
    std::int64_t deadline;
    std::vector<std::pair<std::string, std::string>> states;

    bool satisfied() const {
        const auto matches = [&](const auto& source) { return source.second == state; };
        return mode == "any" ? std::ranges::any_of(states, matches) : std::ranges::all_of(states, matches);
    }

    json result(const std::string& status) const {
        json value{{"status", status}, {"deadlineMs", deadline}, {"states", json::array()}};
        for (const auto& [id, current] : states)
            value["states"].push_back({{"sessionId", id}, {"status", current}});
        if (subscription.empty()) value.update({{"action", "wait"}, {"state", state}, {"mode", mode}});
        else value.update({{"action", "listen"}, {"sessionId", subscription}});
        return value;
    }
};

void rejectObservationCycle(SessionDatabase& db, const std::string& observer, const std::string& source) {
    Statement cycle(db, R"(
        WITH RECURSIVE linked(id) AS (
            SELECT ? UNION SELECT source FROM dive_observations JOIN linked ON observer=linked.id
        ) SELECT 1 FROM linked WHERE id=?
    )");
    cycle.bind(1, source);
    cycle.bind(2, observer);
    if (cycle.step()) throw std::invalid_argument("This would create a dive observation loop");
}

// Reconcile all sources at startup (including interrupted turns). During a turn
// only observations of that source and expired registrations need attention.
void advanceObservations(SessionDatabase& db, std::int64_t now, const std::string& source = {},
        const std::string& turnId = {}, const std::string& finalText = {}) {
    Statement rows(db, R"(
        SELECT o.observer,o.subscription,o.desired,o.mode,o.deadline,o.source,
            CASE WHEN o.deadline<=?1 THEN o.status ELSE v.status END
        FROM dive_observations o JOIN voyages v ON v.session=o.source
        WHERE ?2='' OR (o.observer,o.subscription) IN (
            SELECT observer,subscription FROM dive_observations WHERE deadline<=?1 OR source=?2)
        ORDER BY o.observer,o.subscription,o.rowid
    )");
    rows.bind(1, now);
    rows.bind(2, source);
    std::vector<DiveObservation> observations;
    while (rows.step()) {
        if (observations.empty() || observations.back().observer != rows.text(0) || observations.back().subscription != rows.text(1))
            observations.push_back({rows.text(0), rows.text(1), rows.text(2), rows.text(3), rows.integer(4), {}});
        observations.back().states.emplace_back(rows.text(5), rows.text(6));
    }

    bool fresh = false;
    if (!turnId.empty() && finalText.find_first_not_of(" \t\r\n") != std::string::npos) {
        // A replay of an old final must not reach a later subscriber. Record
        // only its identifier, never its text, when there are no subscribers.
        Statement seen(db, "INSERT INTO dive_observed_turns(source,turn) SELECT session,?2 "
            "FROM voyages WHERE session=?1 AND kind='voyage' ON CONFLICT DO NOTHING RETURNING turn");
        seen.bind(1, source);
        seen.bind(2, turnId);
        fresh = seen.step();
    }
    for (const auto& observation : observations) {
        const auto& key = observation.subscription;
        const bool expired = observation.deadline <= now;
        const bool wait = key.empty();
        const bool ready = wait ? observation.satisfied() : fresh && key == source;
        if (expired || ready) {
            auto event = observation.result(expired ? "expired" : wait ? "satisfied" : "message");
            if (!expired && !wait) event.update({{"turnId", turnId}, {"text", finalText}});
            execute(db, "INSERT INTO dive_events(observer,subscription,payload) VALUES(?,?,?)",
                observation.observer, key, event.dump());
        }
        // A state-only notification can precede the final text for the same turn.
        const bool lastReply = !wait && !turnId.empty() && observation.states.front().second == "completed";
        if (expired || (wait && ready) || lastReply) {
            execute(db, "DELETE FROM dive_observations WHERE observer=? AND subscription=?", observation.observer, key);
        } else {
            for (const auto& [id, status] : observation.states)
                execute(db, "UPDATE dive_observations SET status=?1 WHERE observer=?2 AND subscription=?3 AND source=?4 AND status!=?1",
                    status, observation.observer, key, id);
        }
    }
}
}

std::string CrewmateStore::log(const std::string& workspace, const std::string& crewmateId, const json& entry,
        const std::function<void(const std::string&)>& beforeCommit) {
    requireCrewmate(db, workspace, crewmateId);
    auto link = [&](const char* name) {
        return entry.contains(name) ? field(entry, name, MAX_NAME, true) : std::string{};
    };
    const auto session = link("sessionId"), dive = link("diveId"), routing = link("routingId");
    const auto trigger = link("triggerId"), parent = link("parentId");
    // Validate live bindings at insertion, but keep the historical links after a conversation is deleted.
    if (!session.empty()) requireBinding(db, crewmateId, session, "session");
    if (!dive.empty()) requireBinding(db, crewmateId, dive, "dive");
    if (!routing.empty()) requireBinding(db, crewmateId, routing, "routing");
    if (!parent.empty()) eventSequence(db, crewmateId, parent);
    if (!trigger.empty()) {
        Statement row(db, "SELECT 1 FROM listeners WHERE navigator=? AND id=?");
        row.bind(1, crewmateId);
        row.bind(2, trigger);
        if (!row.step()) throw std::invalid_argument("Unknown trigger for this crewmate");
    }
    const auto action = field(entry, "action");
    const auto text = logExcerpt(entry);
    if (!fs_tools::editableText(text)) throw std::invalid_argument("Invalid Logbook text");
    const auto at = nowMs();
    Transaction transaction(db);
    Statement insert(db, "INSERT INTO logbook(navigator,at,source,action,text,session,voyage,routing,trigger_id,parent) "
        "VALUES(?,?,?,?,?,nullif(?,''),nullif(?,''),nullif(?,''),nullif(?,''),nullif(?,'')) RETURNING id");
    insert.bind(1, crewmateId);
    insert.bind(2, at);
    insert.bind(3, field(entry, "source", MAX_TEXT));
    insert.bind(4, action);
    insert.bind(5, text);
    insert.bind(6, session);
    insert.bind(7, dive);
    insert.bind(8, routing);
    insert.bind(9, trigger);
    insert.bind(10, parent);
    if (!insert.step()) throw std::runtime_error("Cannot append to Logbook");
    const auto id = insert.text(0);
    insert.step();
    // Associations are catalog metadata, not activity in the linked Sessions.
    if (!session.empty() && !dive.empty())
        execute(db, "INSERT INTO subscriptions(voyage,session) VALUES(?,?) ON CONFLICT DO NOTHING", dive, session);
    const auto status = lifecycleStatus(action);
    if (!dive.empty() && (status == "completed" || status == "validation")) {
        if (diveCompleted(dive)) throw std::logic_error("This dive is already completed");
        if (!validationId(dive).empty()) throw std::logic_error("This dive still needs an explicit validation decision");
    }
    execute(db, "UPDATE voyages SET updated=?, status=coalesce(nullif(?,''),status) WHERE session IN (?,?)",
        at, status, session, routing);
    if (!dive.empty()) {
        execute(db, "UPDATE voyages SET updated=? WHERE session=?", at, dive);
        if (!status.empty()) {
            const auto reason = status == "validation" ? "validation" :
                status == "stopped" || status == "failed" ? "interrupted" : "";
            execute(db, "UPDATE voyages SET status=?, pause_reason=CASE WHEN pause_reason='validation' THEN pause_reason "
                "ELSE nullif(?,'') END WHERE session=? AND status!='completed'",
                status == "completed" ? "completed" : "paused", reason, dive);
            if (status == "completed") clearObservations(db, dive);
        }
    }
    if (beforeCommit) beforeCommit(id);
    transaction.commit();
    return id;
}

std::string CrewmateStore::lastEvent(const std::string& contextId) {
    // Seek once in each context index instead of sorting every matching event.
    Statement row(db, "SELECT id FROM logbook WHERE seq=(SELECT max(latest) FROM ("
        "SELECT max(seq) AS latest FROM logbook WHERE session=?1 UNION ALL "
        "SELECT max(seq) FROM logbook WHERE voyage=?1 UNION ALL "
        "SELECT max(seq) FROM logbook WHERE routing=?1))");
    row.bind(1, contextId);
    return row.step() ? row.text(0) : std::string{};
}

// One request can launch several dives. An intervening delivery or another
// launch is not the reason for the next action in this Session.
std::string CrewmateStore::sessionRequest(const std::string& sessionId) {
    Statement row(db, "SELECT id FROM logbook WHERE session=? AND action='Received message' ORDER BY seq DESC LIMIT 1");
    row.bind(1, sessionId);
    return row.step() ? row.text(0) : std::string{};
}

json CrewmateStore::logbook(const std::string& workspace, const std::string& crewmateId, const std::string& before) {
    requireCrewmate(db, workspace, crewmateId);
    // Insertion order is stable across equal timestamps, clock changes and concurrent page requests.
    const auto cursor = before.empty() ? std::numeric_limits<std::int64_t>::max() : eventSequence(db, crewmateId, before);
    Statement rows(db, "SELECT id,at,source,action,text,session,voyage,routing,trigger_id,parent FROM logbook "
        "WHERE navigator=? AND seq<? ORDER BY seq DESC LIMIT ?");
    rows.bind(1, crewmateId);
    rows.bind(2, cursor);
    rows.bind(3, LOGBOOK_PAGE_SIZE);
    auto result = json::array();
    while (rows.step()) {
        json event{{"id", rows.text(0)}, {"at", rows.integer(1)}, {"source", rows.text(2)},
            {"action", rows.text(3)}, {"text", rows.text(4)}};
        // Launch links use the action label. Project historical actions without
        // rewriting entries, user-provided listener names or message text.
        auto& action = event.at("action");
        if (action == "Created voyage") action = "Created dive";
        else if (action == "Updated voyage") action = "Updated dive";
        else if (action == "Requested stop" && event.at("text") == "Voyage was not running")
            event["text"] = "Dive was not running";
        else if (action == "Added memory" || action == "Updated memory" || action == "Deleted memory") {
            // Memory events carry the scope label, never the note itself.
            auto& label = event.at("text");
            if (label == "Voyage memory") label = "Dive memory";
            else if (label == "Navigator memory") label = "Crewmate memory";
        }
        int column = 5;
        for (const auto* key : {"sessionId", "diveId", "routingId", "triggerId", "parentId"}) {
            if (const auto value = rows.text(column++); !value.empty()) event[key] = value;
        }
        // A routed event's source can be an arbitrary listener name.
        if (event.at("source") == "Voyage" && event.contains("diveId") && !event.contains("sessionId") &&
                !event.contains("routingId") && !event.contains("triggerId"))
            event["source"] = "Dive";
        if (event.contains("diveId")) {
            const auto status = lifecycleStatus(action.get<std::string>());
            if (!status.empty() && status != "completed") {
                action = "Paused";
                event["text"] = "";
            }
        }
        if (event.contains("routingId") && !event.contains("triggerId") && !event.contains("sessionId")) {
            if (action == "Received message") projectShareSource(db, crewmateId, event, rows.text(7), rows.text(0));
            else if ((action == "Created dive" || action == "Updated dive") && event.contains("diveId"))
                projectShareSource(db, crewmateId, event, rows.text(7), rows.text(9));
        }
        result.push_back(std::move(event));
    }
    return result;
}

std::string CrewmateStore::webhookStatus(const std::string& workspace, const WebhookEvent& event) {
    requireCrewmate(db, workspace, event.crewmateId);
    Statement query(db, R"(
        SELECT CASE
            WHEN EXISTS(SELECT 1 FROM webhook_receipts WHERE navigator=?1 AND account=?2 AND source=?3 AND event=?5)
                THEN 'duplicate'
            WHEN EXISTS(SELECT 1 FROM webhook_receipts WHERE navigator=?1 AND account=?2 AND source=?3
                AND conversation=?4 AND routing IS NOT NULL) THEN 'busy'
            ELSE 'ready' END
    )");
    bindWebhookConversation(query, event);
    query.bind(5, event.eventId);
    query.step();
    return query.text(0);
}

std::string CrewmateStore::webhookDive(const std::string& workspace, const WebhookEvent& event) {
    requireCrewmate(db, workspace, event.crewmateId);
    Statement query(db, "SELECT dive FROM webhook_bindings WHERE navigator=? AND account=? AND source=? AND conversation=?");
    bindWebhookConversation(query, event);
    return query.step() ? query.text(0) : std::string{};
}

void CrewmateStore::claimWebhook(const std::string& workspace, const WebhookEvent& event, const std::string& routingId) {
    requireCrewmate(db, workspace, event.crewmateId);
    requireBinding(db, event.crewmateId, routingId, "routing");
    Statement insert(db, "INSERT INTO webhook_receipts(navigator,account,source,conversation,event,routing) VALUES(?,?,?,?,?,?)");
    bindWebhookConversation(insert, event);
    insert.bind(5, event.eventId);
    insert.bind(6, routingId);
    insert.step();
}

void CrewmateStore::resolveWebhook(const std::string& workspace, const WebhookEvent& event, const std::string& routingId,
        const std::string& diveId) {
    requireCrewmate(db, workspace, event.crewmateId);
    requireBinding(db, event.crewmateId, routingId, "routing");
    if (!diveId.empty()) requireBinding(db, event.crewmateId, diveId, "dive");
    Statement release(db, "UPDATE webhook_receipts SET routing=NULL,conversation=NULL "
        "WHERE navigator=? AND account=? AND source=? AND conversation=? AND event=? AND routing=? RETURNING 1");
    bindWebhookConversation(release, event);
    release.bind(5, event.eventId);
    release.bind(6, routingId);
    if (!release.step()) throw std::logic_error("Webhook delivery is not claimed by this router");
    release.step();
    if (diveId.empty()) return; // Skipping an event does not forget an earlier assignment.
    Statement assign(db, "INSERT INTO webhook_bindings(navigator,account,source,conversation,dive) VALUES(?,?,?,?,?) "
        "ON CONFLICT(navigator,account,source,conversation) DO UPDATE SET dive=excluded.dive");
    bindWebhookConversation(assign, event);
    assign.bind(5, diveId);
    assign.step();
}

json CrewmateStore::coordinateDive(const std::string& workspace, const std::string& observer, const json& args, std::int64_t now) {
    const auto action = field(args, "action");
    const int seconds = args.contains("timeoutSeconds") ? positive(args, "timeoutSeconds", MAX_OBSERVATION_SECONDS)
                                                       : DEFAULT_OBSERVATION_SECONDS;
    if (now < 0 || now > std::numeric_limits<std::int64_t>::max() - seconds * 1000)
        throw std::invalid_argument("Invalid dive observation timestamp");
    DiveObservation observation{observer, {}, {}, {}, now + seconds * 1000, {}};
    Strings targets;
    bool subscribe = false;
    if (action == "listen") {
        if (!args.contains("subscribe") || !args.at("subscribe").is_boolean())
            throw std::invalid_argument("Expected boolean subscribe");
        subscribe = args.at("subscribe").get<bool>();
        observation.subscription = field(args, "sessionId");
        targets.push_back(observation.subscription);
    } else if (action == "wait") {
        targets = ids(args, "sessionIds");
        if (targets.empty() || targets.size() > MAX_WAIT_TARGETS)
            throw std::invalid_argument("Expected 1 to 16 different dive IDs");
        observation.state = args.contains("state") ? field(args, "state") : "completed";
        observation.mode = args.contains("mode") ? field(args, "mode") : "all";
        if (observation.state != "completed" && observation.state != "paused" && observation.state != "running")
            throw std::invalid_argument("Expected completed, paused or running");
        if (observation.mode != "any" && observation.mode != "all") throw std::invalid_argument("Expected any or all");
    } else throw std::invalid_argument("Unknown dive observation action");

    Transaction transaction(db);
    const auto crewmate = owner(workspace, observer);
    requireCrewmate(db, workspace, crewmate);
    requireBinding(db, crewmate, observer, "dive");
    if (diveCompleted(observer)) throw std::invalid_argument("Only unfinished dives can observe other dives");
    for (const auto& id : targets) {
        Statement row(db, "SELECT status FROM voyages WHERE navigator=? AND session=? AND kind='voyage'");
        row.bind(1, crewmate);
        row.bind(2, id);
        if (id == observer || !row.step()) throw std::invalid_argument("Choose another dive of this Crewmate");
        observation.states.emplace_back(id, row.text(0));
    }
    advanceObservations(db, now);
    const auto& key = observation.subscription;
    std::string status;
    if (action == "listen" && !subscribe) {
        execute(db, "DELETE FROM dive_observations WHERE observer=? AND subscription=?", observer, key);
        execute(db, "DELETE FROM dive_events WHERE observer=? AND subscription=?", observer, key);
        status = "unsubscribed";
    } else if (action == "wait" && observation.satisfied()) {
        status = "satisfied";
    } else {
        if (subscribe && observation.states.front().second == "completed")
            throw std::invalid_argument("This dive is already completed; read its result instead");
        if (action == "wait") {
            Statement pending(db, "SELECT 1 FROM dive_observations WHERE observer=? AND subscription=''");
            pending.bind(1, observer);
            if (pending.step()) throw std::invalid_argument("This dive is already waiting");
        }
        for (const auto& [id, current] : observation.states) {
            rejectObservationCycle(db, observer, id);
            execute(db, "INSERT INTO dive_observations(observer,subscription,source,desired,mode,deadline,status) "
                "VALUES(?,?,?,?,?,?,?) ON CONFLICT(observer,subscription,source) DO UPDATE SET deadline=excluded.deadline",
                observer, key, id, observation.state, observation.mode, observation.deadline, current);
        }
        status = subscribe ? "subscribed" : "waiting";
    }
    transaction.commit();
    return observation.result(status);
}

void CrewmateStore::observeDive(const std::string& source, const std::string& turnId, const std::string& finalText, std::int64_t now) {
    Transaction transaction(db);
    advanceObservations(db, now, source, turnId, finalText);
    transaction.commit();
}

void CrewmateStore::expireDiveObservations(std::int64_t now) {
    observeDive({}, {}, {}, now);
}

bool CrewmateStore::cancelDiveObservations(const std::string& observer) {
    Transaction transaction(db);
    const bool removed = clearObservations(db, observer);
    transaction.commit();
    return removed;
}

Strings CrewmateStore::pendingDiveObservers() {
    // Keep listener messages durable without letting them interrupt an explicit wait.
    // When the wait settles, its result and any buffered replies share one wake-up.
    Statement rows(db, "SELECT observer FROM dive_events e WHERE NOT EXISTS "
        "(SELECT 1 FROM dive_observations WHERE observer=e.observer AND subscription='') "
        "GROUP BY observer ORDER BY min(rowid)");
    Strings observers;
    while (rows.step()) observers.push_back(rows.text(0));
    return observers;
}

json CrewmateStore::takeDiveEvents(const std::string& observer) {
    Transaction transaction(db);
    Statement rows(db, "SELECT payload FROM dive_events WHERE observer=? ORDER BY rowid");
    rows.bind(1, observer);
    auto events = json::array();
    while (rows.step()) events.push_back(json::parse(rows.text(0)));
    execute(db, "DELETE FROM dive_events WHERE observer=?", observer);
    transaction.commit();
    return events;
}

std::optional<std::int64_t> CrewmateStore::nextDeadline() {
    Statement row(db, "SELECT deadline FROM listeners WHERE deadline IS NOT NULL UNION ALL "
        "SELECT deadline FROM dive_observations ORDER BY deadline LIMIT 1");
    if (row.step()) return row.integer(0);
    return std::nullopt;
}

std::vector<std::pair<std::string, std::string>> CrewmateStore::due(std::int64_t now) {
    if (now < 0 || now > std::numeric_limits<std::int64_t>::max() - MAX_MINUTES * MINUTE_MS)
        throw std::invalid_argument("Invalid crewmate timer timestamp");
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
