#include "flow_store.hpp"
#include "../session/session_registry.hpp"
#include "../walkthrough/walkthrough.hpp"
#include <chrono>
#include <fcntl.h>
#include <unistd.h>

namespace {
namespace fs = std::filesystem;

fs::path staged(const fs::path& directory, const std::string& id) {
    if (id.size() != 32 || id.find_first_not_of("0123456789abcdef") != std::string::npos)
        throw std::runtime_error("Invalid job cleanup identifier");
    // Not a session identifier: no catalog or viewer can open a staged journal.
    return directory / (".flow-cleanup-" + id);
}

void syncDirectory(const fs::path& directory) {
    const int fd = ::open(directory.c_str(), O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (fd < 0) throw std::runtime_error("Cannot open job storage directory");
    const auto status = ::fsync(fd);
    ::close(fd);
    if (status != 0) throw std::runtime_error("Cannot sync job storage directory");
}
}

std::int64_t FlowRetention::cutoff(std::int64_t now) const {
    using namespace std::chrono;
    if (amount < 1 || amount > 9999 || (unit != "days" && unit != "months"))
        throw std::invalid_argument("Choose 1 to 9999 days or months");
    const sys_time<milliseconds> instant{milliseconds{now}};
    if (unit == "days") return (instant - days{amount}).time_since_epoch().count();
    const auto date = floor<days>(instant);
    auto earlier = year_month_day{date} - months{amount};
    if (!earlier.ok()) earlier = earlier.year() / earlier.month() / last;
    return (sys_days{earlier} + (instant - date)).time_since_epoch().count();
}

void FlowStore::initializeRetention(SessionRegistry& registry) {
    // Build once at daemon startup from journal metadata, never transcript bodies.
    for (const auto& [id, _] : ownedSessions())
        if (const auto stamp = registry.flowActivity(id)) noteActivity(id, *stamp);
}

void FlowStore::noteActivity(const std::string& id, std::int64_t timestamp) {
    if (!ownsSession(id) || timestamp <= 0) return;
    if (auto found = activity.find(id); found != activity.end()) oldest.erase({found->second, id});
    activity[id] = timestamp;
    oldest.emplace(timestamp, id);
}

// The intent precedes all renames. Ownership in the same SQLite transaction as
// the job links determines recovery: roll back staging or finish reclamation.
void FlowStore::recoverCleanup() {
    cleanupPending = true;
    const auto directory = path.parent_path();
    SessionDatabase db(directory / "flows.sqlite");
    std::vector<std::string> ids;
    {
        SessionDatabase::Statement pending(db, "SELECT id FROM cleanup");
        while (pending.step()) ids.push_back(pending.text(0));
    }
    for (const auto& id : ids) {
        const auto tomb = staged(directory, id);
        if (ownsSession(id)) {
            if (!fs::exists(tomb)) continue;
            if (fs::exists(directory / id)) throw std::runtime_error("Cannot restore staged job conversation");
            fs::rename(tomb, directory / id);
        } else {
            walkthrough::forget(directory, id);
            fs::remove_all(tomb);
        }
    }
    if (!ids.empty()) {
        syncDirectory(directory);
        db.execute("DELETE FROM cleanup");
    }
    cleanupPending = false;
}

std::size_t FlowStore::purge(SessionRegistry& registry, const FlowRetention& threshold) {
    const auto cutoff = threshold.cutoff(now());
    const auto directory = path.parent_path();
    if (directory != registry.storageDirectory()) throw std::logic_error("Mismatched job storage directory");
    if (cleanupPending) recoverCleanup();
    retentionError.clear();
    if (oldest.empty() || oldest.begin()->first >= cutoff) return 0;
    const auto needed = neededSessions();
    std::vector<std::string> expired;
    for (const auto& [stamp, id] : oldest) {
        if (stamp >= cutoff) break;
        if (!needed.contains(id)) expired.push_back(id);
    }
    // On the registry event loop, with no suspension between the final check
    // and staging. A resume, lease or write since indexing always wins.
    std::erase_if(expired, [&](const std::string& id) {
        if (!ownsSession(id) || !registry.canPurgeFlowSession(id)) return true;
        const auto latest = registry.flowActivity(id);
        if (!latest) return true;
        noteActivity(id, *latest);
        return *latest >= cutoff;
    });
    if (expired.empty()) return 0;
    {
        SessionDatabase db(directory / "flows.sqlite");
        SessionDatabase::Transaction transaction(db);
        for (const auto& id : expired) {
            if (fs::exists(fs::symlink_status(staged(directory, id)))) throw std::runtime_error("Job cleanup path already exists");
            SessionDatabase::Statement intent(db, "INSERT INTO cleanup VALUES(?)");
            intent.bind(1, id);
            intent.step();
        }
        transaction.commit();
    }
    cleanupPending = true;
    try {
        for (const auto& id : expired) fs::rename(directory / id, staged(directory, id));
        syncDirectory(directory);
        forgetSessions(expired);
    } catch (...) {
        recoverCleanup();
        throw;
    }
    for (const auto& id : expired) {
        oldest.erase({activity.at(id), id});
        activity.erase(id);
    }
    SessionJournal::invalidateCatalog();
    registry.publishSessionActivity(true);
    recoverCleanup();
    return expired.size();
}
