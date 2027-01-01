#include "session_journal.hpp"
#include "../walkthrough/walkthrough.hpp"
#include <agent-runtime/conversation/messages/flow_result.hpp>
#include <agent-runtime/conversation/messages/message_json.hpp>
#include <algorithm>
#include <fstream>
#include <limits>
#include <utility>

namespace {
using Json = nlohmann::json;
using Statement = SessionDatabase::Statement;
constexpr int SCHEMA_VERSION = 6;
constexpr int APPLICATION_ID = 0x534f5353;
nlohmann::json btwBody(const BtwConversation& branch) {
    auto result = Json{{"id", branch.id}, {"anchor", branch.anchor}, {"pageAnchor", branch.pageAnchor}, {"standalone", branch.standalone}, {"messages", branch.messages},
        {"status", branch.status}, {"error", branch.error}, {"model", branch.model},
        {"reasoning", branch.reasoning}, {"provider", branch.provider}, {"review", branch.review},
        {"revision_planning", branch.revisionPlanning}, {"review_summary", branch.reviewSummary},
        {"active_context", branch.activeContext}, {"context_message_count", branch.contextMessageCount}, {"review_segment_start", branch.reviewSegmentStart},
        {"context_construction_key", branch.contextConstructionKey}};
    if (branch.reviewStep) result["review_step"] = *branch.reviewStep;
    return result;
}
}

SessionJournal::SessionJournal(std::filesystem::path directory, core::CancellationCheck cancelled, bool readOnly)
    : directory(std::move(directory)), db(this->directory / "session.sqlite", readOnly) {
    core::checkCancellation(cancelled);
    initialize(cancelled);
}

void SessionJournal::initialize(core::CancellationCheck cancelled) {
    Statement version(db, "PRAGMA user_version");
    version.step();
    const auto current = version.integer(0);
    if (current != 0 && current != SCHEMA_VERSION) throw std::runtime_error("Unsupported session database version");
    Statement application(db, "PRAGMA application_id");
    application.step();
    if (application.integer(0) != 0 && application.integer(0) != APPLICATION_ID)
        throw std::runtime_error("Not a session database");
    if (current != 0) {
        if (application.integer(0) != APPLICATION_ID) throw std::runtime_error("Not a session database");
        return;
    }
    Statement tables(db, "SELECT name FROM sqlite_master WHERE type='table' LIMIT 1");
    if (tables.step()) throw std::runtime_error("Unrecognized session database schema");
    SessionDatabase::Transaction transaction(db);
    db.execute(
        "CREATE TABLE messages (position INTEGER PRIMARY KEY, id TEXT NOT NULL UNIQUE, role INTEGER NOT NULL,"
        " summary TEXT NOT NULL, body TEXT NOT NULL, updated_at INTEGER NOT NULL);"
        "CREATE INDEX messages_role_position ON messages(role, position);"
        "CREATE TABLE session_info (singleton INTEGER PRIMARY KEY CHECK(singleton=1), data TEXT NOT NULL);"
        "CREATE TABLE images (id TEXT PRIMARY KEY NOT NULL, body TEXT NOT NULL) WITHOUT ROWID;"
        "CREATE TABLE btw (number INTEGER PRIMARY KEY, id TEXT NOT NULL UNIQUE, snapshot TEXT NOT NULL, body TEXT NOT NULL);"
        "PRAGMA application_id=1397707603;");
    recoveryIndex.create();
    displayIndex.create();
    core::checkCancellation(cancelled);
    db.execute("CREATE TABLE undo_turns (id INTEGER PRIMARY KEY AUTOINCREMENT, undone INTEGER NOT NULL, operation TEXT NOT NULL, body TEXT NOT NULL); PRAGMA user_version=6;");
    transaction.commit();
}

bool SessionJournal::navigationPending() const {
    Statement query(db, "SELECT 1 FROM undo_turns WHERE operation<>'' LIMIT 1");
    return query.step();
}

bool SessionJournal::canRedo() const {
    Statement query(db, "SELECT 1 FROM undo_turns WHERE undone=1 LIMIT 1");
    return query.step();
}

std::size_t SessionJournal::undoStart(const std::string& anchor) const {
    Statement user(db, "SELECT position FROM messages WHERE id=? AND role=?");
    user.bind(1, anchor);
    user.bind(2, static_cast<std::int64_t>(MessageRole::USER));
    if (!user.step()) throw std::invalid_argument("Undo target is not an active user message");
    Statement boundary(db, "SELECT json_extract(body,'$.start') FROM undo_turns WHERE undone=0 "
        "AND json_extract(body,'$.start')<=? ORDER BY id DESC LIMIT 1");
    boundary.bind(1, user.integer(0));
    if (boundary.step()) {
        Statement first(db, "SELECT id FROM messages WHERE position>=? AND role=? ORDER BY position LIMIT 1");
        first.bind(1, boundary.integer(0));
        first.bind(2, static_cast<std::int64_t>(MessageRole::USER));
        if (first.step() && first.text(0) == anchor) return static_cast<std::size_t>(boundary.integer(0));
    }
    throw std::runtime_error("No undo snapshot is available for this turn");
}

