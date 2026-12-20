#include "agent_worktree.hpp"
#include "worktree_listing.hpp"
#include "../snapshots/git_snapshot.hpp"
#include <agent-runtime/common/path_resolution.hpp>
#include <cerrno>
#include <dirent.h>
#include <fcntl.h>
#include <openssl/sha.h>
#include <sys/stat.h>
#include <unistd.h>
#include <string_view>
#include <set>
#include <charconv>
#include <limits>

extern char** environ;
namespace fs = std::filesystem;

namespace {
std::string fingerprint(const std::string& value, std::size_t bytes = SHA256_DIGEST_LENGTH) {
    unsigned char hash[SHA256_DIGEST_LENGTH];
    SHA256(reinterpret_cast<const unsigned char*>(value.data()), value.size(), hash);
    constexpr char HEX[] = "0123456789abcdef";
    std::string result;
    for (std::size_t i = 0; i < bytes; ++i) {
        result += HEX[hash[i] >> 4];
        result += HEX[hash[i] & 15];
    }
    return result;
}

// Git can unregister a worktree even when unlinking an ignored cache fails.
// Prepare directories before removal, never files (which may be hard-linked).
// Pin each parent and refuse symlinks even if an entry changes during the walk.
void prepareDirectoryForRemoval(const fs::path& path, int parent = AT_FDCWD) {
    const auto name = parent == AT_FDCWD ? path : path.filename();
    const int fd = ::openat(parent, name.c_str(), O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
    const auto failure = [&] {
        return fs::filesystem_error("Cannot prepare worktree directory for deletion", path,
                                    std::error_code(errno, std::generic_category()));
    };
    if (fd < 0) throw failure();
    struct Directory {
        int fd;
        DIR* stream;
        ~Directory() { if (stream) ::closedir(stream); else ::close(fd); }
    } directory{fd, ::fdopendir(fd)};
    if (!directory.stream) throw failure();

    struct stat status{};
    if (::fstat(fd, &status) != 0) throw failure();
    if (status.st_uid == ::geteuid() && !(status.st_mode & S_IWUSR) &&
        ::fchmod(fd, status.st_mode | S_IWUSR) != 0) throw failure();
    if (::faccessat(fd, ".", W_OK | X_OK, 0) != 0) throw failure();

    for (;;) {
        errno = 0;
        const auto* entry = ::readdir(directory.stream);
        if (!entry) {
            if (errno) throw failure();
            return;
        }
        if (entry->d_type != DT_DIR && entry->d_type != DT_UNKNOWN) continue;
        const std::string_view child(entry->d_name);
        if (child == "." || child == "..") continue;
        if (entry->d_type == DT_UNKNOWN) {
            if (::fstatat(fd, entry->d_name, &status, AT_SYMLINK_NOFOLLOW) != 0) throw failure();
            if (!S_ISDIR(status.st_mode)) continue;
        }
        prepareDirectoryForRemoval(path / child, fd);
    }
}
}

AgentWorktree::AgentWorktree(const fs::path& workspace) {
    const auto found = GitSnapshot::discover(workspace);
    if (!found) throw std::runtime_error("Worktree requires a Git repository");
    root = *found;
}

AgentWorktree::Location AgentWorktree::linkedLocation(const fs::path& workspace) {
    // Linked checkouts have a gitfile. Avoid spawning Git for ordinary folders and primary checkouts.
    try {
        auto folder = workspace;
        while (folder != folder.root_path() && !fs::exists(folder / ".git")) folder = folder.parent_path();
        if (!fs::is_regular_file(folder / ".git")) return {};
        const auto entries = AgentWorktree(folder).list();
        if (entries.front().value("bare", false)) return {};
        for (const auto& entry : entries) {
            if (!entry.value("primary", false) && !entry.value("internal", false) && entry.at("path") == folder.string())
                return {folder, fs::canonical(entries.front().at("path").get<std::string>())};
        }
    } catch (const std::exception&) {
        // Optional recovery metadata must not prevent entering a directory.
    }
    return {};
}

fs::path AgentWorktree::primaryForMissing(const fs::path& workspace) const {
    const auto entries = list();
    if (entries.front().value("bare", false)) return {};
    const auto primary = fs::canonical(entries.front().at("path").get<std::string>());
    if (AgentWorktree(primary).root != primary) return {};
    // Older journals have no saved Primary. Git may still list the missing checkout;
    // after `git worktree remove`, SOS storage still identifies its exact clone.
    for (const auto& entry : entries) {
        const fs::path path = entry.at("path").get<std::string>();
        if (!entry.value("primary", false) && !entry.value("internal", false) &&
            containsWorkspace(path, workspace) && !fs::exists(path)) return primary;
    }
    const auto storage = fs::weakly_canonical(repositoryStorageDirectory(primary));
    const auto relative = workspace.lexically_relative(storage);
    if (!relative.empty() && *relative.begin() != ".." && *relative.begin() != "." &&
        !fs::exists(storage / *relative.begin())) return primary;
    return {};
}

std::string AgentWorktree::git(const std::vector<std::string>& arguments) const {
    std::vector<std::string> args;
    for (auto variable = environ; *variable; ++variable) {
        const std::string entry(*variable);
        if (entry.starts_with("GIT_")) args.insert(args.end(), {"-u", entry.substr(0, entry.find('='))});
    }
    args.insert(args.end(), {"GIT_TERMINAL_PROMPT=0", "LC_ALL=C", "git", "-c", "core.hooksPath=/dev/null",
        "-c", "core.fsmonitor=false", "-c", "gc.auto=0", "-c", "maintenance.auto=false"});
    args.insert(args.end(), arguments.begin(), arguments.end());
    const auto result = core::runProcess("/usr/bin/env", args, root);
    if (result.exitCode || result.stopped || result.timedOut)
        throw std::runtime_error("Worktree Git operation failed: " + result.error);
    auto output = result.output;
    if (!output.empty() && output.back() == '\n') output.pop_back();
    return output;
}

nlohmann::json AgentWorktree::list() const {
    auto entries = nlohmann::json::array();
    const auto output = git({"worktree", "list", "--porcelain"});
    nlohmann::json entry;
    for (const auto& field : worktreeListingFields(output)) {
        if (field.starts_with("worktree ")) {
            if (!entry.is_null()) entries.push_back(entry);
            entry = {{"path", field.substr(9)}};
        } else if (field.starts_with("HEAD ")) entry["head"] = field.substr(5);
        else if (field.starts_with("branch ")) entry["branch"] = field.substr(7);
        else if (field == "detached") entry["detached"] = true;
        else if (field == "bare") entry["bare"] = true;
        else if (field.starts_with("prunable")) entry["prunable"] = true;
        else if (field == "locked" || field.starts_with("locked ")) entry["locked"] = true;
    }
    if (!entry.is_null()) entries.push_back(entry);
    if (entries.empty()) throw std::runtime_error("No primary worktree");
    entries.front()["primary"] = true;
    const auto storage = repositoryStorageDirectory(entries.front().at("path").get<std::string>());
    const auto internal = PathResolution::worktreesDirectory();
    for (auto& item : entries) {
        const fs::path path = item.at("path").get<std::string>();
        const auto canonical = fs::weakly_canonical(path);
        item["internal"] = !item.value("primary", false) && containsWorkspace(internal, canonical);
        item["external"] = !item.value("primary", false) &&
            (canonical.parent_path() != fs::weakly_canonical(storage) || fs::is_symlink(storage) || fs::is_symlink(path));
    }
    return entries;
}

AgentWorktree::DiskUsage AgentWorktree::diskUsage(const fs::path& path, const std::function<void()>& checkCancelled) {
    // Both BSD and GNU du support -sk. Count allocated space once per inode,
    // including ignored builds, without following symlinks or reading file data.
    if (!path.is_absolute() || !fs::is_directory(fs::symlink_status(path)))
        throw std::runtime_error("Worktree directory is unavailable");
    core::ProcessOptions options;
    options.timeout = std::chrono::minutes(5);
    options.environmentOverrides = {{"LC_ALL", "C"}};
    const auto result = core::runProcess("/usr/bin/du", {"-sk", path.string()}, "/", checkCancelled, {}, options);
    if (result.timedOut) throw std::runtime_error("Disk usage measurement timed out");
    const auto start = result.output.find_first_not_of(" \t");
    if (start == std::string::npos) throw std::runtime_error("du could not read this worktree");
    std::uintmax_t kib = 0;
    const auto end = result.output.data() + result.output.size();
    const auto [next, error] = std::from_chars(result.output.data() + start, end, kib);
    if (error != std::errc{} || next == end || (*next != '\t' && *next != ' ') || kib > std::numeric_limits<std::uintmax_t>::max() / 1024)
        throw std::runtime_error("Invalid disk usage reported by du");
    // A vanished or unreadable child can give du a nonzero exit with a usable subtotal.
    return {kib * 1024, result.exitCode != 0};
}

std::string AgentWorktree::identity(const fs::path& path) {
    // Git replaces the linked checkout's .git file on recreation, even when
    // the same branch is checked out at the same path. Commits leave it alone.
    struct stat status{};
    if (::lstat((path / ".git").c_str(), &status) || !S_ISREG(status.st_mode)) return {};
#ifdef __APPLE__
    const auto changed = status.st_ctimespec;
#else
    const auto changed = status.st_ctim;
#endif
    return fingerprint(std::to_string(status.st_dev) + ":" + std::to_string(status.st_ino) + ":" +
        std::to_string(changed.tv_sec) + ":" + std::to_string(changed.tv_nsec));
}

nlohmann::json AgentWorktree::deletionPlan(const std::vector<std::string>& paths) const {
    const auto entries = list();
    const auto& primary = entries.front();
    if (paths.empty() || primary.value("bare", false)) throw std::invalid_argument("Select a worktree with an available Primary");
    const auto home = fs::canonical(primary.at("path").get<std::string>());
    if (!fs::is_directory(home) || AgentWorktree(home).root != home)
        throw std::runtime_error("Primary is unavailable");
    auto targets = nlohmann::json::array();
    std::set<fs::path> seen;
    for (const auto& path : paths) {
        if (path.find('\0') != path.npos || !fs::path(path).is_absolute() || fs::canonical(path) != path || !seen.insert(path).second)
            throw std::invalid_argument("Invalid or duplicate worktree path");
        const auto it = std::find_if(entries.begin(), entries.end(), [&](const auto& item) { return item.at("path") == path; });
        if (it == entries.end() || it->value("primary", false) || it->value("external", true) || it->value("internal", false) ||
            it->value("bare", false) || it->value("prunable", false) || containsWorkspace(path, home))
            throw std::logic_error("Only linked worktrees in this repository’s SOS storage can be deleted");
        if (it->value("locked", false))
            throw std::runtime_error("This worktree is locked by Git. Unlock it in Git before deleting it.\n" + path);
        for (const auto& other : entries)
            if (other.at("path") != path && containsWorkspace(path, other.at("path").get<std::string>()))
                throw std::logic_error("This directory contains another worktree");
        targets.push_back(*it);
    }
    for (auto& target : targets) {
        const auto path = target.at("path").get<std::string>();
        target["identity"] = identity(path);
        const auto status = git({"--no-optional-locks", "-C", path, "status", "--porcelain", "--untracked-files=all", "--ignore-submodules=none"});
        target["dirty"] = !status.empty();
        // A newly untracked or staged path changes the risk even if already dirty.
        if (!status.empty()) target["statusFingerprint"] = fingerprint(status);
    }
    return {{"primary", primary}, {"targets", targets}};
}

void AgentWorktree::removeConfirmed(const nlohmann::json& target) const {
    const auto path = target.at("path").get<std::string>();
    const auto requireUnchanged = [&] {
        if (deletionPlan({path}).at("targets").front() != target)
            throw std::logic_error("Worktree changed. Review the selection again.");
    };
    requireUnchanged();
    prepareDirectoryForRemoval(path);
    if (target.at("dirty").get<bool>()) {
        // A large cache walk can take time. Git won't recheck local changes with --force.
        requireUnchanged();
        git({"worktree", "remove", "--force", path});
    } else git({"worktree", "remove", path});
}

bool AgentWorktree::containsWorkspace(const fs::path& worktree, const fs::path& workspace) {
    if (worktree.empty() || workspace.empty()) return false;
    const auto relative = fs::weakly_canonical(workspace).lexically_relative(fs::weakly_canonical(worktree));
    return !relative.empty() && *relative.begin() != "..";
}

void AgentWorktree::remove(const fs::path& path, const std::vector<fs::path>& opened) const {
    const auto target = select(path);
    const auto plan = deletionPlan({target.string()});
    for (const auto& workspace : opened) {
        if (containsWorkspace(target, workspace))
            throw std::logic_error("Worktree is opened in a session and cannot be deleted");
    }
    if (plan.at("targets").front().at("dirty").get<bool>())
        throw std::runtime_error("Worktree contains modified or untracked files");
    prepareDirectoryForRemoval(target);
    // Let Git recheck the worktree. Never force or delete the branch.
    git({"worktree", "remove", target.string()});
}

fs::path AgentWorktree::select(const fs::path& path) const {
    if (!path.is_absolute()) throw std::invalid_argument("Worktree path must be absolute");
    const auto target = fs::canonical(path);
    for (const auto& entry : list()) {
        if (entry.value("bare", false) || entry.value("prunable", false) || entry.value("internal", false)) continue;
        if (fs::weakly_canonical(entry.at("path").get<std::string>()) == target) return target;
    }
    throw std::invalid_argument("Destination must be a registered worktree of the same repository");
}

fs::path AgentWorktree::repositoryStorageDirectory(const fs::path& primary) const {
    // Shared by all worktrees of this checkout, but distinct for separate clones.
    const auto common = fs::canonical(root / git({"rev-parse", "--git-common-dir"})).string();
    const auto identifier = fingerprint(common, 8);
    auto label = primary.filename().string();
    for (auto& c : label) {
        if (std::string_view("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_").find(c) == std::string_view::npos)
            c = '-';
    }
    if (label.empty()) label = "repo";
    return PathResolution::workspacesDirectory() / (label + "-" + identifier);
}

fs::path AgentWorktree::create(const std::string& name) const {
    if (name.empty() || name.size() > 64 || name.front() == '-' ||
        name.find_first_not_of("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_") != std::string::npos)
        throw std::invalid_argument("Worktree name must contain 1-64 ASCII letters, digits, underscores or hyphens, without a leading hyphen");
    const auto head = git({"rev-parse", "--verify", "HEAD^{commit}"});
    const auto storage = repositoryStorageDirectory(list().front().at("path").get<std::string>());
    if (fs::is_symlink(storage) || fs::is_symlink(storage / name)) throw std::runtime_error("Invalid worktree storage");
    const auto destination = fs::weakly_canonical(storage / name);
    const auto relative = destination.lexically_relative(root);
    if (!relative.empty() && *relative.begin() != "..")
        throw std::runtime_error("Worktree storage must be outside the source repository");
    if (fs::exists(destination)) throw std::runtime_error("Worktree destination already exists");
    fs::create_directories(destination.parent_path());
    git({"worktree", "add", "-b", "sos/" + name, destination.string(), head});
    return fs::canonical(destination);
}
