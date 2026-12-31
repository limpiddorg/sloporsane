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
Json previousVoyage(SessionRegistry& registry, const std::string& id, bool result) {
    const auto info = registry.inspect(id);
    SessionJournal journal(registry.storageDirectory() / info.id, {}, true);
    auto read = journal.reader({}, false);
    auto messages = Json::array();
    std::size_t remaining = 24000;
    auto positions = journal.voyageMessagePositions(result);
    // Prioritize the newest results, but reserve space for each part of a
    // candidate review so a long objective cannot hide the latest exchange.
    if (result) std::ranges::reverse(positions);
    for (const auto position : positions) {
        if (!remaining) break;
        const auto message = read(position);
        const auto limit = result ? remaining : remaining / (positions.size() - messages.size());
        std::string text;
        for (const auto& part : message.content) {
            if (const auto* item = std::get_if<TextContent>(&part)) {
                text.append(item->text, 0, limit + 1 - text.size());
                if (text.size() > limit) break;
            }
        }
        if (text.empty() && message.role == MessageRole::USER && !message.images.empty()) text = "[Image]";
        if (text.size() > limit) {
            auto end = limit;
            while (end && (static_cast<unsigned char>(text[end]) & 0xC0) == 0x80) --end;
            text.resize(end);
        }
        if (text.empty()) continue;
        remaining -= text.size();
        messages.push_back({{"role", message.role == MessageRole::USER ? "user" : "assistant"}, {"text", std::move(text)}});
    }
    if (result) std::reverse(messages.begin(), messages.end());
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

void addActivity(Json& item, const Json& activity) {
    const auto id = item.at("sessionId").get<std::string>();
    item["running"] = activity.contains(id) && activity.at(id).value("working", false);
    if (activity.contains(id) && activity.at(id).contains("waitingFor"))
        item["waitingFor"] = activity.at(id).at("waitingFor");
    if (!item.contains("status")) return;
    if (item.at("running") == true) {
        item["status"] = item.contains("waitingFor") ? "paused" : "running";
        item.erase("pauseReason");
    } else if (item.at("status") != "completed") item["status"] = "paused";
}

// Models only need references and status to choose a target. Do not copy the
// catalog's notes, revisions, exchanges or Logbook into other conversations.
Json summaries(const Json& conversations, const Json& activity, const std::string& exclude = {}) {
    auto result = Json::array();
    for (const auto& item : conversations) {
        if (item.at("sessionId") == exclude) continue;
        Json summary{{"sessionId", item.at("sessionId")}, {"title", item.at("title")}, {"updatedAt", item.at("updatedAt")}};
        if (item.contains("status")) summary["status"] = item.at("status");
        if (item.contains("pauseReason")) summary["pauseReason"] = item.at("pauseReason");
        addActivity(summary, activity);
        result.push_back(std::move(summary));
    }
    // Model context and navigator_list prioritize activity, unlike the launch-ordered UI.
    std::stable_sort(result.begin(), result.end(), [](const Json& a, const Json& b) {
        return a.at("updatedAt") > b.at("updatedAt");
    });
    return result;
}

std::string noteAction(const Json& note) {
    if (note.at("text") == "") return "Deleted memory";
    return note.contains("id") ? "Updated memory" : "Added memory";
}
}