std::vector<Message> SessionJournal::forkHistory(const std::string& anchor, bool live) const {
    Statement user(db, "SELECT position FROM messages WHERE id=? AND role=?");
    user.bind(1, anchor);
    user.bind(2, static_cast<std::int64_t>(MessageRole::USER));
    if (!user.step()) throw std::invalid_argument("Fork target is not an active user message");
    Statement next(db, "SELECT id,position FROM messages WHERE position>? AND role=? AND id NOT GLOB 'steer_*' ORDER BY position LIMIT 1");
    next.bind(1, user.integer(0));
    next.bind(2, static_cast<std::int64_t>(MessageRole::USER));
    auto end = count();
    if (next.step()) {
        end = static_cast<std::size_t>(next.integer(1));
        // A tracked turn can begin with harness messages before the user record.
        try { end = undoStart(next.text(0)); }
        catch (const std::runtime_error&) { /* Older history can have no snapshot. */ }
    }
    if (live) {
        // A provider message and its results commit separately. Copy only whole tool batches.
        Statement pending(db, "SELECT position FROM pending_tool_calls ORDER BY position LIMIT 1");
        if (pending.step()) end = std::min(end, static_cast<std::size_t>(pending.integer(0)));
    }
    auto read = reader();
    std::vector<Message> result;
    for (std::size_t i = 0; i < end; ++i) result.push_back(read(i));
    if (live) return result;
    while (!result.empty() && (result.back().recap || result.back().compaction || result.back().displayOnly()) &&
           !result.back().turnOutcome) result.pop_back();
    return result;
}

TurnSnapshot SessionJournal::beginTurn(TurnSnapshot turn) {
    SessionDatabase::Transaction transaction(db);
    if (navigationPending()) throw std::runtime_error("Finish the pending /undo or /redo before sending a message");
    // Hide the previous redo stack (undone=2) until this send can no longer be
    // withdrawn. Starting another turn or navigating discards it permanently.
    db.execute("DELETE FROM undo_turns WHERE undone=2; UPDATE undo_turns SET undone=2 WHERE undone=1");
    db.execute("INSERT INTO undo_turns(undone,operation,body) VALUES(0,'','{}')");
    Statement next(db, "SELECT last_insert_rowid()");
    next.step();
    turn.id = next.integer(0);
    saveTurn(turn);
    transaction.commit();
    return turn;
}

void SessionJournal::saveTurn(const TurnSnapshot& turn) {
    Statement put(db, "INSERT INTO undo_turns VALUES(?,?,?,?) ON CONFLICT(id) DO UPDATE SET undone=excluded.undone,operation=excluded.operation,body=excluded.body");
    put.bind(1, turn.id);
    put.bind(2, turn.undone ? 1 : 0);
    put.bind(3, turn.operation);
    put.bind(4, Json(turn).dump());
    put.step();
}

std::optional<TurnSnapshot> SessionJournal::navigationTurn(bool redo) const {
    Statement pending(db, "SELECT body FROM undo_turns WHERE operation<>'' ORDER BY id LIMIT 1");
    if (pending.step()) {
        auto turn = Json::parse(pending.text(0)).get<TurnSnapshot>();
        if (turn.operation != (redo ? "redo" : "undo"))
            throw std::runtime_error("Finish the pending /" + turn.operation + " first");
        return turn;
    }
    Statement query(db, redo ? "SELECT body FROM undo_turns WHERE undone=1 ORDER BY id LIMIT 1" :
                              "SELECT body FROM undo_turns WHERE undone=0 ORDER BY id DESC LIMIT 1");
    if (!query.step()) return std::nullopt;
    return Json::parse(query.text(0)).get<TurnSnapshot>();
}

