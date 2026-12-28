#include "integration.hpp"
#include "../desktop/desktop.hpp"
#include "../mcp/connections.hpp"
#include "../mcp/json_file.hpp"
#include "../session/agent_worktree.hpp"
#include "../snapshots/git_snapshot.hpp"
#include "../transport/await_future.hpp"
#include <agent-runtime/common/path_resolution.hpp>
#include <asio/co_spawn.hpp>
#include <asio/post.hpp>
#include <asio/thread_pool.hpp>
#include <fcntl.h>
#include <openssl/evp.h>
#include <sys/stat.h>
#include <unistd.h>
#include <algorithm>
#include <atomic>
#include <future>

namespace fs = std::filesystem;
using nlohmann::json;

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

std::shared_ptr<Desktop> Integration::liveDesktop(const DesktopFrame& target) const {
    const auto client = target.source.lock();
    if (!client || client->owner.lock().get() != this || !session || session->getInfo().id != target.sessionId ||
        session->getInfo().frozen || viewingArchive || !pendingWorkspace.empty() || !mcps ||
        currentWorkspace() != executionPermissionRoot(client)) return {};
    if (target.groupId.empty()) return mcps->desktopFor(session->discussionAgent());
    const auto child = session->liveSubsession(target.anchor, target.groupId);
    return child ? mcps->desktopFor(child.get()) : nullptr;
}

asio::awaitable<void> Integration::sendDesktopFrame(DesktopFrame& frame) {
    const auto client = frame.source.lock();
    if (!client || client->owner.lock().get() != this) co_return;
    // The agent, screen or attached conversation may have changed during capture.
    const auto desktop = liveDesktop(frame);
    if (!desktop || desktop->activeId(currentWorkspace()) != frame.desktopId) frame.image = {{"active", false}};
    if (frame.image.is_null()) {
        co_await sendTo(client, {{"type", "request.failed"}, {"requestId", frame.requestId}, {"error", "Desktop unavailable"}});
        co_return;
    }
    frame.image.update({{"type", "desktop.view"}, {"requestId", frame.requestId}, {"sessionId", frame.sessionId}});
    if (!frame.groupId.empty()) frame.image.update({{"anchor", frame.anchor}, {"groupId", frame.groupId}});
    co_await sendTo(client, std::move(frame.image));
}

