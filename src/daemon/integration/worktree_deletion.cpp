#include "integration.hpp"
#include "../session/agent_worktree.hpp"
#include "../transport/await_future.hpp"
#include <algorithm>
#include <asio/co_spawn.hpp>
#include <ranges>

namespace {
using nlohmann::json;
namespace fs = std::filesystem;

bool affected(const std::vector<std::string>& paths, const fs::path& workspace) {
    return std::ranges::any_of(paths, [&](const auto& path) { return AgentWorktree::containsWorkspace(path, workspace); });
}

struct Reservation {
    SessionRegistry& registry;
    const std::vector<std::string>& paths;
    bool transferred = false;
    ~Reservation() { if (!transferred) for (const auto& path : paths) registry.endWorktreeDeletion(path); }
};
}

json Integration::deletedSession(const IntegrationRequest& request, const SessionInfo& deleted) {
    json reply{{"type", "session.deleted"}, {"requestId", request.requestId}, {"sessionId", deleted.id}};
    if (!peer || viewingArchive || (session && !session->getInfo().discussionId.empty())) return reply;

    // Managed worktrees share a storage directory per repository. Keep one
    // confirmation per Primary, even when the user has since switched projects.
    std::map<fs::path, IntegrationPeer::Cleanup> groups;
    for (const auto& [path, identity] : deleted.createdWorktrees) {
        if (!identity.empty() && AgentWorktree::identity(path) == identity)
            groups[fs::path(path).parent_path()].emplace(path, identity);
    }
    for (auto& [directory, group] : groups) {
        const auto token = std::to_string(++peer->cleanupSequence);
        std::vector<std::string> paths;
        for (const auto& [path, identity] : group) paths.push_back(path);
        peer->worktreeCleanups.emplace(token, std::move(group));
        reply["createdWorktrees"].push_back({{"cleanup", token}, {"paths", paths}});
    }
    if (!groups.empty() && peer->mode != ExecutionMode::SLOP) reply["requiresSlop"] = true;
    return reply;
}

asio::awaitable<void> Integration::collectImpact(json& plan, const std::vector<std::string>& paths) const {
    const auto sessions = co_await registry.worktreeSessions(true);
    auto& conversations = plan["conversations"] = json::array();
    const auto activity = registry.sessionActivity();
    for (const auto& info : sessions) {
        if (!affected(paths, info.workspace)) continue;
        if (registry.isLoading(info.id)) throw std::logic_error("Session is loading; retry shortly");
        registry.requireCheckoutIdle(info.id);
        for (const auto& branch : info.implementationIds) {
            registry.requireCheckoutIdle(branch);
            if (registry.isLoading(branch) || registry.inspect(branch).discussionId != info.id)
                throw std::logic_error("Cannot safely delete this implementation");
        }
        const bool running = activity.contains(info.id) && activity.at(info.id).value("working", false);
        conversations.push_back({{"id", info.id}, {"title", info.title.empty() ? info.id : info.title},
            {"workspace", info.workspace.string()}, {"current", ownsFamily(info.id)}, {"running", running},
            {"implementation", info.activeImplementationId}, {"history", info.implementationIds}, {"remove", !info.activeImplementationId.empty()}});
    }
    std::sort(conversations.begin(), conversations.end(), [](const json& a, const json& b) {
        if (a.at("current") != b.at("current")) return a.at("current").get<bool>();
        return a.at("id") < b.at("id");
    });
    plan["requiresLoss"] = std::any_of(plan.at("targets").begin(), plan.at("targets").end(), [](const json& t) { return t.value("dirty", false); }) ||
        std::any_of(conversations.begin(), conversations.end(), [](const json& c) { return c.value("remove", false); });
    plan["workspace"] = currentWorkspace().string();
}