SessionJournal::ExplainedTurn SessionJournal::explanationSource(const std::string& turnId) const {
    const std::invalid_argument unavailable("No saved changes for this Slop turn");
    Statement lookup(db, "SELECT body FROM undo_turns WHERE id=? AND undone=0 AND operation=''");
    lookup.bind(1, turnId);
    if (!lookup.step() || navigationPending()) throw unavailable;
    auto turn = Json::parse(lookup.text(0)).get<TurnSnapshot>();
    if (turnId != std::to_string(turn.id) || !turn.complete || turn.modeAfter != "slop" ||
        !turn.root.empty() || !turn.workspaces.empty()) throw unavailable;

    // Skip harness messages and tool payloads. Steering belongs to this request,
    // but an ordinary user message starts another turn even in untracked history.
    Statement rows(db, "SELECT position,role,json_extract(summary,'$.metadata.explain_changes'),id FROM messages "
        "WHERE position>=? AND role IN (?,?) ORDER BY position");
    rows.bind(1, static_cast<std::int64_t>(turn.start));
    rows.bind(2, static_cast<int>(MessageRole::USER));
    rows.bind(3, static_cast<int>(MessageRole::ASSISTANT));
    auto read = reader({}, false);
    if (!rows.step() || rows.integer(1) != static_cast<int>(MessageRole::USER)) throw unavailable;
    auto request = read(rows.integer(0));
    if (!request.userMetadata || request.userMetadata->mode != "slop") throw unavailable;
    while (rows.step()) {
        if (rows.integer(1) == static_cast<int>(MessageRole::USER)) {
            if (!rows.text(3).starts_with("steer_")) break;
            const auto steering = read(rows.integer(0));
            for (const auto& part : steering.content)
                if (const auto* text = std::get_if<TextContent>(&part)) request.content.push_back(TextContent{"\n" + text->text});
        } else if (rows.text(2) == turnId) return {std::move(turn), std::move(request), read(rows.integer(0))};
    }
    throw unavailable;
}

void SessionJournal::truncateHistory(std::size_t start) {
    if (start > count()) throw std::runtime_error("Invalid undo history boundary");
    // Rebuild the projections in the same transaction as the active message tail.
    db.execute("DROP TABLE pending_tool_calls; DROP TABLE resolved_tool_calls; DROP TABLE refused_actions;"
        "DROP TABLE approval_events; DROP TABLE approval_states;"
        "DROP TABLE history_records; DROP TABLE history_visible; DROP TABLE history_groups;"
        "DROP TABLE history_items; DROP TABLE history_calls; DROP TABLE history_turns; DROP TABLE history_state;");
    Statement remove(db, "DELETE FROM messages WHERE position>=?");
    remove.bind(1, static_cast<std::int64_t>(start));
    remove.step();
    recoveryIndex.create();
    displayIndex.create();
    Statement retained(db, "SELECT position,body,summary FROM messages ORDER BY position");
    while (retained.step()) {
        const auto position = static_cast<std::size_t>(retained.integer(0));
        recoveryIndex.append(Json::parse(retained.text(1)).get<Message>(), position);
        displayIndex.append(Json::parse(retained.text(2)).get<Message>(), position);
    }
}

void SessionJournal::retractTurn(std::int64_t turnId, const SessionInfo& previous) {
    SessionDatabase::Transaction transaction(db);
    const auto turn = navigationTurn(false);
    if (!turn || turn->id != turnId || !turn->operation.empty() || turn->undone || !previous.discussionId.empty() ||
        !turn->edits.empty() || !turn->root.empty() || !turn->workspaces.empty())
        throw std::runtime_error("Cannot withdraw this discussion turn");

    Statement remove(db, "DELETE FROM undo_turns WHERE id=?");
    remove.bind(1, turnId);
    remove.step();
    db.execute("UPDATE undo_turns SET undone=1 WHERE undone=2");

    // Only collect pixels from the withdrawn tail. The same image may still
    // belong to earlier messages, a redo snapshot or an independent BTW branch.
    Statement images(db, "DELETE FROM images WHERE id IN (SELECT json_extract(i.value,'$.id') "
        "FROM messages m,json_each(m.body,'$.images') i WHERE m.position>=?1) "
        "AND NOT EXISTS (SELECT 1 FROM messages WHERE position<?1 AND instr(body,images.id)) "
        "AND NOT EXISTS (SELECT 1 FROM undo_turns WHERE instr(body,images.id)) "
        "AND NOT EXISTS (SELECT 1 FROM btw WHERE instr(snapshot,images.id) OR instr(body,images.id))");
    images.bind(1, static_cast<std::int64_t>(turn->start));
    images.step();
    truncateHistory(turn->start);
    storeInfo(previous);
    transaction.commit();
    reload();
}

void SessionJournal::navigate(const TurnSnapshot& turn, const SessionInfo& info) {
    SessionDatabase::Transaction transaction(db);
    db.execute("DELETE FROM undo_turns WHERE undone=2");
    truncateHistory(turn.start);
    if (!turn.undone) insert(turn.messages, info.updatedAt, turn.start);
    Statement touched(db, "UPDATE messages SET updated_at=? WHERE position=(SELECT MAX(position) FROM messages)");
    touched.bind(1, static_cast<std::int64_t>(info.updatedAt));
    touched.step();
    storeInfo(info);
    saveTurn(turn);
    transaction.commit();
    reload();
}