asio::awaitable<json> Integration::desktopRequest(const IntegrationRequest& request) {
    if (!session || !peer || session->getInfo().id != request.sessionId)
        throw std::invalid_argument("Attach to this conversation first");
    json result;
    if (request.type == "desktop.image") {
        if (request.desktopImage.size() != 68 || !request.desktopImage.starts_with("img_"))
            throw std::invalid_argument("Invalid desktop image ID");
        auto job = std::async(std::launch::async, [directory = session->storageDirectory(), id = request.desktopImage] {
            auto image = SessionJournal(directory).readDesktopImage(id);
            // The same pixels may also have been attached under a private filename.
            image.name = "desktop.png";
            image.origin = "desktop";
            return image;
        });
        co_await awaitFuture(job);
        result = {{"image", job.get()}};
    } else {
        const bool capture = request.desktopAction == "frame";
        if (request.requestId.empty() || (capture ? request.desktopId.empty() : request.desktopAction != "status"))
            throw std::invalid_argument("Desktop viewing is read-only. Request status or a frame for the current desktop.");
        DesktopFrame target{peer, request.requestId, request.sessionId, request.anchor, request.groupId, request.desktopId};
        auto desktop = liveDesktop(target);
        const auto id = desktop ? desktop->activeId(currentWorkspace()) : std::string{};
        if (capture && id == request.desktopId) {
            // Keep the session mailbox free for messages, cancellation and agent tool results.
            if (peer->readingDesktop) throw std::logic_error("Desktop frame already requested");
            // A collapsed or stalled viewer must not accumulate clicks. Keep
            // this independent of the desktop's agent-only idle deadline.
            if (peer->viewerTimeout.expiry() <= std::chrono::steady_clock::now()) peer->desktopViewer.reset();
            peer->desktopViewer = desktop->watch(id, request.requestId, request.afterFrame, std::move(peer->desktopViewer));
            peer->viewerTimeout.expires_after(std::chrono::seconds(5));
            peer->viewerTimeout.async_wait([weak = target.source](const asio::error_code& error) {
                if (error) return;
                if (auto client = weak.lock(); client && client->viewerTimeout.expiry() <= std::chrono::steady_clock::now())
                    client->desktopViewer.reset();
            });
            asio::co_spawn(io, [desktop, id, viewer = peer->desktopViewer]() -> asio::awaitable<json> {
                auto job = std::async(std::launch::async, &Desktop::frame, desktop, id, viewer);
                co_await awaitFuture(job);
                co_return job.get();
            }, [weak = weak_from_this(), target = std::move(target)](std::exception_ptr error, json image) mutable {
                if (auto client = target.source.lock()) client->readingDesktop = false;
                if (auto self = weak.lock()) {
                    if (!error) target.image = std::move(image);
                    self->events->push(std::move(target));
                }
            });
            peer->readingDesktop = true;
            co_return nullptr;
        }
        peer->desktopViewer.reset();
        result = {{"active", !capture && !id.empty()}};
        if (!capture && !id.empty()) result["desktopId"] = id;
        if (!request.groupId.empty()) result.update({{"anchor", request.anchor}, {"groupId", request.groupId}});
    }
    result["sessionId"] = request.sessionId;
    result["type"] = request.type;
    result["requestId"] = request.requestId;
    co_return result;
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

struct WorktreeSizeScan {
    struct Result {
        std::optional<AgentWorktree::DiskUsage> usage;
        std::string error;
        std::chrono::steady_clock::time_point finished = std::chrono::steady_clock::now();
    };
    struct Measurement {
        std::shared_future<Result> job;
        std::optional<AgentWorktree::DiskUsage> previous;
        bool ready() const { return job.valid() && job.wait_for(std::chrono::seconds(0)) == std::future_status::ready; }
        bool olderThan(std::chrono::steady_clock::time_point cutoff) const { return ready() && job.get().finished < cutoff; }
    };
    std::string id;
    std::string cleanup;
    fs::path source;
    std::map<std::string, Measurement> folders;
    std::size_t completed = 0;
};

namespace {
using namespace std::chrono_literals;

// One cache per daemon. Only its event loop touches the map. The two workers
// receive immutable paths and never hold a session or connection open.
class DiskMeasurements final : public asio::execution_context::service {
    using Result = WorktreeSizeScan::Result;
public:
    static inline asio::execution_context::id id;
    explicit DiskMeasurements(asio::execution_context& context) : service(context) {}
    void shutdown() override {
        stopping = true;
        workers.stop();
        workers.join();
    }

    void start(WorktreeSizeScan& scan, const json& entries) {
        const auto now = std::chrono::steady_clock::now();
        std::erase_if(cache, [now](const auto& item) { return item.second.olderThan(now - 30min); });
        for (const auto& entry : entries) {
            if (entry.value("bare", false) || entry.value("prunable", false) || entry.value("internal", false)) continue;
            const auto path = entry.at("path").get<std::string>();
            auto& measurement = cache[path];
            if (!measurement.job.valid() || measurement.olderThan(now - 10s)) {
                if (measurement.ready() && measurement.job.get().usage) measurement.previous = measurement.job.get().usage;
                std::packaged_task<Result()> task([this, path] {
                    try {
                        return Result{AgentWorktree::diskUsage(path, [this] {
                            if (stopping) throw std::runtime_error("Daemon stopping");
                        }), {}};
                    } catch (const std::exception& failure) { return Result{std::nullopt, failure.what()}; }
                });
                measurement.job = task.get_future().share();
                asio::post(workers, [task = std::move(task)]() mutable { task(); });
            }
            scan.folders.emplace(path, measurement);
        }
    }
private:
    std::atomic<bool> stopping = false;
    asio::thread_pool workers{2};
    std::map<std::string, WorktreeSizeScan::Measurement> cache;
};

asio::awaitable<json> measure(asio::io_context& io, fs::path source, std::shared_ptr<IntegrationPeer> client,
                              bool progressive, std::string cursor, std::string cleanup) {
    auto scan = client->sizeScan;
    if (cursor.empty()) {
        const auto sequence = ++client->sizeSequence;
        auto entries = json::array();
        if (cleanup.empty()) {
            auto listing = std::async(std::launch::async, [source] { return AgentWorktree(source).list(); });
            co_await awaitFuture(listing);
            entries = listing.get();
        } else {
            for (const auto& [path, identity] : client->cleanup(cleanup))
                if (AgentWorktree::identity(path) == identity) entries.push_back({{"path", path}});
        }
        scan = std::make_shared<WorktreeSizeScan>();
        scan->cleanup = cleanup;
        scan->source = source;
        scan->id = std::to_string(sequence);
        asio::use_service<DiskMeasurements>(io).start(*scan, entries);
        if (progressive && client->sizeSequence == sequence) client->sizeScan = scan;
    } else if (!scan || scan->source != source || scan->id != cursor || scan->cleanup != cleanup) {
        throw std::logic_error("Worktree size scan expired. Reopen worktrees.");
    }

    // Return a snapshot when another directory finishes. Even a very slow disk
    // gets a fresh request deadline; old clients still receive one final reply.
    asio::steady_timer timer(io);
    const auto deadline = std::chrono::steady_clock::now() + 5s;
    for (;;) {
        const auto ready = static_cast<std::size_t>(std::ranges::count_if(scan->folders, [](const auto& item) { return item.second.ready(); }));
        if (ready == scan->folders.size() || (progressive && (cursor.empty() || ready > scan->completed ||
                std::chrono::steady_clock::now() >= deadline || scan != client->sizeScan))) break;
        if (client->owner.expired()) co_return nullptr;
        timer.expires_after(50ms);
        co_await timer.async_wait(asio::use_awaitable);
    }
    json sizes = json::object(), errors = json::object(), partial = json::array(), cached = json::array();
    scan->completed = 0;
    for (const auto& [path, measurement] : scan->folders) {
        const auto* result = measurement.ready() ? &measurement.job.get() : nullptr;
        if (result) ++scan->completed;
        if (!result && !measurement.previous) continue;
        if (result && !result->error.empty()) errors[path] = result->error;
        const auto& usage = result && result->usage ? result->usage : measurement.previous;
        if (usage && (!result || !result->usage)) cached.push_back(path);
        if (!usage) sizes[path] = nullptr;
        else {
            sizes[path] = usage->bytes;
            if (usage->partial) partial.push_back(path);
        }
    }
    json result{{"type", "worktree.sizes"}, {"sizes", std::move(sizes)}, {"partial", std::move(partial)},
        {"cached", std::move(cached)}, {"errors", std::move(errors)}};
    if (scan == client->sizeScan) {
        if (scan->completed < scan->folders.size()) result["scan"] = scan->id;
        else client->sizeScan.reset();
    }
    co_return result;
}
}

asio::awaitable<json> Integration::listWorktrees(fs::path source) {
    auto task = std::async(std::launch::async, [source] { return AgentWorktree(source).list(); });
    co_await awaitFuture(task);
    auto entries = task.get();
    co_await annotateWorktrees(entries, source);
    co_return json{{"workspace", source.string()}, {"worktrees", std::move(entries)}, {"switched", false}};
}

void Integration::readWorktrees(const IntegrationRequest& request) {
    // Keep the mailbox free for chat, cancellation and heartbeats during disk scans.
    const bool sizes = request.type == "worktree.sizes";
    if (sizes && peer->sizeRequests >= 8) throw std::logic_error("Too many pending size requests");
    if (!sizes && peer->readingWorktrees) throw std::logic_error("Worktree request already in progress");
    const auto source = currentWorkspace();
    auto task = sizes ? measure(io, source, peer, request.progressiveSizes, request.sizeScan, request.worktreeCleanup) :
        request.type == "worktree.list" ? listWorktrees(source) : manageDeletion(request, peer);
    if (sizes) ++peer->sizeRequests;
    else peer->readingWorktrees = true;
    asio::co_spawn(io, std::move(task), [self = shared_from_this(), client = peer, source, sizes, id = request.requestId](std::exception_ptr error, json result) {
        if (sizes) --client->sizeRequests;
        else client->readingWorktrees = false;
        const auto owner = client->owner.lock();
        if (!owner) return;
        try {
            if (error) std::rethrow_exception(error);
            if (self != owner || source != owner->currentWorkspace()) throw std::logic_error("Workspace changed. Reopen worktrees.");
            if (result.contains("worktrees")) {
                result["type"] = "worktree.listed";
                if (self->session) result["sessionId"] = self->session->getInfo().id;
            }
        } catch (const std::exception& failure) {
            result = {{"type", "request.failed"}, {"error", failure.what()}};
        }
        result["requestId"] = id;
        owner->events->push(WorktreeReply{client, std::move(result)});
    });
}

fs::path Integration::newConversationWorkspace() const {
    if (!peer || !peer->usesWorkspaceDefaults()) return currentWorkspace();
    try {
        const auto defaults = mcp::JsonFile(PathResolution::workspaceDefaultsFile()).read();
        const fs::path target = defaults.value(peer->workspaceDefaultsKey.string(), "");
        // Never follow a replacement symlink to a different permission root.
        if (target.is_absolute() && target.native().find('\0') == std::string::npos &&
                fs::is_directory(target) && fs::canonical(target) == target && ::access(target.c_str(), R_OK | X_OK) == 0) {
            registry.requireWorkspaceAvailable(target);
            return target;
        }
    } catch (const std::exception&) {
        // Unreadable state or a worktree being removed must not prevent a new chat.
    }
    return peer->launchWorkspace;
}

asio::awaitable<json> Integration::workspaceBrowser(const IntegrationRequest& request) {
    const auto source = currentWorkspace();
    if (source.empty()) throw std::logic_error("No current workspace");
    if (request.type == "workspace.mkdir" && (peer->mode != ExecutionMode::SLOP ||
        (session && (!session->getInfo().discussionId.empty() || !session->getInfo().activeImplementationId.empty()))))
        throw std::logic_error("Creating folders requires Slop and no active Implement");
    if (request.type == "workspace.mkdir") registry.requireWorkspaceAvailable(request.worktreePath);
    auto task = std::async(std::launch::async, [source, action = request.type, path = request.worktreePath, name = request.worktreeName] {
        json result{{"workspace", source.string()}};
        if (action == "workspace.info") {
            result["type"] = action;
            const auto discovered = GitSnapshot::discover(source);
            if (!discovered) return result;
            const auto entries = AgentWorktree(source).list();
            result["repository"] = fs::path(entries.front().at("path").get<std::string>()).filename().string();
            const auto root = fs::canonical(*discovered);
            for (const auto& entry : entries) {
                if (entry.value("bare", false) || entry.value("prunable", false) || entry.value("internal", false)) continue;
                const auto folder = entry.at("path").get<std::string>();
                if (fs::weakly_canonical(folder) == root) result["branch"] = entry.value("branch", "detached");
            }
            return result;
        }
        if (path.find('\0') != path.npos || (!path.empty() && !fs::path(path).is_absolute()))
            throw std::invalid_argument("Enter an absolute directory path");
        auto folder = fs::canonical(path.empty() ? source : fs::path(path));
        if (action == "workspace.mkdir") {
            if (name.empty() || name == "." || name == ".." || name.find('/') != name.npos || name.find('\0') != name.npos)
                throw std::invalid_argument("Enter a single folder name");
            folder /= name;
            if (!fs::create_directory(folder)) throw std::invalid_argument("Folder already exists");
        }
        std::vector<std::string> folders, files;
        for (const auto& entry : fs::directory_iterator(folder)) {
            std::error_code error;
            auto& names = entry.is_directory(error) ? folders : files;
            names.push_back(entry.path().filename().string());
        }
        std::ranges::sort(folders);
        std::ranges::sort(files);
        return json{{"type", "workspace.entries"}, {"path", folder.string()}, {"parent", folder.parent_path().string()},
            {"folders", folders}, {"files", files}};
    });
    co_await awaitFuture(task);
    auto response = task.get();
    response["requestId"] = request.requestId;
    if (response.dump().size() > daemon_config::MAX_FRAME_BYTES / 2) throw std::runtime_error("Directory too large to display");
    co_return response;
}

namespace {
void annotate(json& entries, const fs::path& current, const std::vector<SessionInfo>& sessions, const std::vector<fs::path>& opened) {
    std::erase_if(entries.get_ref<json::array_t&>(), [](const json& item) {
        return item.value("internal", false) || item.value("prunable", false) || item.value("bare", false);
    });
    fs::path closest;
    for (const auto& entry : entries) {
        const auto path = fs::weakly_canonical(entry.at("path").get<std::string>());
        if (AgentWorktree::containsWorkspace(path, current) && path.native().size() > closest.native().size()) closest = path;
    }
    for (auto& entry : entries) {
        const auto path = std::filesystem::weakly_canonical(entry.at("path").get<std::string>());
        bool used = false;
        for (const auto& workspace : opened) {
            if (AgentWorktree::containsWorkspace(path, workspace)) used = true;
        }
        std::uint64_t last = 0;
        bool saved = false;
        for (const auto& info : sessions) {
            if (AgentWorktree::containsWorkspace(path, info.workspace)) {
                saved = true;
                last = std::max({last, info.updatedAt, info.lastOpenedAt});
            }
            for (const auto& [folder, when] : info.workspaceVisits)
                if (when > last && AgentWorktree::containsWorkspace(path, folder)) last = when;
        }
        entry["lastUsed"] = last;
        entry["opened"] = used && path != closest;
        entry["current"] = path == closest;
        entry["selectable"] = !entry.value("primary", false) && !entry.value("external", false);
        entry["deletable"] = entry.value("selectable", false) && !saved && !used && path != closest && !entry.value("locked", false);
    }
    std::stable_sort(entries.begin(), entries.end(), [](const json& a, const json& b) {
        if (a.at("current") != b.at("current")) return a.at("current").get<bool>();
        return a.at("lastUsed") > b.at("lastUsed");
    });
}
}

asio::awaitable<void> Integration::annotateWorktrees(json& entries, const fs::path& current) const {
    auto sessions = co_await registry.worktreeSessions(false);
    auto task = std::async(std::launch::async, annotate, std::ref(entries), current, std::move(sessions), registry.openedWorkspaces());
    co_await awaitFuture(task);
    task.get();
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
        co_await annotateWorktrees(entries, source);
        co_return nlohmann::json{{"worktrees", entries}, {"workspace", source.string()}, {"switched", false}};
    } catch (...) {
        registry.endWorktreeDeletion(target);
        throw;
    }
}

