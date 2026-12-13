#include "integration.hpp"
#include "../session/agent_worktree.hpp"
#include "../transport/await_future.hpp"
#include <fcntl.h>
#include <openssl/evp.h>
#include <sys/stat.h>
#include <unistd.h>

namespace {
nlohmann::json readWorkspaceChunk(const std::filesystem::path& root, const std::string& path, std::uint64_t offset) {
    const std::runtime_error unavailable("Workspace file unavailable");
    if (path.empty() || path.front() == '/' || path.back() == '/' || path.find('\0') != path.npos ||
        path.find('\\') != path.npos || !root.is_absolute()) throw unavailable;
    // Pin each directory while opening its child. A canonical-path precheck alone
    // would allow a concurrent symlink replacement to escape the workspace.
    struct Descriptor { int fd; ~Descriptor() { if (fd >= 0) ::close(fd); } };
    constexpr int flags = O_RDONLY | O_CLOEXEC | O_NOFOLLOW | O_NONBLOCK | O_NOCTTY;
    Descriptor current{::open("/", flags | O_DIRECTORY)};
    const auto full = root / path;
    for (auto part = std::next(full.begin()); part != full.end(); ++part) {
        if (*part == ".." || *part == "." || part->empty()) throw unavailable;
        const int next = ::openat(current.fd, part->c_str(), flags | (std::next(part) == full.end() ? 0 : O_DIRECTORY));
        if (next < 0) throw unavailable;
        ::close(current.fd);
        current.fd = next;
    }
    struct stat status{};
    if (::fstat(current.fd, &status) || !S_ISREG(status.st_mode) || status.st_size < 0 ||
        offset > static_cast<std::uint64_t>(status.st_size)) throw unavailable;
    const auto size = static_cast<std::uint64_t>(status.st_size);
    std::vector<unsigned char> bytes(std::min<std::uint64_t>(size - offset, 512 * 1024));
    if (!bytes.empty() && ::pread(current.fd, bytes.data(), bytes.size(), offset) != static_cast<ssize_t>(bytes.size()))
        throw unavailable;
    std::string encoded(4 * ((bytes.size() + 2) / 3) + 1, '\0');
    encoded.resize(EVP_EncodeBlock(reinterpret_cast<unsigned char*>(encoded.data()), bytes.data(), bytes.size()));
    return {{"size", size}, {"data", std::move(encoded)}, {"device", status.st_dev}, {"inode", status.st_ino}, {"mtime", status.st_mtime}};
}
}

asio::awaitable<nlohmann::json> Integration::workspaceFile(const IntegrationRequest& request) {
    if (!session || session->getInfo().id != request.sessionId || session->getInfo().frozen ||
        !session->getInfo().discussionId.empty() || !pendingWorkspace.empty() || currentWorkspace() != executionPermissionRoot(peer))
        throw std::invalid_argument("No current workspace for this session");
    auto job = std::async(std::launch::async, readWorkspaceChunk, currentWorkspace(), request.repositoryPath, request.fileOffset);
    co_await awaitFuture(job);
    auto result = job.get();
    result["type"] = "workspace.file_chunk";
    result["requestId"] = request.requestId;
    co_return result;
}

void Integration::annotateWorktrees(nlohmann::json& entries, const std::filesystem::path& current) const {
    const auto opened = registry.openedWorkspaces();
    for (auto& entry : entries) {
        const auto path = std::filesystem::weakly_canonical(entry.at("path").get<std::string>());
        bool used = false;
        for (const auto& workspace : opened) {
            if (AgentWorktree::containsWorkspace(path, workspace)) used = true;
        }
        entry["opened"] = used;
        entry["current"] = AgentWorktree::containsWorkspace(path, current);
        entry["deletable"] = !entry.value("primary", false) && !used && !entry.value("current", false);
    }
}

