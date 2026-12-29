#include "integration.hpp"
#include "../navigators/navigator_store.hpp"
#include "../session/session_journal.hpp"
#include <asio/post.hpp>
#include <algorithm>

namespace {
using Json = nlohmann::json;

const Json& byId(const Json& values, const char* field, const std::string& id) {
    for (const auto& value : values)
        if (value.at(field) == id) return value;
    throw std::invalid_argument("Navigator or voyage not found");
}

// Only include visible conversation text. Never export tool output, provider
// envelopes, permission replies or a co-navigator's journal.
Json previousVoyage(SessionRegistry& registry, const std::string& id) {
    const auto info = registry.inspect(id);
    SessionJournal journal(registry.storageDirectory() / info.id, {}, true);
    auto read = journal.reader({}, false);
    auto messages = Json::array();
    std::size_t remaining = 24000;
    const auto count = journal.count();
    for (auto index = count; index && count - index < 200 && messages.size() < 20 && remaining; ) {
        const auto message = read(--index);
        if (message.role != MessageRole::USER && message.role != MessageRole::ASSISTANT) continue;
        if (message.userSkill || message.compaction || message.implementationPlan || message.recap) continue;
        std::string text;
        for (const auto& part : message.content)
            if (const auto* item = std::get_if<TextContent>(&part)) text += item->text;
        if (text.empty()) continue;
        if (text.size() > remaining) {
            auto end = remaining;
            while (end && (static_cast<unsigned char>(text[end]) & 0xC0) == 0x80) --end;
            text.resize(end);
        }
        remaining -= text.size();
        messages.push_back({{"role", message.role == MessageRole::USER ? "user" : "assistant"}, {"text", text}});
    }
    std::reverse(messages.begin(), messages.end());
    return {{"title", info.title}, {"messages", std::move(messages)}};
}

Json recent(const Json& items, std::size_t limit) {
    auto result = Json::array();
    for (auto it = items.rbegin(); it != items.rend(); ++it) {
        const auto size = it->dump().size();
        if (size > limit) continue;
        limit -= size;
        result.push_back(*it);
    }
    std::reverse(result.begin(), result.end());
    return result;
}
}

Json Integration::handleNavigator(const IntegrationRequest& request) {
    if (!peer || peer->launchWorkspace.empty()) throw std::logic_error("Configure a workspace before using Navigators");
    const auto workspace = peer->launchWorkspace.string();
    registry.requireWorkspaceAvailable(workspace);
    auto& store = registry.navigators();
    const auto& input = request.navigatorCommand;
    if (!input.is_object() || input.contains("addedBy")) throw std::invalid_argument("Invalid Navigator request");
    Json reply{{"type", "navigator.state"}, {"requestId", request.requestId}};
    if (request.type == "navigator.trigger") {
        triggerNavigator(workspace, input.at("navigatorId"), input.at("id"));
    } else if (request.type == "navigator.share") {
        const auto sessionId = input.at("sessionId").get<std::string>();
        const auto id = store.owner(workspace, sessionId);
        if (id.empty() || input.at("navigatorId") != id) throw std::invalid_argument("Invalid source voyage");
        shareVoyage(workspace, sessionId, input.at("peerId"), input.at("text"));
    } else if (request.type != "navigator.list") {
        const auto id = store.apply(workspace, input, registry.flows());
        if (request.type == "navigator.save") reply["navigatorId"] = id;
        registry.scheduleNavigatorTimer();
    }
    if (request.type != "navigator.list") registry.publishSessionActivity(true);
    auto state = store.state(workspace, registry.flows());
    const auto activity = registry.sessionActivity();
    for (auto& nav : state.at("navigators")) {
        for (auto& voyage : nav.at("voyages")) {
            const auto id = voyage.at("sessionId").get<std::string>();
            voyage["running"] = activity.contains(id) && activity.at(id).value("working", false);
            const auto worker = voyage.value("navigationSessionId", "");
            voyage["navigationRunning"] = activity.contains(worker) && activity.at(worker).value("working", false);
            if (activity.contains(worker)) voyage["navigationWaitingFor"] = activity.at(worker).value("waitingFor", "");
        }
    }
    reply["state"] = std::move(state);
    return reply;
}