void Integration::requireNavigatorIdle(const std::string& navigatorId) const {
    if (navigatorId.empty()) throw std::invalid_argument("Missing Navigator ID");
    // The visible catalog omits hidden routing contexts. Check the live mailboxes,
    // including detached work, while still on the same thread as the deletion.
    for (const auto& context : registry.workspaceClients()) {
        if (context->preparingNavigatorId == navigatorId)
            throw std::logic_error("Wait for this Navigator to finish preparing a conversation before deleting it.");
        if (!context->session) continue;
        const auto& info = context->session->getInfo();
        const bool busy = !context->workingSessionFamily().empty() || (context.get() != this && context->dispatching) ||
            (context->implementationRun && context->runSessionId == info.id && context->implementationRun->status == "running");
        if (busy && registry.navigatorOwner(info) == navigatorId)
            throw std::logic_error("Wait for this Navigator's work to finish before deleting it.");
    }
    if (registry.flows().hasActiveNavigatorRuns(navigatorId))
        throw std::logic_error("Finish this Navigator's active flow jobs before deleting it.");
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
        if (request.type == "navigator.delete") requireNavigatorIdle(input.at("navigatorId"));
        const auto id = store.apply(workspace, input, registry.flows());
        if (request.type == "navigator.save") reply["navigatorId"] = id;
        if (request.type == "navigator.delete") registry.publishFlows();
        if (request.type == "navigator.note") {
            const auto target = input.value("sessionId", "");
            store.log(workspace, id, {{"source", "You"}, {"action", noteAction(input)}, {"voyageId", target},
                {"text", target.empty() ? "Navigator memory" : "Voyage memory"}});
        }
        registry.scheduleNavigatorTimer();
    }
    if (request.type != "navigator.list") registry.publishSessionActivity(true);
    auto state = store.state(workspace, registry.flows());
    const auto activity = registry.sessionActivity();
    if (request.type == "navigator.list" && input.contains("before")) {
        const auto id = input.at("navigatorId").get<std::string>();
        auto page = store.logbook(workspace, id, input.at("before").get<std::string>());
        for (auto& nav : state.at("navigators")) if (nav.at("id") == id) nav["logbook"] = std::move(page);
        reply["navigatorId"] = id;
        reply["before"] = input.at("before");
    }
    for (auto& nav : state.at("navigators")) {
        nav.erase("routing");
        for (auto& item : nav.at("sessions")) addActivity(item, activity);
        for (auto& item : nav.at("voyages")) addActivity(item, activity);
    }
    reply["state"] = std::move(state);
    return reply;
}

int Integration::prepareVoyage(const std::string& workspace, bool recovering) {
    reviewedVoyages.clear();
    voyageOutcome = VoyageOutcome::UNSPECIFIED;
    auto& store = registry.navigators();
    // Only an interrupted legacy worker can resume against its original voyage revision.
    const auto current = session->getInfo().id;
    if (recovering) navigationParent = store.discussionFor(current);
    const auto& sessionId = navigationParent.empty() ? current : navigationParent;
    const auto kind = store.kind(sessionId);
    const bool routing = kind == "routing";
    if ((routing && !automaticVoyageTurn) || (kind == "session" && automaticVoyageTurn) || kind.empty())
        throw std::logic_error("Invalid Navigator conversation");
    const auto id = store.owner(workspace, sessionId);
    const auto state = store.state(workspace, registry.flows(), routing ? sessionId : std::string{});
    const auto& nav = byId(state.at("navigators"), "id", id);
    if (nav.value("deleted", false)) throw std::logic_error("This Navigator has been deleted");
    const auto& voyage = byId(nav.at(routing ? "routing" : kind == "session" ? "sessions" : "voyages"), "sessionId", sessionId);
    const auto& revisions = nav.at("revisions");
    const auto& turns = voyage.at(navigationParent.empty() ? "turns" : "navigationTurns");
    if (recovering && turns.empty()) throw std::logic_error("No saved Navigator revision");
    const int revision = recovering ? turns.back().at("revision") : nav.at("revision");
    const auto& config = revisions.at(revision - 1);
    Json context{{"name", config.at("name")}, {"role", config.at("prompt")}, {"revision", revision},
        {"navigatorId", id}, {"kind", kind}, {"sessionId", sessionId}, {"conavigators", Json::array()}, {"flows", Json::array()}};
    if (kind == "voyage") context["voyageId"] = sessionId;
    const auto activity = registry.sessionActivity();
    if (routing) context["directSessions"] = summaries(nav.at("sessions"), activity);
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
        if (!other.value("deleted", false) && std::find(peers.begin(), peers.end(), other.at("id")) != peers.end())
            context["conavigators"].push_back({{"id", other.at("id")}, {"name", other.at("name")}});
    }
    Json notes{{"navigatorNotes", recent(nav.at("memories"), 8000)}};
    if (kind == "voyage") notes["voyageNotes"] = recent(voyage.at("memories"), 8000);
    auto past = summaries(nav.at("voyages"), activity, sessionId);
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
    }, automaticVoyageTurn, "\n" + notes.dump(), kind != "voyage", workspace);
    return revision;
}

