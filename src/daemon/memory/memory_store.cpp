#include "memory_store.hpp"
#include "../session/session_database.hpp"
#include "../snapshots/git_snapshot.hpp"
#include <agent-runtime/common/path_resolution.hpp>
#include <agent-runtime/tools/common/output_capture.hpp>
#include <algorithm>
#include <cerrno>
#include <fcntl.h>
#include <mutex>
#include <regex>
#include <stdexcept>
#include <sys/stat.h>
#include <unistd.h>

namespace {
namespace fs = std::filesystem;
using Statement = SessionDatabase::Statement;

std::string repositoryKey(const fs::path& workspace) {
    if (!fs::is_directory(workspace)) throw std::invalid_argument("Memory requires an existing workspace");
    const auto root = GitSnapshot::discover(workspace);
    if (!root) return "folder:" + fs::canonical(workspace).string();
    return "git:" + GitSnapshot::commonDirectory(*root).string();
}

SessionDatabase connect(const fs::path& path) {
    struct stat status{};
    if (::lstat(path.c_str(), &status) != 0 || !S_ISREG(status.st_mode) || status.st_nlink != 1 ||
        status.st_uid != ::geteuid() || (status.st_mode & 0777) != 0600)
        throw std::runtime_error("Memory storage must be an owner-only regular file");
    return SessionDatabase(path);
}

}

void validateMemoryText(const std::string& value, const std::string& field, std::size_t limit) {
    if (value.size() > limit || value.find_first_not_of(" \t\r\n") == std::string::npos)
        throw std::invalid_argument("Memory " + field + " must be nonblank and at most " + std::to_string(limit) + " bytes");
    if (std::ranges::any_of(value, [](unsigned char c) { return c < ' ' && c != '\t' && c != '\n' && c != '\r'; }) ||
        tool_output::utf8(value) != value)
        throw std::invalid_argument("Memory " + field + " must be valid text");

    // Catch common accidental pastes, without echoing any of the input in errors.
    static const std::regex SECRET(
        R"(-----BEGIN [A-Z0-9 ]{0,32}PRIVATE KEY-----|\bBearer\s{1,32}[a-z0-9._~+/-]{6}|)"
        R"(\b(sk-|gh[pousr]_|github_pat_|glpat-|xox[baprs]-|AKIA|AIza)[a-z0-9_-]{8}|)"
        R"((password|passwd|secret|token|api[-_ ]?key|private[-_ ]?key|access[-_ ]?key)["']?\s{0,32}[:=]\s{0,32}["']?[^\s"']|)"
        R"(://[^\s/:@]{1,128}:[^\s/@]{1,128}@)", std::regex::icase);
    if (std::regex_search(value, SECRET)) throw std::invalid_argument("Memory cannot contain credentials or secrets");
}

namespace {
void bindFields(Statement& query, const MemoryEntry& entry) {
    validateMemoryText(entry.title, "title", MemoryStore::MAX_TITLE_BYTES);
    validateMemoryText(entry.description, "description", MemoryStore::MAX_DESCRIPTION_BYTES);
    validateMemoryText(entry.content, "content", MemoryStore::MAX_CONTENT_BYTES);
    query.bind(1, entry.title);
    query.bind(2, entry.description);
    query.bind(3, entry.content);
}

MemoryEntry row(const Statement& query) {
    return {query.text(0), query.text(1).empty() ? "global" : "repository", query.text(2),
        query.text(3), query.text(4), query.text(5), query.text(6)};
}

MemoryEntry single(Statement& query) {
    if (!query.step()) throw std::invalid_argument("Memory entry not found");
    auto result = row(query);
    // RETURNING yields its row before the implicit transaction finishes.
    if (query.step()) throw std::logic_error("Expected a single memory entry");
    return result;
}

MemoryEntry readEntry(SessionDatabase& db, const std::string& repository, const std::string& id) {
    Statement query(db, "SELECT id,scope_key,title,description,content,date,source_session FROM memories "
        "WHERE id=? AND scope_key IN ('',?)");
    query.bind(1, id);
    query.bind(2, repository);
    return single(query);
}
}