BtwConversation SessionJournal::createBtw(BtwConversation branch) {
    SessionDatabase::Transaction transaction(db);
    Statement next(db, "SELECT COALESCE(MAX(number),0)+1 FROM btw");
    next.step();
    const auto number = next.integer(0);
    branch.id = "btw-" + std::to_string(number);
    Statement insert(db, "INSERT INTO btw(number,id,snapshot,body) VALUES(?,?,?,?)");
    insert.bind(1, number);
    insert.bind(2, branch.id);
    insert.bind(3, Json(branch.snapshot).dump());
    insert.bind(4, btwBody(branch).dump());
    insert.step();
    transaction.commit();
    return branch;
}

void SessionJournal::saveBtw(const BtwConversation& branch) {
    Statement update(db, "UPDATE btw SET body=? WHERE id=?");
    update.bind(1, btwBody(branch).dump());
    update.bind(2, branch.id);
    update.step();
}
void SessionJournal::saveAcceptedReview(const Message& message, const SessionInfo& info, const BtwConversation& branch) {
    commit({message}, info.updatedAt, &info, &branch);
}

BtwConversation SessionJournal::readBtw(const std::string& id) const {
    Statement read(db, "SELECT body,snapshot FROM btw WHERE id=?");
    read.bind(1, id);
    if (!read.step()) throw std::invalid_argument("Unknown BTW conversation: " + id);
    auto branch = Json::parse(read.text(0)).get<BtwConversation>();
    branch.snapshot = Json::parse(read.text(1)).get<std::vector<Message>>();
    return branch;
}

std::vector<BtwConversation> SessionJournal::listBtw() const {
    Statement read(db, "SELECT body FROM btw ORDER BY number");
    std::vector<BtwConversation> branches;
    while (read.step()) branches.push_back(Json::parse(read.text(0)).get<BtwConversation>());
    return branches;
}

Image SessionJournal::readImage(const std::string& id) const {
    Statement statement(db, "SELECT body FROM images WHERE id=?");
    statement.bind(1, id);
    if (!statement.step()) throw std::invalid_argument("Image does not belong to this session");
    auto body = statement.text(0);
    readBytes += body.size();
    return Json::parse(body).get<Image>();
}

Image SessionJournal::readMessageImage(const std::string& messageId, const std::string& id,
    std::size_t minimumSource, std::optional<std::size_t> maximumSource) const {
    Statement attachment(db, "SELECT image.value FROM messages m JOIN history_visible v ON v.id=m.id, "
        "json_each(m.summary,'$.images') image WHERE m.id=? AND m.role=? AND m.position>=? AND m.position<? "
        "AND json_extract(image.value,'$.id')=? LIMIT 1");
    attachment.bind(1, messageId);
    attachment.bind(2, static_cast<std::int64_t>(MessageRole::USER));
    attachment.bind(3, minimumSource);
    attachment.bind(4, maximumSource.value_or(INT64_MAX));
    attachment.bind(5, id);
    if (!attachment.step()) throw std::invalid_argument("Image is not attached to this user message");
    // Only the pixels are shared: the first stored copy may have a private name or origin.
    auto image = Json::parse(attachment.text(0)).get<Image>();
    image.data = readImage(id).data;
    image = validateImage(std::move(image));
    if (image.id != id) throw std::invalid_argument("Message image is unavailable");
    return image;
}

Image SessionJournal::readDesktopImage(const std::string& id) const {
    // Pixels are deduplicated. Only a share in the active journal grants access,
    // not the origin of the first copy or an image retained for redo.
    Statement shared(db, "SELECT 1 FROM messages m, json_each(m.summary,'$.content') part "
        "WHERE m.role=? AND json_extract(part.value,'$.metadata.desktop_image')=? LIMIT 1");
    shared.bind(1, static_cast<std::int64_t>(MessageRole::TOOL));
    shared.bind(2, id);
    if (!shared.step()) throw std::invalid_argument("Desktop image was not shared in this session");
    return readImage(id);
}

bool SessionJournal::hasImages() const {
    Statement statement(db, "SELECT 1 FROM messages WHERE json_array_length(summary,'$.images')>0 LIMIT 1");
    return statement.step();
}

void SessionJournal::insert(const std::vector<Message>& messages, std::uint64_t time, std::size_t first,
    core::CancellationCheck cancelled) {
    for (const auto& message : messages) {
        core::checkCancellation(cancelled);
        auto stored = message;
        for (auto& image : stored.images) {
            if (image.data.empty()) {
                (void)readImage(image.id);
            } else {
                image = validateImage(std::move(image));
                Statement put(db, "INSERT INTO images(id,body) VALUES(?,?) ON CONFLICT(id) DO NOTHING");
                put.bind(1, image.id);
                put.bind(2, Json(image).dump());
                put.step();
            }
            image.data.clear();
        }
        Statement insert(db, "INSERT INTO messages(position,id,role,summary,body,updated_at) VALUES(?,?,?,?,?,?)");
        insert.bind(1, static_cast<std::int64_t>(first++));
        insert.bind(2, message.id);
        insert.bind(3, static_cast<std::int64_t>(message.role));
        insert.bind(4, Json(summarize(stored)).dump());
        insert.bind(5, Json(stored).dump());
        insert.bind(6, static_cast<std::int64_t>(time));
        insert.step();
        recoveryIndex.append(message, first - 1);
        displayIndex.append(stored, first - 1);
    }
}