asio::awaitable<void> Integration::recoverMissingWorktree() {
    // Rejoining a live session (or sending to an already open job) bypasses journal loading.
    if (!session || session->isExecuting() || queuedMessage || summaryCancellation || btwPreparationCancellation ||
        !btwRuns.empty() || fs::exists(currentWorkspace())) co_return;
    const auto previous = session->getInfo();
    auto task = std::async(std::launch::async, &SessionInfo::worktreeFallback, previous, peer ? peer->launchWorkspace : permissions->root());
    co_await awaitFuture(task);
    const auto primary = task.get();
    if (primary.empty() || closing || !session || session->getInfo().id != previous.id || currentWorkspace() != previous.workspace) co_return;
    registry.requireWorkspaceAvailable(previous.workspace);
    registry.requireWorkspaceAvailable(primary);
    co_await session->switchWorkspace(primary, primary, !fs::is_directory(previous.configurationDirectory()));
    // Keep launchWorkspace intact: it identifies the flow even if that checkout disappeared.
    const auto root = permissions->root();
    permissions->configure(fs::is_directory(root) ? root : primary, permissions->mode(), true);
    permissions->setExecutionRoot(primary);
    registry.publishSessionActivity(true);
    events->push(WorkspaceChanged{false});
}

namespace {
void saveWorkspaceDefault(const fs::path& launch, const fs::path& target) {
    try {
        mcp::JsonFile(PathResolution::workspaceDefaultsFile()).update([&](json& defaults) {
            defaults[launch.string()] = target.string();
        });
    } catch (const std::exception&) {
        throw std::runtime_error("Could not save the default folder. Try again.");
    }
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
        if (action == "list") {
            request.result->set_value(co_await listWorktrees(source));
            co_return json{{"type", "session.updated"}, {"info", runtimeInfo()}};
        }
        registry.requireWorkspaceAvailable(source);
        if (action == "delete") {
            request.result->set_value(co_await deleteWorktree(source, request.arguments.at("path").get<std::string>()));
            co_return nlohmann::json{{"type", "session.updated"}, {"info", runtimeInfo()}};
        }
        auto job = std::async(std::launch::async, [workspace = source, arguments = request.arguments, action] {
            if (action == "switch_directory") {
                const auto path = std::filesystem::path(arguments.at("path").get<std::string>());
                if (!path.is_absolute() || path.native().find('\0') != std::string::npos) throw std::invalid_argument("Workspace path must be absolute");
                const auto target = std::filesystem::canonical(path);
                if (!std::filesystem::is_directory(target) || ::access(target.c_str(), R_OK | X_OK) != 0)
                    throw std::invalid_argument("Workspace destination must be an accessible directory");
                return nlohmann::json{{"workspace", target.string()}, {"permission_root", target.string()}, {"switched", true}};
            }
            AgentWorktree worktrees(workspace);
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
            const auto draftOwner = session ? nullptr : peer;
            if (!session) {
                IntegrationRequest initial; initial.workspace = source.string();
                session = registry.create(makeSessionInfo(initial));
                if (peer) attachment = registry.claimAttachment(session->getInfo().id);
                subscribe();
            }
            const auto created = action == "create" ? AgentWorktree::identity(target) : std::string{};
            std::function<void()> saveDefault;
            if (!request.defaultKey.empty()) saveDefault = [&] { saveWorkspaceDefault(request.defaultKey, target); };
            try {
                co_await session->switchWorkspace(target, target, false, created, std::move(saveDefault));
            } catch (...) {
                // A failed picker action must not silently attach an empty conversation.
                if (draftOwner && !request.defaultKey.empty() && (peers.empty() || (peers.size() == 1 && peers.front() == draftOwner))) {
                    const auto id = session->getInfo().id;
                    attachment.reset();
                    session.reset();
                    registry.deleteSession(id);
                }
                throw;
            }
            pendingWorkspace.clear();
            permissions->setExecutionRoot(target);
            result["configuration_workspace"] = session->getInfo().configurationDirectory().string();
            result["notice"] = "SOS now works in the selected workspace. Skills and MCP configuration stay inherited from the original workspace. Local changes were not copied. Commit, merge and push require separate Bash calls.";
        }
        result["workspace"] = session ? session->getInfo().workspace.string() : source.string();
        request.result->set_value(result);
    } catch (...) { pendingWorkspace.clear(); request.result->set_exception(std::current_exception()); }
    co_return nlohmann::json{{"type", "session.updated"}, {"info", runtimeInfo()}};
}