MemoryStore::MemoryStore(const fs::path& workspace)
    : path(PathResolution::memoryFile()), repository(repositoryKey(workspace)) {
    // Serialize the initial switch to WAL. SQLite also uses the database's mode
    // for the journal and shared memory files, so create it privately up front.
    static std::mutex initialization;
    const std::lock_guard lock(initialization);
    fs::create_directories(path.parent_path());
    const int fd = ::open(path.c_str(), O_CREAT | O_EXCL | O_RDWR | O_CLOEXEC | O_NOFOLLOW, 0600);
    if (fd >= 0) ::close(fd);
    else if (errno != EEXIST) throw std::runtime_error("Cannot create memory storage");
    auto db = connect(path);
    db.execute("CREATE TABLE IF NOT EXISTS memories("
        "id TEXT PRIMARY KEY NOT NULL DEFAULT(lower(hex(randomblob(16)))), scope_key TEXT NOT NULL, "
        "title TEXT NOT NULL, description TEXT NOT NULL, content TEXT NOT NULL, "
        "date TEXT NOT NULL DEFAULT(strftime('%Y-%m-%dT%H:%M:%fZ','now')), source_session TEXT NOT NULL);"
        "CREATE INDEX IF NOT EXISTS memory_by_scope ON memories(scope_key,date);");
}

std::string MemoryStore::scopeKey(const std::string& scope) const {
    if (scope == "global") return {};
    if (scope == "repository") return repository;
    throw std::invalid_argument("Memory scope must be global or repository");
}

std::vector<MemoryEntry> MemoryStore::list(const std::string& scope, std::size_t limit) const {
    auto db = connect(path);
    Statement query(db, "SELECT id,scope_key,title,description,'',date,source_session FROM memories "
        "WHERE scope_key=? ORDER BY date DESC,rowid DESC LIMIT ?");
    query.bind(1, scopeKey(scope));
    query.bind(2, std::min<std::size_t>(limit, INT64_MAX));
    std::vector<MemoryEntry> result;
    while (query.step()) result.push_back(row(query));
    return result;
}

MemoryEntry MemoryStore::read(const std::string& id) const {
    auto db = connect(path);
    return readEntry(db, repository, id);
}

MemoryEntry MemoryStore::save(const MemoryEntry& entry) {
    if (!entry.id.empty()) throw std::invalid_argument("New memory entries cannot specify an ID");
    if (!entry.sourceSession.empty()) validateMemoryText(entry.sourceSession, "source session", 128);
    auto db = connect(path);
    Statement query(db, "INSERT INTO memories(title,description,content,scope_key,source_session) VALUES(?,?,?,?,?) "
        "RETURNING id,scope_key,title,description,content,date,source_session");
    bindFields(query, entry);
    query.bind(4, scopeKey(entry.scope));
    query.bind(5, entry.sourceSession);
    return single(query);
}

MemoryUpdate MemoryStore::update(const MemoryEntry& entry, const std::function<void()>& check) {
    auto db = connect(path);
    // Reserve the writer before reading: another conversation may edit this same entry.
    SessionDatabase::Transaction transaction(db);
    auto before = readEntry(db, repository, entry.id);
    if (!entry.scope.empty() && entry.scope != before.scope) throw std::invalid_argument("Memory entry not found");
    Statement query(db, "UPDATE memories SET title=?,description=?,content=?,date=strftime('%Y-%m-%dT%H:%M:%fZ','now') "
        "WHERE id=? AND scope_key=? RETURNING id,scope_key,title,description,content,date,source_session");
    bindFields(query, entry);
    query.bind(4, entry.id);
    query.bind(5, scopeKey(before.scope));
    if (check) check();
    auto after = single(query);
    transaction.commit();
    return {std::move(before), std::move(after)};
}

void MemoryStore::remove(const std::string& id) {
    auto db = connect(path);
    Statement query(db, "DELETE FROM memories WHERE id=? AND scope_key IN ('',?) RETURNING id");
    query.bind(1, id);
    query.bind(2, repository);
    if (!query.step()) throw std::invalid_argument("Memory entry not found");
    query.step();
}