void SessionJournal::storeInfo(const SessionInfo& info) {
    Statement statement(db, "INSERT INTO session_info VALUES(1,?) ON CONFLICT(singleton) DO UPDATE SET data=excluded.data");
    Json data = info;
    // Visit history belongs to local storage, not to session.list or attach frames.
    if (!info.workspaceVisits.empty()) data["workspace_visits"] = info.workspaceVisits;
    if (!info.createdWorktrees.empty()) data["created_worktrees"] = info.createdWorktrees;
    if (!info.linkedWorktree.root.empty()) data["linked_worktree"] = {
        {"root", info.linkedWorktree.root.string()}, {"primary", info.linkedWorktree.primary.string()}};
    if (const auto& recovery = info.recovery)
        data["recovery"] = {{"epoch", recovery->epoch}, {"turn", recovery->turn},
            {"construction", recovery->construction}, {"waiting", recovery->waiting}};
    statement.bind(1, data.dump());
    statement.step();
}

void SessionJournal::commit(const std::vector<Message>& messages, std::uint64_t time, const SessionInfo* info, const BtwConversation* branch) {
    // Reserve and build the in-memory delta before COMMIT; no throwing allocations
    // after a successful commit may make the caller retry already persisted messages.
    std::vector<Message> delta;
    if (displayLoaded) {
        delta.reserve(messages.size());
        for (const auto& message : messages) delta.push_back(summarize(message));
        display.reserve(display.size() + delta.size());
    }
    SessionDatabase::Transaction transaction(db);
    insert(messages, time, count());
    if (info) storeInfo(*info);
    if (branch) saveBtw(*branch);
    transaction.commit();
    if (displayLoaded) for (auto& message : delta) display.push_back(std::move(message));
}

void SessionJournal::append(const std::vector<Message>& messages, std::uint64_t time) {
    if (messages.empty()) return;
    auto metadata = info();
    if (metadata) metadata->updatedAt = time;
    commit(messages, time, metadata ? &*metadata : nullptr);
}
void SessionJournal::save(const std::vector<Message>& messages, const SessionInfo& info) { commit(messages, info.updatedAt, &info); }
std::optional<SessionInfo> SessionJournal::info() const {
    Statement statement(db, "SELECT data FROM session_info WHERE singleton=1");
    if (!statement.step()) return std::nullopt;
    const auto data = Json::parse(statement.text(0));
    auto info = data.get<SessionInfo>();
    if (data.contains("created_worktrees")) data.at("created_worktrees").get_to(info.createdWorktrees);
    if (const auto it = data.find("linked_worktree"); it != data.end())
        info.linkedWorktree = {it->at("root").get<std::string>(), it->at("primary").get<std::string>()};
    if (const auto it = data.find("recovery"); it != data.end())
        info.recovery = TurnRecovery{it->at("epoch"), it->at("turn"), it->at("construction"), it->at("waiting")};
    return info;
}
std::optional<TurnRecovery> SessionJournal::takeRecovery() {
    // Consume before loading an agent. A second crash must not keep starting
    // the same turn, even if it happens during context preparation.
    SessionDatabase::Transaction transaction(db);
    auto stored = info();
    if (!stored || !stored->recovery || stored->id != directory.filename()) return {};
    auto recovery = std::exchange(stored->recovery, std::nullopt);
    storeInfo(*stored);
    transaction.commit();
    return recovery;
}
void SessionJournal::publishInfo() const {
    const auto metadata = info();
    if (!metadata) return;
    const auto target = directory / "info.json";
    const auto temporary = directory / "info.json.tmp";
    std::ofstream stream;
    stream.exceptions(std::ios::failbit | std::ios::badbit);
    stream.open(temporary, std::ios::binary | std::ios::trunc);
    Json data = *metadata;
    if (!metadata->workspaceVisits.empty()) data["workspace_visits"] = metadata->workspaceVisits;
    stream << data.dump(2) << '\n';
    stream.close();
    std::filesystem::rename(temporary, target);
    if (metadata->discussionId.empty()) invalidateCatalog();
}

