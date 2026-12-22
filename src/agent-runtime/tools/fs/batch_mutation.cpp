#include "batch_mutation.hpp"
#include "common.hpp"
#include "version.hpp"

#include <cerrno>
#include <cstdio>
#include <cstdlib>
#include <exception>
#include <fcntl.h>
#include <set>
#include <stdexcept>
#include <sys/stat.h>
#include <unistd.h>

namespace fs_tools {
namespace {
namespace fs = std::filesystem;

struct Identity {
    dev_t device;
    ino_t inode;
    mode_t mode;
    bool operator==(const Identity&) const = default;
};

Identity identity(const fs::path& path) {
    struct stat status{};
    if (::lstat(path.c_str(), &status) != 0)
        throw fs::filesystem_error("Cannot inspect file", path, std::error_code(errno, std::generic_category()));
    return {status.st_dev, status.st_ino, status.st_mode};
}

[[noreturn]] void changed(const fs::path& path) {
    throw std::runtime_error("File changed while preparing edit: " + path.string() + ". Read it again before editing.");
}

void requireAbsent(const fs::path& path) {
    // exists(path) follows dangling symlinks, which must not be overwritten.
    if (fs::exists(fs::symlink_status(path)))
        throw std::runtime_error("Destination already exists: " + path.string());
}

struct Paths {
    fs::path source;
    fs::path target;
    fs::path content;
    fs::path destinationRoot;
    Identity directory{};
    Identity leaf{};
    Identity file{};
    fs::file_time_type modified{};
    bool operator==(const Paths&) const = default;
};

Paths resolvePaths(const BatchChange& change, const Paths* expected = nullptr) {
    Paths paths;
    if (change.before) {
        paths.content = fs::canonical(change.path);
        paths.file = identity(paths.content);
        if (!S_ISREG(paths.file.mode)) throw std::runtime_error("Not a regular file: " + change.path.string());
        paths.modified = fs::last_write_time(paths.content);
        // Updates follow a symlink. Deletes and moves remove the link, not its referent.
        paths.source = change.after && !change.moveTo ? paths.content :
            fs::canonical(change.path.parent_path()) / change.path.filename();
        paths.leaf = identity(paths.source);
    }
    if (!change.before || change.moveTo) {
        const auto& destination = change.moveTo ? *change.moveTo : change.path;
        requireAbsent(destination);
        paths.target = fs::weakly_canonical(destination.parent_path()) / destination.filename();
        // Missing parents are created only after permission. Keep the identity
        // of the existing ancestor across staging, even as the directory grows.
        paths.destinationRoot = expected ? expected->destinationRoot : paths.target.parent_path();
        while (!fs::exists(fs::symlink_status(paths.destinationRoot)))
            paths.destinationRoot = paths.destinationRoot.parent_path();
        paths.directory = identity(paths.destinationRoot);
        if (!S_ISDIR(paths.directory.mode))
            throw std::runtime_error("Not a directory: " + paths.destinationRoot.string());
    } else if (change.after) {
        paths.target = paths.source;
        if (::access(paths.target.c_str(), W_OK) != 0)
            throw std::runtime_error("File is not writable: " + paths.target.string());
    }
    return paths;
}

void validate(const BatchChange& change, const Paths& paths) {
    const auto current = resolvePaths(change, &paths);
    if (current.content != paths.content) changed(change.path);
    if (change.before) {
        const auto actual = readText(paths.content);
        if (actual != *change.before)
            throw std::runtime_error("Version conflict in " + change.path.string() + ": expected " +
                contentVersion(*change.before) + ", found " + contentVersion(actual) + ". Read affected lines again.");
    }
    if (current != paths) changed(change.path);
}

// Never overwrite: a new destination must still be absent at publication,
// and an update atomically exchanges its old contents for the staged file.
enum class Rename { Exclusive, Exchange };

void moveFile(const fs::path& from, const fs::path& to, Rename mode = Rename::Exclusive) {
#ifdef __APPLE__
    const int result = ::renamex_np(from.c_str(), to.c_str(), mode == Rename::Exchange ? RENAME_SWAP : RENAME_EXCL);
#else
    const int result = ::renameat2(AT_FDCWD, from.c_str(), AT_FDCWD, to.c_str(),
        mode == Rename::Exchange ? RENAME_EXCHANGE : RENAME_NOREPLACE);
#endif
    if (result != 0)
        throw fs::filesystem_error("Cannot move file", from, to, std::error_code(errno, std::generic_category()));
}

// Private scratch directories on the same filesystem as each affected leaf
// keep backup renames local, even for moves between filesystems.
struct Staging {
    std::vector<fs::path> created;
    std::vector<fs::path> scratch;

    void createParents(const fs::path& parent) {
        if (fs::is_directory(parent)) return;
        requireAbsent(parent);
        createParents(parent.parent_path());
        if (fs::create_directory(parent)) created.push_back(parent);
    }

    fs::path reserve(const fs::path& parent) {
        auto pattern = (parent / ".sos-edit-XXXXXX").string();
        if (!::mkdtemp(pattern.data()))
            throw fs::filesystem_error("Cannot stage edit", parent, std::error_code(errno, std::generic_category()));
        return scratch.emplace_back(pattern) / "file";
    }