asio::awaitable<json> Integration::manageDeletion(IntegrationRequest request, std::shared_ptr<IntegrationPeer> sender) {
    if (!sender || sender->mode != ExecutionMode::SLOP || viewingArchive) throw std::logic_error("Delete worktrees in Slop, not Sane");
    const auto& paths = request.worktreePaths;
    const auto source = currentWorkspace();
    auto repository = source;
    if (!request.worktreeCleanup.empty()) {
        const auto& group = sender->cleanup(request.worktreeCleanup);
        if (!std::ranges::equal(paths, std::views::keys(group)))
            throw std::invalid_argument("Worktrees do not match the deleted session");
        repository = group.begin()->first;
    }
    auto inspect = std::async(std::launch::async, [repository, paths] { return AgentWorktree(repository).deletionPlan(paths); });
    co_await awaitFuture(inspect);
    auto plan = inspect.get();
    if (!request.worktreeCleanup.empty()) {
        const auto& group = sender->cleanup(request.worktreeCleanup);
        for (const auto& target : plan.at("targets"))
            if (group.at(target.at("path").get<std::string>()) != target.at("identity").get<std::string>())
                throw std::logic_error("A worktree was replaced. No worktrees were deleted.");
    }
    co_await collectImpact(plan, paths);
    if (closing || sender->owner.lock().get() != this || currentWorkspace() != source || sender->mode != ExecutionMode::SLOP || viewingArchive)
        throw std::logic_error("Conversation changed. Review the selection again.");
    const bool committing = request.type == "worktree.remove";
    if (!committing || request.confirmation != std::to_string(sender->previewSequence) || sender->worktreePreview != plan) {
        sender->worktreePreview = plan;
        plan["confirmation"] = std::to_string(++sender->previewSequence);
        plan["changed"] = committing;
        plan["type"] = "worktree.previewed";
        plan["requestId"] = request.requestId;
        co_return plan;
    }
    if ((request.deleteSessions || plan.at("requiresLoss").get<bool>()) && !request.acceptLoss)
        throw std::logic_error("Confirm permanent loss before deletion");
    sender->worktreePreview = nullptr;
    registry.reserveWorktrees(paths);
    Reservation reservation{registry, paths};
    const auto primary = fs::canonical(plan.at("primary").at("path").get<std::string>());
    registry.requireWorkspaceAvailable(primary);
    const auto& conversations = plan.at("conversations");
    const auto clients = registry.workspaceClients();
    // Each live family has its own reader and serial event loop. Signal its normal
    // cancellation path, then let that owner drain and save the worker's events.
    for (const auto& client : clients) {
        if (!affected(paths, client->currentWorkspace())) continue;
        if (client->session && std::none_of(conversations.begin(), conversations.end(), [&](const json& c) {
            return client->ownsFamily(c.at("id").get<std::string>());
        })) throw std::logic_error("Conversation changed. Review the selection again.");
        if (!client->pendingWorkspace.empty() || client->reattaching || client->replacingView || client->viewingArchive ||
            (client->dispatching && client->queuedMessage && client.get() != this))
            throw std::logic_error("A conversation is changing views; retry shortly");
    }
    for (const auto& client : clients) {
        if (!affected(paths, client->currentWorkspace()) || client->workingSessionFamily().empty()) continue;
        IntegrationRequest cancel;
        cancel.type = "execution.cancel";
        client->prepareRequest(cancel);
        client->queuedMessage.reset();
        if (client->btwPreparationCancellation) client->btwPreparationCancellation->store(true);
        for (const auto& [id, run] : client->btwRuns) run->agent->cancel();
        if (client.get() == this) co_await stopExecution(true);
    }
    asio::steady_timer timer(io);
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(45);
    for (const auto& client : clients) {
        if (client.get() == this) continue;
        while (affected(paths, client->currentWorkspace()) && (client->dispatching || !client->workingSessionFamily().empty())) {
            if (std::chrono::steady_clock::now() >= deadline) throw std::logic_error("A conversation is still busy. Retry shortly.");
            timer.expires_after(std::chrono::milliseconds(10));
            co_await timer.async_wait(asio::use_awaitable);
        }
    }
    // A task being stopped can itself have edited a file. Never infer consent
    // for a newly dirty worktree or a different conversation from the old plan.
    auto recheck = std::async(std::launch::async, [primary, paths] { return AgentWorktree(primary).deletionPlan(paths); });
    co_await awaitFuture(recheck);
    const auto checked = recheck.get();
    if (checked.at("targets") != plan.at("targets") || checked.at("primary") != plan.at("primary"))
        throw std::logic_error("Git state changed. Review the selection again.");
    json finalPlan = checked;
    co_await collectImpact(finalPlan, paths);
    for (auto& item : plan["conversations"]) item["running"] = false;
    if (finalPlan != plan || closing || sender->owner.lock().get() != this)
        throw std::logic_error("Conversation state changed. Review the selection again.");
    for (const auto& item : conversations) {
        const auto id = item.at("id").get<std::string>();
        const bool remove = request.deleteSessions || item.at("remove").get<bool>();
        auto owner = registry.familyExecution(id, nullptr);
        if (remove && owner) {
            owner->saveSession();
            owner->detachSession();
            owner->resetConversationDefaults();
        }
        if (!remove) co_await registry.moveDiscussion(id, primary);
        if (owner) {
            owner->idleWorkspace = primary;
            if (affected(paths, owner->permissions->root()))
                owner->permissions->configure(primary, owner->permissions->mode(), true);
            owner->permissions->setExecutionRoot(primary);
            owner->events->push(WorkspaceChanged{remove});
        }
        if (remove) registry.deleteSession(id, true);
    }
    for (const auto& client : clients) {
        for (const auto& connection : client->peers)
            if (affected(paths, connection->launchWorkspace)) connection->launchWorkspace = primary;
        if (!client->session && affected(paths, client->currentWorkspace())) {
            client->idleWorkspace = primary;
            if (affected(paths, client->permissions->root()))
                client->permissions->configure(primary, client->permissions->mode(), true);
            client->permissions->setExecutionRoot(primary);
            client->events->push(WorkspaceChanged{false});
        }
    }
    for (const auto& workspace : registry.openedWorkspaces())
        if (affected(paths, workspace)) throw std::logic_error("A worktree is still in use");
    // The conversation is usable again. Keep the paths reserved, not the mailbox,
    // while Git removes potentially large build and dependency directories.
    asio::co_spawn(io, removeWorktrees(primary, plan.at("targets")),
        [self = shared_from_this(), sender, paths, id = request.requestId](std::exception_ptr error, json result) {
            for (const auto& path : paths) self->registry.endWorktreeDeletion(path);
            const auto owner = sender->owner.lock();
            if (!owner) return;
            if (error) {
                try { std::rethrow_exception(error); }
                catch (const std::exception& failure) {
                    result = {{"type", "request.failed"}, {"error", "Conversation changes were saved. Check worktrees: " + std::string(failure.what())}};
                }
            }
            result["requestId"] = id;
            result["workspace"] = owner->currentWorkspace().string();
            owner->events->push(WorktreeReply{sender, std::move(result)});
        });
    reservation.transferred = true;
    sender->worktreeCleanups.erase(request.worktreeCleanup);
    co_return nullptr;
}

asio::awaitable<json> Integration::removeWorktrees(fs::path primary, json targets) {
    auto remove = std::async(std::launch::async, [primary, targets = std::move(targets)] {
        AgentWorktree worktrees(primary);
        std::size_t deleted = 0;
        std::string error;
        try {
            for (const auto& target : targets) { worktrees.removeConfirmed(target); ++deleted; }
        } catch (const std::exception& failure) {
            error = std::to_string(deleted) + " of " + std::to_string(targets.size()) +
                " worktrees deleted. Conversation changes were saved. Could not delete " +
                targets.at(deleted).at("path").get<std::string>() + ": " + failure.what();
        }
        return json{{"deleted", deleted}, {"error", error}, {"worktrees", worktrees.list()}};
    });
    co_await awaitFuture(remove);
    auto result = remove.get();
    result["type"] = "worktree.deleted";
    co_await annotateWorktrees(result["worktrees"], currentWorkspace());
    co_return result;
}