int Integration::prepareVoyage(const std::string& workspace, bool recovering) {
    auto& store = registry.navigators();
    const auto current = session->getInfo().id;
    navigationParent = store.discussionFor(current);
    const auto& sessionId = navigationParent.empty() ? current : navigationParent;
    const auto id = store.owner(workspace, sessionId);
    const auto state = store.state(workspace, registry.flows());
    const auto& nav = byId(state.at("navigators"), "id", id);
    const auto& voyage = byId(nav.at("voyages"), "sessionId", sessionId);
    const auto& revisions = nav.at("revisions");
    const auto& turns = voyage.at(navigationParent.empty() ? "turns" : "navigationTurns");
    if (recovering && turns.empty()) throw std::logic_error("No saved Navigator revision");
    const int revision = recovering ? turns.back().at("revision") : nav.at("revision");
    const auto& config = revisions.at(revision - 1);
    Json context{{"name", config.at("name")}, {"role", config.at("prompt")}, {"revision", revision},
        {"navigatorId", id}, {"voyageId", sessionId}, {"conavigators", Json::array()}, {"flows", Json::array()}};
    if (navigationParent.empty() && !automaticVoyageTurn) {
        const auto worker = voyage.value("navigationSessionId", "");
        auto target = worker.empty() ? nullptr : registry.familyExecution(worker, this);
        context["navigationRunning"] = target && !target->workingSessionFamily().empty();
        if (target) context["navigationWaitingFor"] = target->waitingFor();
    }
    context["listeners"] = recent(config.at("listeners"), 10000);
    for (const auto& flow : config.at("flows")) {
        // Use the turn's saved revision, not a live definition that may have changed during recovery.
        auto inputs = Json::array();
        for (const auto& stage : flow.at("definition").at("stages")) for (const auto& node : stage)
            if (node.value("input", false)) inputs.push_back({{"id", node.at("id")}, {"name", node.at("name")}});
        if (inputs.empty()) inputs.push_back({{"id", "input"}, {"name", "Input"}});
        context["flows"].push_back({{"id", flow.at("id")}, {"name", flow.at("name")},
            {"scope", flow.contains("navigatorId") ? "navigator" : "user"}, {"inputs", std::move(inputs)}});
    }
    for (const auto& other : state.at("navigators")) {
        const auto& peers = config.at("conavigatorIds");
        if (std::find(peers.begin(), peers.end(), other.at("id")) != peers.end())
            context["conavigators"].push_back({{"id", other.at("id")}, {"name", other.at("name")}});
    }
    const Json notes{{"navigatorNotes", recent(nav.at("memories"), 8000)},
        {"voyageNotes", recent(voyage.at("memories"), 8000)}};
    auto past = Json::array();
    for (const auto& other : nav.at("voyages")) {
        if (other.at("sessionId") != sessionId)
            past.push_back({{"sessionId", other.at("sessionId")}, {"title", other.at("title")}});
        if (past.size() == 30) break;
    }
    std::reverse(past.begin(), past.end());
    context["previousVoyages"] = recent(past, 8000);
    auto shared = Json::array();
    for (const auto& other : voyage.at("exchanges")) {
        shared.push_back({{"navigatorId", other.at("navigatorId")}, {"sessionId", other.at("sessionId")},
            {"messages", recent(other.at("messages"), 4000)}});
    }
    context["sharedSessions"] = recent(shared, 12000);
    session->setNavigator(context.dump(), [executor = io.get_executor(), owner = weak_from_this(), workspace, sessionId, current]
        (const Json& args, const std::function<void()>& check) {
        // Serialize mutations with session and flow operations on the daemon owner thread.
        std::packaged_task<Json()> task([owner, workspace, sessionId, current, args, check] {
            const auto self = owner.lock();
            if (!self || self->closing || !self->session || self->session->getInfo().id != current) throw core::Cancelled();
            if (check) check();
            return self->navigatorAction(workspace, sessionId, args);
        });
        auto result = task.get_future();
        asio::post(executor, std::move(task));
        return result.get();
    }, automaticVoyageTurn, "\n" + notes.dump(), !navigationParent.empty());
    return revision;
}

Json Integration::navigatorAction(const std::string& workspace, const std::string& sessionId, const Json& args) {
    registry.requireWorkspaceAvailable(workspace);
    auto& store = registry.navigators();
    const auto id = store.owner(workspace, sessionId);
    if (id.empty()) throw std::logic_error("Voyage no longer available");
    const auto action = args.at("action").get<std::string>();
    if (action == "navigate" || action == "status" || action == "stop") {
        if (automaticVoyageTurn || session->getInfo().id != sessionId)
            throw std::logic_error("Only a voyage Discussion can control Navigation");
        if (action != "status") return navigateVoyage(workspace, sessionId, args);
        const auto worker = store.navigationFor(sessionId);
        if (worker.empty()) return {{"running", false}, {"messages", Json::array()}};
        const auto target = registry.familyExecution(worker, this);
        auto status = previousVoyage(registry, worker);
        status["running"] = target && !target->workingSessionFamily().empty();
        if (target) status["waitingFor"] = target->waitingFor();
        return status;
    }
    if (action == "read") {
        const auto other = args.at("sessionId").get<std::string>();
        if (other == sessionId || store.owner(workspace, other) != id) throw std::invalid_argument("Unknown previous voyage");
        return previousVoyage(registry, other);
    }
    if (action == "note") {
        if (session->getInfo().memoryMode != MemoryMode::READ_WRITE) throw std::logic_error("Memory is not writable");
        Json note{{"type", "navigator.note"}, {"navigatorId", id}, {"text", args.at("text")}};
        if (args.at("scope") == "voyage") note["sessionId"] = sessionId;
        if (args.contains("id")) note["id"] = args.at("id");
        store.apply(workspace, note, registry.flows());
    } else if (session->getInfo().mode != ExecutionMode::SLOP || automaticVoyageTurn) {
        throw std::logic_error("Navigator delegation requires a Slop Discussion");
    } else if (action == "link_flow") {
        store.linkFlow(workspace, id, args.at("flowId"), registry.flows());
    } else if (action == "share") {
        shareVoyage(workspace, sessionId, args.at("peerId"), args.at("text"));
    } else if (action == "listen") {
        const auto& listener = args.at("listener");
        if (listener.at("kind") == "webhook") throw std::invalid_argument("Only the user can create API listeners");
        const auto state = store.state(workspace, registry.flows());
        const auto& nav = byId(state.at("navigators"), "id", id);
        store.apply(workspace, {{"type", "navigator.listen"}, {"navigatorId", id}, {"revision", nav.at("revision")},
            {"listener", listener}, {"addedBy", nav.at("name")}}, registry.flows());
        registry.scheduleNavigatorTimer();
    } else throw std::invalid_argument("Unsupported Navigator action");
    registry.publishSessionActivity(true);
    return {{"ok", true}};
}