Json Integration::navigatorAction(const std::string& workspace, const std::string& sessionId, const Json& args) {
    registry.requireWorkspaceAvailable(workspace);
    auto& store = registry.navigators();
    const auto id = store.owner(workspace, sessionId);
    const auto kind = store.kind(sessionId);
    const bool routing = kind == "routing";
    const bool coordinator = routing || kind == "session";
    if (id.empty() || !session || (coordinator && (session->getInfo().id != sessionId || routing != automaticVoyageTurn)))
        throw std::logic_error("Navigator conversation unavailable");
    const auto action = args.at("action").get<std::string>();
    if (action == "outcome") {
        if (kind != "voyage" || session->getInfo().id != sessionId)
            throw std::logic_error("Only the current voyage can declare its outcome");
        if (queuedMessage) throw std::logic_error("Cannot declare an outcome with pending input");
        const auto outcome = args.value("outcome", "");
        if (args.size() != 2 || (outcome != "validation" && outcome != "completed"))
            throw std::invalid_argument("Expected a voyage outcome of validation or completed");
        voyageOutcome = outcome == "validation" ? VoyageOutcome::VALIDATION : VoyageOutcome::COMPLETED;
        return {{"ok", true}};
    }
    if (action == "list" || action == "read") {
        const auto state = store.state(workspace, registry.flows());
        const auto& voyages = byId(state.at("navigators"), "id", id).at("voyages");
        const auto activity = registry.sessionActivity();
        if (action == "list") return {{"voyages", summaries(voyages, activity, sessionId)}};
        const auto other = args.at("sessionId").get<std::string>();
        if (other == sessionId) throw std::invalid_argument("Choose a different voyage");
        const auto& voyage = byId(voyages, "sessionId", other);
        const bool result = args.value("result", false);
        auto report = previousVoyage(registry, other, result);
        report["sessionId"] = other;
        report["status"] = voyage.at("status");
        if (voyage.contains("pauseReason")) report["pauseReason"] = voyage.at("pauseReason");
        addActivity(report, activity);
        if (coordinator && session->getInfo().memoryMode != MemoryMode::OFF)
            report["memories"] = recent(voyage.at("memories"), 16000);
        if (coordinator && !result && !report.at("messages").empty()) reviewedVoyages.insert(other);
        return report;
    }
    if (coordinator && (action == "start" || action == "update" || (action == "stop_voyage" && !routing)))
        return routeVoyage(workspace, sessionId, args);

    Json entry{{"source", routing ? "Routing" : coordinator ? "Session" : "Voyage"},
        {"parentId", kind == "session" ? store.sessionRequest(sessionId) : store.lastEvent(sessionId)},
        {routing ? "routingId" : coordinator ? "sessionId" : "voyageId", sessionId}};
    if (coordinator && action == "skip") {
        entry.update({{"action", "No action"}, {"text", args.at("text")}});
    } else if (routing && action == "notify") {
        const auto target = args.at("sessionId").get<std::string>();
        if (store.owner(workspace, target) != id || store.kind(target) != "session" || registry.isLoading(target))
            throw std::invalid_argument("Choose an available direct session of this Navigator");
        const auto text = args.at("text").get<std::string>();
        if (text.size() > 8192) throw std::invalid_argument("Navigator update is too long");
        deliverNavigationResult({target, "Automated Navigator update:\n" + text, {}});
        entry.update({{"action", "Notified user"}, {"text", text}, {"sessionId", target}});
    } else if (automaticVoyageTurn) {
        throw std::logic_error("Automated Navigator work is read-only");
    } else if (action == "note") {
        if (session->getInfo().memoryMode != MemoryMode::READ_WRITE) throw std::logic_error("Memory is not writable");
        Json note{{"type", "navigator.note"}, {"navigatorId", id}, {"text", args.at("text")}};
        if (args.at("scope") == "voyage" && !coordinator) note["sessionId"] = sessionId;
        else if (args.at("scope") != "navigator") throw std::invalid_argument("Invalid Navigator memory scope");
        if (args.contains("id")) note["id"] = args.at("id");
        store.apply(workspace, note, registry.flows());
        entry.update({{"action", noteAction(note)}, {"text", note.contains("sessionId") ? "Voyage memory" : "Navigator memory"}});
    } else if (session->getInfo().mode != ExecutionMode::SLOP) {
        throw std::logic_error("Navigator delegation requires a Slop Discussion");
    } else if (action == "link_flow") {
        store.linkFlow(workspace, id, args.at("flowId"), registry.flows());
        entry.update({{"action", "Linked flow"}, {"text", args.at("flowId")}});
    } else if (action == "share") {
        shareVoyage(workspace, sessionId, args.at("peerId"), args.at("text"));
    } else throw std::invalid_argument("Unsupported Navigator action");
    if (action != "share") store.log(workspace, id, entry);
    registry.publishSessionActivity(true);
    return {{"ok", true}};
}