const std::vector<Message>& SessionJournal::summaries(core::CancellationCheck cancelled) const {
    core::checkCancellation(cancelled);
    if (!displayLoaded) {
        std::vector<Message> loaded;
        Statement statement(db, "SELECT summary FROM messages ORDER BY position");
        while (statement.step()) {
            core::checkCancellation(cancelled);
            loaded.push_back(Json::parse(statement.text(0)).get<Message>());
            ++readSummaryRows;
        }
        display = std::move(loaded);
        displayLoaded = true;
    }
    return display;
}
std::size_t SessionJournal::count() const {
    Statement statement(db, "SELECT COALESCE(MAX(position)+1,0) FROM messages");
    statement.step();
    return static_cast<std::size_t>(statement.integer(0));
}
std::uint64_t SessionJournal::updatedAt() const {
    Statement statement(db, "SELECT updated_at FROM messages ORDER BY position DESC LIMIT 1");
    return statement.step() ? static_cast<std::uint64_t>(statement.integer(0)) : 0;
}
bool SessionJournal::isFlowJob() const {
    // Both agent and validation jobs start with this private marker. Forks do not.
    Statement query(db, "SELECT 1 FROM messages WHERE position=0 AND role=? AND id=?");
    query.bind(1, static_cast<std::int64_t>(MessageRole::SYSTEM));
    query.bind(2, "flow_system_" + directory.filename().string());
    return query.step();
}
std::optional<std::int64_t> SessionJournal::flowActivity() const {
    // Probe the endpoints by primary key, without reading message bodies or summaries.
    Statement query(db, "SELECT updated_at FROM messages WHERE position=(SELECT MAX(position) FROM messages)"
        " AND typeof(updated_at)='integer' AND updated_at>0");
    if (!isFlowJob() || !query.step()) return {};
    const auto time = query.integer(0);
    const auto stored = info();
    if (!stored || stored->id != directory.filename() || stored->updatedAt != static_cast<std::uint64_t>(time) ||
        !stored->discussionId.empty() || !stored->implementationIds.empty() || !stored->activeImplementationId.empty() ||
        stored->frozen || stored->ephemeral || stored->recovery || navigationPending()) return {};
    return time;
}
std::uintmax_t SessionJournal::sizeBytes() const {
    Statement statement(db, "SELECT COALESCE(SUM(length(CAST(body AS BLOB))),0) FROM messages");
    statement.step();
    return static_cast<std::uintmax_t>(statement.integer(0));
}
std::uintmax_t SessionJournal::bytesRead() const { return readBytes; }
std::function<Message(std::size_t)> SessionJournal::reader(core::CancellationCheck cancelled, bool pixels) const {
    return [this, cancelled = std::move(cancelled), pixels](std::size_t index) {
        core::checkCancellation(cancelled);
        Statement statement(db, "SELECT body FROM messages WHERE position=?");
        statement.bind(1, static_cast<std::int64_t>(index));
        if (!statement.step()) throw std::out_of_range("Unknown session message");
        auto body = statement.text(0);
        readBytes += body.size();
        core::checkCancellation(cancelled);
        auto message = Json::parse(body).get<Message>();
        if (pixels) for (auto& image : message.images) image.data = readImage(image.id).data;
        return message;
    };
}
std::vector<Message> SessionJournal::readAll(core::CancellationCheck cancelled) const {
    const auto total = count();
    auto read = reader(std::move(cancelled));
    std::vector<Message> result;
    for (std::size_t i = 0; i < total; ++i) result.push_back(read(i));
    return result;
}
std::vector<Message> SessionJournal::readFrom(std::size_t start) const {
    const auto total = count();
    auto read = reader();
    std::vector<Message> result;
    for (auto i = start; i < total; ++i) result.push_back(read(i));
    return result;
}
std::string SessionJournal::lastUserMessage() const {
    Statement statement(db, "SELECT position FROM messages WHERE role=? ORDER BY position DESC LIMIT 1");
    statement.bind(1, static_cast<std::int64_t>(MessageRole::USER));
    if (!statement.step()) return {};
    const auto message = reader()(static_cast<std::size_t>(statement.integer(0)));
    std::string result;
    for (const auto& part : message.content) if (const auto* text = std::get_if<TextContent>(&part)) {
        if (!result.empty()) result += '\n';
        result += text->text;
    }
    return result;
}
std::vector<std::size_t> SessionJournal::diveMessagePositions(bool result, bool includeSingleAnswer) const {
    // Visible anchors exclude Activity, compaction and tool-only generations, even
    // when hundreds of them separate a request from its answer.
    constexpr auto END = std::numeric_limits<std::int64_t>::max();
    const auto recent = [&](std::int64_t after, std::int64_t before, std::size_t limit) {
        Statement rows(db, "SELECT r.source FROM history_visible v JOIN history_records r ON r.position=v.record "
            "WHERE v.position>? AND v.position<? ORDER BY v.position DESC LIMIT 200");
        rows.bind(1, after);
        rows.bind(2, before);
        std::vector<std::size_t> positions;
        while (positions.size() < limit && rows.step()) {
            const auto position = static_cast<std::size_t>(rows.integer(0));
            const auto message = displayIndex.summary(position);
            if (message.role != MessageRole::ASSISTANT && message.role != MessageRole::USER) continue;
            if (message.displayOnly() || message.userSkill || message.implementationPlan || message.objectivePlan) continue;
            positions.push_back(position);
        }
        std::ranges::reverse(positions);
        return positions;
    };
    if (result) return recent(-1, END, 20);

    // Probe the role index from both ends, not a trailing page that could miss
    // the original request or a turn with a long series of progress messages.
    Statement first(db, "SELECT m.position FROM messages m JOIN history_visible v ON v.id=m.id "
        "WHERE m.role=? ORDER BY m.position LIMIT 1");
    first.bind(1, static_cast<int>(MessageRole::USER));
    if (!first.step()) return {};
    std::vector<std::size_t> positions{static_cast<std::size_t>(first.integer(0))};
    Statement last(db, "SELECT m.position,v.position FROM messages m JOIN history_visible v ON v.id=m.id "
        "WHERE m.role=? ORDER BY m.position DESC LIMIT 2");
    last.bind(1, static_cast<int>(MessageRole::USER));
    if (!last.step() || (!includeSingleAnswer && last.integer(0) == first.integer(0))) return positions;
    auto before = END;
    do {
        if (last.integer(0) != first.integer(0)) positions.push_back(last.integer(0));
        const auto answer = recent(last.integer(1), before, 1);
        if (!answer.empty()) positions.push_back(answer.front());
        before = last.integer(1);
    } while (last.step());
    std::ranges::sort(positions);
    return positions;
}
std::optional<std::int64_t> SessionJournal::validationBoundary(const std::string& sessionId) const {
    // Older continuations used a system marker after the copied history.
    Statement boundary(db, "SELECT position FROM messages WHERE id=? AND role IN (?,?)");
    boundary.bind(1, "flow_validation_" + sessionId);
    boundary.bind(2, static_cast<std::int64_t>(MessageRole::SYSTEM));
    boundary.bind(3, static_cast<std::int64_t>(MessageRole::USER));
    if (!boundary.step()) return std::nullopt;
    return boundary.integer(0);
}
std::string SessionJournal::validationDiscussion(const std::string& sessionId) const {
    const auto boundary = validationBoundary(sessionId);
    if (!boundary) throw std::logic_error("Not a human validation session");
    // Hand off only the visible discussion, never tool payloads, reasoning or permission events.
    Statement rows(db, "SELECT position FROM messages WHERE position>? AND role IN (?,?) ORDER BY position");
    rows.bind(1, *boundary);
    rows.bind(2, static_cast<std::int64_t>(MessageRole::USER));
    rows.bind(3, static_cast<std::int64_t>(MessageRole::ASSISTANT));
    auto read = reader({}, false);
    std::string result;
    while (rows.step()) {
        const auto message = read(rows.integer(0));
        if (message.displayOnly() || message.compaction) continue;
        std::string text;
        const auto verdict = message.metadata && message.metadata->flowSuccess ? FlowResult::parse(message) : std::nullopt;
        if (verdict) text = verdict->output;
        else for (const auto& part : message.content)
            if (const auto* content = std::get_if<TextContent>(&part)) text += content->text;
        if (text.empty()) continue;
        result += message.role == MessageRole::USER ? "\n\nUser: " : "\n\nAssistant: ";
        result += text;
    }
    if (result.empty()) return result;

    // Use this journal's verified before/after states, not a diff of the current
    // checkout (which can include the source agent's or a sibling's changes).
    Statement turns(db, "SELECT body FROM undo_turns WHERE undone=0 AND json_extract(body,'$.start')>? ORDER BY id");
    turns.bind(1, *boundary);
    std::map<std::string, SnapshotEdit> files;
    while (turns.step()) {
        const auto turn = Json::parse(turns.text(0)).get<TurnSnapshot>();
        for (const auto& edit : turn.edits) if (edit.complete) {
            auto [entry, inserted] = files.emplace(edit.path, edit);
            if (!inserted) entry->second.after = edit.after;
        }
    }
    std::string changes;
    for (const auto& [path, edit] : files) {
        if (edit.before == edit.after) continue;
        changes += !edit.before.exists ? "\n- Created " : !edit.after.exists ? "\n- Deleted " : "\n- Modified ";
        changes += path;
    }
    // Bash has no explicit edit paths. Include only recorded Git observations.
    for (const auto& path : walkthrough::changedPaths(directory.parent_path(), sessionId)) {
        if (!std::ranges::any_of(files, [&](const auto& file) { return file.first.ends_with("/" + path); }))
            changes += "\n- Changed " + path;
    }
    if (!changes.empty()) result += "\n\nChanges during validation:" + changes;
    return result;
}
bool SessionJournal::objectivePlanReady() const {
    const auto& messages = summaries();
    for (auto it = messages.rbegin(); it != messages.rend(); ++it) {
        if (it->objectiveCompleted) return false;
        if (it->objectivePlan) return true;
    }
    return false;
}
bool SessionJournal::implementationPlanReady() const { return planReady(true); }
bool SessionJournal::planReady(bool implementation) const {
    Statement user(db, "SELECT position,summary FROM messages WHERE role=? ORDER BY position DESC LIMIT 1");
    user.bind(1, static_cast<std::int64_t>(MessageRole::USER));
    if (!user.step()) return false;
    const auto metadata = Json::parse(user.text(1)).get<Message>().userMetadata.value_or(UserMessageMetadata{});
    // Any planning exchange can publish a structured implementation plan, not
    // only the dedicated generation request. A later exchange still invalidates it.
    if (!implementation && !metadata.saneRequest) return false;
    const auto userPosition = user.integer(0);
    Statement assistant(db, "SELECT position,summary FROM messages WHERE role=? ORDER BY position DESC");
    assistant.bind(1, static_cast<std::int64_t>(MessageRole::ASSISTANT));
    while (assistant.step()) {
        if (assistant.integer(0) <= userPosition) return false;
        const auto message = Json::parse(assistant.text(1)).get<Message>();
        if (message.compaction) continue;
        if (message.recap || std::any_of(message.content.begin(), message.content.end(), [](const auto& part) {
            return std::holds_alternative<TextContent>(part) && !std::get<TextContent>(part).text.empty();
        })) return implementation ? message.implementationPlan.has_value() : message.objectivePlan;
    }
    return false;
}
Message SessionJournal::summarize(const Message& message) {
    Message result{message.id, message.role, {}, message.metadata, message.userMetadata, message.compaction};
    result.elapsedMs = message.elapsedMs;
    result.manualApproval = message.manualApproval;
    if (message.backgroundResult) result.backgroundResult = SessionHistoryView::backgroundSummary(*message.backgroundResult);
    if (message.turnOutcome) result.turnOutcome = TurnOutcome{message.turnOutcome->status, {}};
    result.modelCall = message.modelCall;
    result.recap = message.recap;
    result.objectivePlan = message.objectivePlan;
    result.objectiveCompleted = message.objectiveCompleted;
    result.implementationPlan = message.implementationPlan;
    result.userSkill = message.userSkill;
    result.images = message.images;
    for (auto& image : result.images) image.data.clear();
    for (const auto& part : message.content) {
        if (const auto* text = std::get_if<TextContent>(&part))
            result.content.push_back(TextContent{text->text.find_first_not_of(" \r\n\t") == std::string::npos ? "" : "x"});
        else if (const auto* reasoning = std::get_if<ReasoningContent>(&part))
            result.content.push_back(ReasoningContent{reasoning->text && !reasoning->text->empty() ? std::optional<std::string>{"x"} : std::nullopt});
        else if (const auto* call = std::get_if<ToolCallContent>(&part)) {
            ToolCallContent value{call->callId, call->toolName};
            value.arguments.update(SessionHistoryView::fileArguments(call->toolName, call->arguments));
            if (const auto command = SessionHistoryView::skillScriptCommand(call->toolName, call->arguments))
                value.arguments["command"] = *command;
            if (call->toolName == "skill" && call->arguments.contains("name"))
                value.arguments["name"] = call->arguments["name"];
            result.content.push_back(std::move(value));
        } else if (const auto* tool = std::get_if<ToolResultContent>(&part)) {
            ToolResultContent value{tool->callId, "", tool->isError};
            if (const auto image = SessionHistoryView::desktopImage(message, *tool)) image->project(value.metadata);
            if (tool->metadata.contains("approved_action")) {
                const auto& replay = tool->metadata.at("approved_action");
                value.metadata["approved_action"] = {{"id", replay.at("id")}, {"tool", replay.at("tool")}};
                const auto fileArguments = SessionHistoryView::fileArguments(replay.at("tool"), replay.value("arguments", Json::object()));
                if (!fileArguments.empty()) value.metadata["approved_action"]["arguments"] = fileArguments;
                if (const auto command = SessionHistoryView::skillScriptCommand(replay.at("tool"), replay.value("arguments", Json::object())))
                    value.metadata["approved_action"]["arguments"]["command"] = *command;
            }
            for (const auto* key : {"exit", "timedOut", "background_job", "cancelled", "started", "refused_message_id", "mcp_server", "mcp_tool"})
                if (tool->metadata.contains(key)) value.metadata[key] = tool->metadata[key];
            value.metadata.update(SessionHistoryView::fileMetadata(tool->metadata));
            if (const auto permissions = tool->metadata.find("permissions"); permissions != tool->metadata.end() && permissions->is_array()) {
                value.metadata["permissions"] = Json::array();
                for (const auto& permission : *permissions) {
                    auto brief = Json::object();
                    for (const auto* key : {"id", "decision", "confidence"})
                        if (permission.contains(key)) brief[key] = permission[key];
                    value.metadata["permissions"].push_back(std::move(brief));
                }
            }
            result.content.push_back(std::move(value));
        }
    }
    return result;
}