asio::awaitable<nlohmann::json> Integration::deleteWorktree(const std::filesystem::path& source, const std::filesystem::path& path) {
    if (!path.is_absolute()) throw std::invalid_argument("Worktree path must be absolute");
    const auto target = std::filesystem::canonical(path);
    registry.beginWorktreeDeletion(target);
    try {
        auto opened = registry.openedWorkspaces();
        opened.push_back(source);
        auto job = std::async(std::launch::async, [source, target, opened] {
            AgentWorktree worktrees(source);
            worktrees.remove(target, opened);
            return worktrees.list();
        });
        co_await awaitFuture(job);
        auto entries = job.get();
        registry.endWorktreeDeletion(target);
        annotateWorktrees(entries, source);
        co_return nlohmann::json{{"worktrees", entries}, {"workspace", source.string()}, {"switched", false}};
    } catch (...) {
        registry.endWorktreeDeletion(target);
        throw;
    }
}

asio::awaitable<nlohmann::json> Integration::handleWorkspace(const WorkspaceRequest& request) {
    try {
        if (closing) throw std::runtime_error("Conversation is no longer attached");
        const auto action = request.arguments.at("action").get<std::string>();
        if (action != "list" && action != "create" && action != "switch" && action != "delete" && action != "switch_directory")
            throw std::invalid_argument("Unknown worktree action");
        if (action != "list") {
            if (action == "delete" && permissions->mode() != ExecutionMode::SLOP)
                throw std::logic_error("Delete worktrees in Slop, not Sane");
            if (session && (!session->getInfo().discussionId.empty() || !session->getInfo().activeImplementationId.empty() || !session->getInfo().executionWorkspace.empty()))
                throw std::logic_error("Close the active Implement before switching workspace");
            if (!btwRuns.empty()) throw std::logic_error("Wait for BTW conversations before switching workspace");
        }
        const auto source = currentWorkspace();
        if (action == "delete") {
            request.result->set_value(co_await deleteWorktree(source, request.arguments.at("path").get<std::string>()));
            co_return nlohmann::json{{"type", "session.updated"}, {"info", runtimeInfo()}};
        }
        auto job = std::async(std::launch::async, [workspace = source, arguments = request.arguments, action] {
            if (action == "switch_directory") {
                const auto path = std::filesystem::path(arguments.at("path").get<std::string>());
                if (!path.is_absolute()) throw std::invalid_argument("Workspace path must be absolute");
                const auto target = std::filesystem::canonical(path);
                if (!std::filesystem::is_directory(target)) throw std::invalid_argument("Workspace destination must be an existing directory");
                return nlohmann::json{{"workspace", target.string()}, {"permission_root", target.string()}, {"switched", true}};
            }
            AgentWorktree worktrees(workspace);
            if (action == "list") return nlohmann::json{{"worktrees", worktrees.list()}, {"switched", false}};
            const auto target = action == "create" ? worktrees.create(arguments.at("name").get<std::string>()) :
                worktrees.select(arguments.at("path").get<std::string>());
            return nlohmann::json{{"workspace", target.string()}, {"permission_root", target.string()}, {"switched", true}};
        });
        co_await awaitFuture(job);
        auto result = job.get();
        if (result.at("switched").get<bool>()) {
            const auto target = std::filesystem::path(result.at("workspace").get<std::string>());
            registry.requireWorkspaceAvailable(target);
            pendingWorkspace = target;
            if (!session) {
                IntegrationRequest initial; initial.workspace = source.string();
                session = registry.create(makeSessionInfo(initial));
                if (peer) attachment = registry.claimAttachment(session->getInfo().id);
                subscribe();
            }
            co_await session->switchWorkspace(target, target);
            pendingWorkspace.clear();
            permissions->setExecutionRoot(target);
            result["configuration_workspace"] = session->getInfo().configurationDirectory().string();
            result["notice"] = "SOS now works in the selected workspace. Skills and MCP configuration stay inherited from the original workspace. Local changes were not copied. Commit, merge and push require separate Bash calls.";
        }
        result["workspace"] = session ? session->getInfo().workspace.string() : source.string();
        if (action == "list") annotateWorktrees(result["worktrees"], source);
        request.result->set_value(result);
    } catch (...) { pendingWorkspace.clear(); request.result->set_exception(std::current_exception()); }
    co_return nlohmann::json{{"type", "session.updated"}, {"info", runtimeInfo()}};
}
