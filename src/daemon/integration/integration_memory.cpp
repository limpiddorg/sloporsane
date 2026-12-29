#include "integration.hpp"
#include "../navigators/navigator_store.hpp"
#include "../transport/await_future.hpp"

namespace {
using Json = nlohmann::json;

Json memoryInfo(const MemoryEntry& item) {
    Json result{{"id", item.id}, {"scope", item.scope}, {"title", item.title}, {"description", item.description},
        {"date", item.date}, {"sourceSession", item.sourceSession}};
    if (!item.content.empty()) result["content"] = item.content;
    return result;
}
}

MemoryMode Integration::currentMemoryMode() const {
    return session ? session->getInfo().memoryMode : draftMemoryMode;
}

asio::awaitable<nlohmann::json> Integration::handleMemory(const IntegrationRequest& request) {
    if (request.type == "memory.invalid") throw std::invalid_argument("Invalid memory request");
    if (request.type == "memory.set") {
        const auto mode = parseMemoryMode(request.memoryMode);
        if (viewingArchive || (session && (session->getInfo().frozen || session->getInfo().flowSwitch)))
            throw std::logic_error("This conversation is read-only");
        const auto previous = providers ? providers->defaultMemoryMode() : draftMemoryMode;
        if (providers) providers->setDefaultMemoryMode(mode);
        try {
            if (session) {
                const auto& id = session->getInfo().id;
                const auto worker = registry.voyageWorkspace(id).empty() ? std::string{} : registry.navigators().navigationFor(id);
                // Detached journals inherit the mode on their next mission. Revoke
                // an active worker's access immediately, including mid-generation.
                const auto target = worker.empty() ? nullptr : registry.familyExecution(worker, this);
                const auto before = session->getInfo().memoryMode;
                session->setMemoryMode(mode);
                if (target) {
                    try { target->session->setMemoryMode(mode); }
                    catch (...) { session->setMemoryMode(before); throw; }
                }
            }
        } catch (...) {
            if (providers) providers->setDefaultMemoryMode(previous);
            throw;
        }
        draftMemoryMode = mode;
        // Refresh the displayed fallback for unconfigured agents, not their definitions.
        if (providers && mode != previous) registry.publishFlows();
        co_return Json{{"type", "memory.updated"}, {"requestId", request.requestId}};
    }

    // Explicit user management is independent of model permissions. Never accept a
    // workspace, source session or scope override for access by identifier.
    auto job = std::async(std::launch::async, [workspace = currentWorkspace(), type = request.type, item = request.memory]() mutable {
        MemoryStore store(workspace);
        if (type == "memory.list") {
            auto summaries = Json::array();
            for (const auto& entry : store.list(item.scope, 10000)) summaries.push_back(memoryInfo(entry));
            return Json{{"type", "memory.listed"}, {"scope", item.scope}, {"memories", std::move(summaries)}};
        }
        if (type == "memory.read") return Json{{"type", "memory.detail"}, {"memory", memoryInfo(store.read(item.id))}};
        if (type == "memory.update") {
            item.scope = store.read(item.id).scope;
            return Json{{"type", "memory.saved"}, {"memory", memoryInfo(store.update(item))}};
        }
        if (type != "memory.delete") throw std::invalid_argument("Unknown memory operation");
        store.remove(item.id);
        return Json{{"type", "memory.deleted"}, {"id", item.id}};
    });
    co_await awaitFuture(job);
    auto result = job.get();
    result["requestId"] = request.requestId;
    co_return result;
}