    void cleanup(bool committed, std::string& errors) {
        for (const auto& dir : scratch)
            if (::rmdir(dir.c_str()) != 0 && errno != ENOENT) errors += "\nInspect temporary directory: " + dir.string();
        if (!committed) {
            for (auto it = created.rbegin(); it != created.rend(); ++it)
                if (::rmdir(it->c_str()) != 0 && errno != ENOENT) errors += "\nCould not remove directory: " + it->string();
        }
    }
};

struct Pending {
    const BatchChange& change;
    const Paths& paths;
    fs::path backup;
    fs::path output;
    Identity staged{};
    bool removed = false;
    bool published = false;

    Pending(const BatchChange& change, const Paths& paths) : change(change), paths(paths) {}

    bool update() const { return paths.source == paths.target; }

    void stage(Staging& staging) {
        if (change.before && !update()) backup = staging.reserve(paths.source.parent_path());
        if (!change.after) return;
        staging.createParents(paths.target.parent_path());
        output = staging.reserve(paths.target.parent_path());
        if (update()) backup = output.parent_path() / "rollback";
        writeText(output, *change.after);
        if (change.before) fs::permissions(output, static_cast<fs::perms>(paths.file.mode & 0777));
        staged = identity(output);
    }

    void publish() {
        if (resolvePaths(change, &paths) != paths) changed(change.path);
        if (update()) {
            moveFile(output, paths.target, Rename::Exchange);
            backup.swap(output); // The old file is now where the staged output was.
            removed = published = true;
        } else if (change.before) {
            moveFile(paths.source, backup);
            removed = true;
        }
        if (removed) {
            // Validate what was actually detached, not just what we saw before rename.
            if (identity(backup) != paths.leaf || readText(S_ISLNK(paths.leaf.mode) ? paths.content : backup) != *change.before)
                changed(change.path);
        }
        if (!published && change.after) {
            moveFile(output, paths.target);
            published = true;
        }
    }

    void withdraw() {
        // A concurrent edit, even an in-place write to our inode, wins over rollback.
        if (identity(paths.target) != staged || readText(paths.target) != *change.after) changed(paths.target);
        moveFile(paths.target, output);
        try {
            if (identity(output) != staged || readText(output) != *change.after) changed(paths.target);
        } catch (...) {
            moveFile(output, paths.target);
            throw;
        }
        published = false;
    }

    void rollback(std::string& errors) {
        try { if (published) withdraw(); }
        catch (const std::exception& error) {
            errors += "\nCould not withdraw " + paths.target.string() + ": " + error.what();
            if (update()) errors += " Original saved at " + backup.string();
        }
        // If another writer removed or replaced our update, preserve that
        // decision and keep the original in scratch for manual recovery.
        if (update() && published) return;
        try { if (removed) moveFile(backup, paths.source); }
        catch (const std::exception& error) { errors += "\n" + std::string(error.what()); }
    }
};
}

struct BatchMutation::Entry {
    BatchChange change;
    Paths paths;
};

BatchMutation::BatchMutation(std::vector<Entry> entries) : entries(std::move(entries)) {}
BatchMutation::~BatchMutation() = default;

BatchMutation prepareBatch(std::vector<BatchChange> changes, const ToolContext& context) {
    std::vector<BatchMutation::Entry> entries;
    std::set<fs::path> claimed;
    std::set<std::pair<dev_t, ino_t>> files;
    for (auto& change : changes) {
        checkpoint(context);
        if (!change.path.is_absolute() || !change.path.has_filename() ||
            (change.moveTo && (!change.moveTo->is_absolute() || !change.moveTo->has_filename())) ||
            (!change.before && !change.after) || (change.moveTo && (!change.before || !change.after)))
            throw std::invalid_argument("Invalid edit operation: " + change.path.string());
        auto paths = resolvePaths(change);
        if (change.before) {
            if (!files.emplace(paths.file.device, paths.file.inode).second)
                throw std::invalid_argument("Repeated edit path: " + change.path.string());
            claimed.insert(paths.content);
        }
        if ((!change.before || change.moveTo) && !claimed.insert(paths.target).second)
            throw std::invalid_argument("Repeated edit destination: " + paths.target.string());
        entries.push_back({std::move(change), std::move(paths)});
    }
    for (const auto& path : claimed) {
        for (auto parent = path.parent_path(); parent.has_relative_path(); parent = parent.parent_path())
            if (claimed.contains(parent)) throw std::invalid_argument("File is also a parent directory: " + parent.string());
    }
    return BatchMutation(std::move(entries));
}

void BatchMutation::revalidate(const ToolContext& context) const {
    for (const auto& entry : entries) {
        checkpoint(context);
        validate(entry.change, entry.paths);
    }
}

void BatchMutation::apply(const ToolContext& context) const {
    Staging staging;
    std::vector<Pending> pending;
    std::exception_ptr failure;
    std::string errors;
    try {
        revalidate(context); // The journal hook may itself have taken time.
        for (const auto& entry : entries) {
            checkpoint(context);
            pending.emplace_back(entry.change, entry.paths).stage(staging);
        }
        revalidate(context);
        for (auto& item : pending) {
            checkpoint(context);
            item.publish();
        }
        checkpoint(context);
    } catch (...) {
        failure = std::current_exception();
        for (auto it = pending.rbegin(); it != pending.rend(); ++it) it->rollback(errors);
    }
    for (const auto& item : pending) {
        if (!item.published && !item.output.empty()) ::unlink(item.output.c_str());
        if (!failure && item.removed) ::unlink(item.backup.c_str());
    }
    staging.cleanup(!failure, errors);
    if (!errors.empty()) throw IncompleteMutation((failure ? "Edit failed; rollback may be partial." :
        "Edit applied, but cleanup was incomplete.") + errors);
    if (failure) std::rethrow_exception(failure);
}
}
