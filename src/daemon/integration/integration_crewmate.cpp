#include "integration.hpp"
#include "../crewmates/crewmate_store.hpp"
#include "../crewmates/webhook.hpp"
#include "../session/session_journal.hpp"
#include <asio/post.hpp>
#include <algorithm>
#include <cctype>
#include <iostream>
#include <map>
#include <set>
#include <string_view>

namespace {
using Json = nlohmann::json;

const Json& byId(const Json& values, const char* field, const std::string& id) {
    for (const auto& value : values)
        if (value.at(field) == id) return value;
    throw std::invalid_argument("Crewmate or dive not found");
}

// Only include visible conversation text. Never export tool output, provider
// envelopes, permission replies or a co-crewmate's journal.
Json previousDive(SessionRegistry& registry, const std::string& id, bool result, bool includeSingleAnswer) {
    const auto info = registry.inspect(id);
    SessionJournal journal(registry.storageDirectory() / info.id, {}, true);
    auto read = journal.reader({}, false);
    auto messages = Json::array();
    std::size_t remaining = 24000;
    auto positions = journal.diveMessagePositions(result, includeSingleAnswer);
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
    if (!item.contains("status") || item.at("status") == "completed") return;
    if (item.at("running") == true) {
        item["status"] = item.contains("waitingFor") ? "paused" : "running";
        item.erase("pauseReason");
    } else item["status"] = "paused";
}

// Models only need references and status to choose a target. Do not copy the
// catalog's notes, revisions, exchanges or Logbook into other conversations.
Json summaries(const Json& conversations, const Json& activity, const std::string& exclude = {},
        const std::optional<std::string>& only = {}) {
    auto result = Json::array();
    for (const auto& item : conversations) {
        if (item.at("sessionId") == exclude || (only && item.at("sessionId") != *only)) continue;
        Json summary{{"sessionId", item.at("sessionId")}, {"title", item.at("title")}, {"updatedAt", item.at("updatedAt")}};
        if (item.contains("status")) summary["status"] = item.at("status");
        if (item.contains("pauseReason")) summary["pauseReason"] = item.at("pauseReason");
        if (item.contains("followUpAllowed")) summary["followUpAllowed"] = item.at("followUpAllowed");
        addActivity(summary, activity);
        result.push_back(std::move(summary));
    }
    // Model context and crewmate_list prioritize activity, unlike the launch-ordered UI.
    std::stable_sort(result.begin(), result.end(), [](const Json& a, const Json& b) {
        return a.at("updatedAt") > b.at("updatedAt");
    });
    return result;
}

std::string coordinationNeed(const Json& args) {
    std::size_t bytes = 0;
    for (const auto* field : {"finding", "relevance", "evidence", "need"}) {
        const auto& text = args.at(field).get_ref<const std::string&>();
        bytes += text.size();
        if (args.size() != 5 || bytes > 8000 || text.find_first_not_of(" \t\r\n\v\f") == std::string::npos)
            throw std::invalid_argument("Expected only nonblank finding, relevance, evidence and need up to 8000 bytes total");
    }
    return CoordinationChain::normalized(args.at("need").get_ref<const std::string&>());
}

std::string noteAction(const Json& note) {
    if (note.at("text") == "") return "Deleted memory";
    return note.contains("id") ? "Updated memory" : "Added memory";
}

void renameField(Json& object, const char* key, const char* legacy) {
    if (!object.contains(key)) return;
    object[legacy] = std::move(object.at(key));
    object.erase(key);
}

void legacyProfile(Json& profile) {
    renameField(profile, "cocrewmateIds", "conavigatorIds");
    for (auto& listener : profile.at("listeners"))
        if (listener.at("kind") == "dive") listener["kind"] = "voyage";
}

// Adapt only known protocol fields. Names, messages, notes and flow definitions
// can themselves contain these terms and must survive unchanged.
void legacyCrewmateReply(Json& reply) {
    reply["type"] = "navigator.state";
    renameField(reply, "crewmateId", "navigatorId");
    auto& state = reply.at("state");
    for (auto& flow : state.at("flows")) renameField(flow, "crewmateId", "navigatorId");
    for (auto& crewmate : state.at("crewmates")) {
        legacyProfile(crewmate);
        for (auto& revision : crewmate.at("revisions")) {
            legacyProfile(revision);
            for (auto& flow : revision.at("flows")) renameField(flow, "crewmateId", "navigatorId");
            auto& summary = revision.at("summary");
            if (summary == "Created crewmate") summary = "Created navigator";
            else if (summary == "Updated crewmate") summary = "Updated navigator";
            else if (summary == "Unlinked deleted Co-Crewmate") summary = "Unlinked deleted conavigator";
            else if (summary == "Removed listeners for deleted dive") summary = "Removed listeners for deleted voyage";
        }
        // A listener can have the same name as a share. Without the receipt on
        // this Logbook page, leave even a matching prefix alone.
        constexpr std::string_view SHARE_PREFIX = "Co-Crewmate: ";
        std::map<std::string, std::string> shares, launches;
        for (const auto& event : crewmate.at("logbook")) {
            if (event.at("action") != "Received message" || !event.contains("routingId") || event.contains("triggerId")) continue;
            const auto& source = event.at("source").get_ref<const std::string&>();
            if (source.starts_with(SHARE_PREFIX)) shares.emplace(event.at("routingId").get<std::string>(), source);
        }
        for (auto& event : crewmate.at("logbook")) {
            renameField(event, "diveId", "voyageId");
            auto& action = event.at("action");
            if (action == "Created dive") action = "Created voyage";
            else if (action == "Updated dive") action = "Updated voyage";
            else if (action == "Requested stop" && event.at("text") == "Dive was not running")
                event["text"] = "Voyage was not running";
            else if (action == "Added memory" || action == "Updated memory" || action == "Deleted memory") {
                // Only these actions carry a generated scope label instead of note text.
                auto& label = event.at("text");
                if (label == "Dive memory") label = "Voyage memory";
                else if (label == "Crewmate memory") label = "Navigator memory";
            }
            if (event.contains("triggerId")) continue;
            auto& source = event.at("source").get_ref<std::string&>();
            if (event.contains("routingId")) {
                const auto share = shares.find(event.at("routingId").get_ref<const std::string&>());
                if (share == shares.end() || share->second != source) continue;
                if (action == "Created voyage" && event.contains("voyageId"))
                    launches.emplace(event.at("voyageId").get<std::string>(), source);
                source.replace(0, SHARE_PREFIX.size(), "Co-navigator: ");
            } else if (event.contains("voyageId") && !event.contains("sessionId") && source == "Dive") {
                source = "Voyage";
            }
        }
        for (auto& dive : crewmate.at("dives")) {
            const auto launch = launches.find(dive.at("sessionId").get_ref<const std::string&>());
            auto& source = dive.at("source").get_ref<std::string&>();
            if (launch != launches.end() && launch->second == source)
                source.replace(0, SHARE_PREFIX.size(), "Co-navigator: ");
            for (auto& exchange : dive.at("exchanges")) {
                renameField(exchange, "crewmateId", "navigatorId");
                for (auto& message : exchange.at("messages")) renameField(message, "crewmateId", "navigatorId");
            }
        }
        renameField(crewmate, "dives", "voyages");
    }
    renameField(state, "crewmates", "navigators");
}
}

// Keep the original text for the router and Logbook, not for duplicate detection.
std::string CoordinationChain::normalized(const std::string& text) {
    std::string key;
    bool space = false;
    for (const unsigned char c : text) {
        if (std::isspace(c)) {
            space = !key.empty();
        } else {
            if (space) key += ' ';
            key += static_cast<char>(std::tolower(c));
            space = false;
        }
    }
    return key;
}

void Integration::resetDeletedCrewmate() {
    detachSession();
    resetConversationDefaults();
    reviewedDives.clear();
    deferredReports.clear();
    // Reuse the normal session.reset path, including a separate draft and
    // permission root per viewer, before servicing any queued client requests.
    for (const auto& client : peers) {
        if (peers.size() > 1)
            client->pendingReset = std::make_unique<asio::steady_timer>(io, asio::steady_timer::time_point::max());
        IntegrationRequest reset;
        reset.type = "session.new";
        reset.remoteSource = client;
        events->pushFront(std::move(reset));
    }
}

bool Integration::deleteCrewmate(const std::string& workspace, const Json& input) {
    if (!input.contains("permanent") || !input.at("permanent").is_boolean() || !input.at("permanent").get<bool>())
        throw std::invalid_argument("Confirm permanent Crewmate deletion before continuing.");
    const auto id = input.at("crewmateId").get<std::string>();
    if (id.empty()) throw std::invalid_argument("Missing Crewmate ID");
    bool committed = false;
    const auto begin = [&](const std::set<std::string>& families) {
        std::vector<std::shared_ptr<Integration>> views;
        // Check every mailbox, including detached work and hidden routing, on
        // the owner thread without yielding between the check and the commit.
        for (const auto& context : registry.workspaceClients()) {
            if (context->preparingCrewmateId == id)
                throw std::logic_error("Wait for this Crewmate to finish preparing a conversation before deleting it.");
            if (!context->session) continue;
            const auto& info = context->session->getInfo();
            if (!families.contains(info.discussionId.empty() ? info.id : info.discussionId)) continue;
            if (!context->workingSessionFamily().empty() || (context.get() != this && context->dispatching) ||
                context->queuedRemoteRequestBytes || context->reattaching || context->replacingView ||
                !context->pendingWorkspace.empty() || std::ranges::any_of(context->peers, &IntegrationPeer::joining) ||
                (context->implementationRun && context->implementationRun->status == "running"))
                throw std::logic_error("Wait for this Crewmate's work to finish before deleting it.");
            views.push_back(context);
        }
        registry.crewmates().apply(workspace, input, registry.flows());
        committed = true;
        for (const auto& view : views) view->resetDeletedCrewmate();
    };
    bool complete = true;
    try { registry.purgeCrewmate(id, begin); }
    catch (const std::exception& error) {
        if (!committed) throw;
        std::cerr << "[sosd] Crewmate cleanup pending: " << error.what() << '\n';
        registry.publishSessionActivity(true);
        complete = false;
    }
    registry.publishFlows();
    registry.scheduleCrewmateTimer();
    return complete;
}

bool Integration::webhookDiveBusy(const std::string& id) {
    if (id.empty()) return false;
    if (registry.isLoading(id) || registry.recoveredDrafts.contains(id) || !registry.crewmates().validationId(id).empty())
        return true;
    const auto target = registry.familyExecution(id, nullptr);
    if (target && ((target.get() != this && target->dispatching) || target->replacingView || target->retracting ||
            !target->workingSessionFamily().empty() || !target->waitingFor().empty() || !target->events->empty() ||
            (target->retraction && std::chrono::steady_clock::now() < target->retraction->deadline &&
                registry.crewmates().diveCompleted(id)))) return true;
    const auto info = registry.inspect(id);
    if (info.recovery || info.frozen || !info.activeImplementationId.empty()) return true;
    if (target) return target->session->canRedo();
    // familyExecution excludes mailboxes draining a cancellation. A new request must
    // still wait for their journal to be released, not claim and lose its delivery.
    for (const auto& context : registry.workspaceClients())
        if (context->closing && context->session && context->session->getInfo().id == id) return true;
    SessionJournal journal(registry.storageDirectory() / id, {}, true);
    return journal.navigationPending() || journal.canRedo();
}

Json Integration::handleCrewmate(const IntegrationRequest& request) {
    if (!peer || peer->launchWorkspace.empty()) throw std::logic_error("Configure a workspace before using Crewmates");
    const auto workspace = peer->launchWorkspace.string();
    registry.requireWorkspaceAvailable(workspace);
    auto& store = registry.crewmates();
    const auto& input = request.crewmateCommand;
    if (!input.is_object() || input.contains("addedBy")) throw std::invalid_argument("Invalid Crewmate request");
    // Managed web terminates portal mTLS upstream of the local Unix bridge.
    // An Integration Key (even one claiming kind=web) cannot provision it.
    const bool managedBridge = !peer->isRemote() && peer->kind == "web" && !session;
    const auto activeOwner = [&](const std::string& id) {
        // Only a missing or deleted row is an invalid argument here. Database
        // and workspace failures must not tell the portal to revoke a binding.
        try { store.requireActive(workspace, id); }
        catch (const std::invalid_argument&) { return false; }
        return true;
    };
    const auto missingOwner = [&](const std::string& id) -> Json {
        // Keep the key until the first authenticated request after deletion.
        // An owner active in a different workspace still needs its policy.
        if (!store.isActive(id)) removeManagedWebhook(id);
        return {{"type", "crewmate.webhookMissing"}, {"requestId", request.requestId}};
    };
    if (request.type == "crewmate.webhookProfile") {
        if (request.legacyCrewmateProtocol || !managedBridge || !input.contains("crewmateId") ||
                !input.at("crewmateId").is_string()) throw std::invalid_argument("Webhook rejected");
        const auto& id = input.at("crewmateId").get_ref<const std::string&>();
        const bool active = activeOwner(id);
        configureWebhook(input, active);
        if (!active) return missingOwner(id);
        return {{"type", "crewmate.webhookConfigured"}, {"requestId", request.requestId}};
    }
    if (request.type == "crewmate.ingest") {
        if (request.legacyCrewmateProtocol) throw std::invalid_argument("Use crewmate.ingest for webhook events");
        auto incoming = verifyWebhook(input, managedBridge);
        // Check the active owner in this connection's workspace before revealing receipt status.
        if (incoming.managed && !activeOwner(incoming.crewmateId)) return missingOwner(incoming.crewmateId);
        auto status = store.webhookStatus(workspace, incoming);
        if (status == "ready") {
            const auto bound = store.webhookDive(workspace, incoming);
            if (webhookDiveBusy(bound)) status = "busy";
            else {
                Json event{{"kind", "webhook"}, {"name", "Webhook: " + incoming.source},
                    {"boundDiveId", bound}, {"webhook", incoming.context()}};
                routeCrewmateEvent(workspace, incoming.crewmateId, std::move(event), std::make_shared<const WebhookEvent>(incoming));
                status = "accepted";
            }
        }
        return {{"type", "crewmate.ingested"}, {"requestId", request.requestId}, {"status", status}};
    }
    Json reply{{"type", "crewmate.state"}, {"requestId", request.requestId}};
    if (request.type == "crewmate.trigger") {
        triggerCrewmate(workspace, input.at("crewmateId"), input.at("id"));
    } else if (request.type == "crewmate.share") {
        const auto sessionId = input.at("sessionId").get<std::string>();
        const auto id = store.owner(workspace, sessionId);
        if (id.empty() || input.at("crewmateId") != id) throw std::invalid_argument("Invalid source dive");
        shareDive(workspace, sessionId, input.at("peerId"), input.at("text"));
    } else if (request.type == "crewmate.delete") {
        // Failures have no state to translate, even for navigator.delete.
        if (!deleteCrewmate(workspace, input))
            return {{"type", "request.failed"}, {"requestId", request.requestId}, {"code", "crewmate_cleanup_pending"},
                {"error", "Crewmate deleted. Cleanup is pending and will resume when the daemon restarts."}};
    } else if (request.type != "crewmate.list") {
        const auto id = store.apply(workspace, input, registry.flows());
        if (request.type == "crewmate.save") reply["crewmateId"] = id;
        if (request.type == "crewmate.note") {
            const auto target = input.value("sessionId", "");
            store.log(workspace, id, {{"source", "You"}, {"action", noteAction(input)}, {"diveId", target},
                {"text", target.empty() ? "Crewmate memory" : "Dive memory"}});
        }
        registry.scheduleCrewmateTimer();
    }
    if (request.type != "crewmate.list") registry.publishSessionActivity(true);
    auto state = store.state(workspace, registry.flows());
    const auto activity = registry.sessionActivity();
    if (request.type == "crewmate.list" && input.contains("before")) {
        const auto id = input.at("crewmateId").get<std::string>();
        auto page = store.logbook(workspace, id, input.at("before").get<std::string>());
        for (auto& nav : state.at("crewmates")) if (nav.at("id") == id) nav["logbook"] = std::move(page);
        reply["crewmateId"] = id;
        reply["before"] = input.at("before");
    }
    for (auto& nav : state.at("crewmates")) {
        nav.erase("routing");
        for (auto& item : nav.at("sessions")) addActivity(item, activity);
        for (auto& item : nav.at("dives")) {
            item.erase("followUpAllowed"); // Only coordinators need this routing condition.
            addActivity(item, activity);
        }
    }
    reply["state"] = std::move(state);
    if (request.legacyCrewmateProtocol) legacyCrewmateReply(reply);
    return reply;
}

int Integration::prepareDive(const std::string& workspace, bool recovering, const std::string& decisionFor) {
    reviewedDives.clear();
    diveOutcome = DiveOutcome::UNSPECIFIED;
    validationCheck.clear();
    auto& store = registry.crewmates();
    // Only an interrupted legacy worker can resume against its original dive revision.
    const auto current = session->getInfo().id;
    if (recovering) navigationParent = store.discussionFor(current);
    const auto& sessionId = navigationParent.empty() ? current : navigationParent;
    const auto kind = store.kind(sessionId);
    const bool routing = kind == "routing";
    if ((routing && !automaticDiveTurn) || (kind == "session" && automaticDiveTurn) || kind.empty())
        throw std::logic_error("Invalid Crewmate conversation");
    const auto id = store.owner(workspace, sessionId);
    const auto state = store.state(workspace, registry.flows(), routing ? sessionId : std::string{});
    const auto& nav = byId(state.at("crewmates"), "id", id);
    const auto& dive = byId(nav.at(routing ? "routing" : kind == "session" ? "sessions" : "dives"), "sessionId", sessionId);
    const auto& revisions = nav.at("revisions");
    const auto& turns = dive.at(navigationParent.empty() ? "turns" : "navigationTurns");
    if (recovering && turns.empty()) throw std::logic_error("No saved Crewmate revision");
    diveTurnId = recovering ? turns.back().at("anchor").get<std::string>() : std::string{};
    const int revision = recovering ? turns.back().at("revision") : nav.at("revision");
    const auto& config = revisions.at(revision - 1);
    Json context{{"name", config.at("name")}, {"role", config.at("prompt")}, {"kind", kind}};
    std::string notes;
    if (!decisionFor.empty() && (dive.value("validationId", "") != decisionFor || dive.at("status") != "paused"))
        throw std::logic_error("This dive validation is no longer pending");
    // Neither the public-reply turn nor its router may import private context from
    // unrelated conversations, linked flows, Co-Crewmates or saved notes.
    if (!webhook) {
        context.update({{"revision", revision}, {"crewmateId", id}, {"sessionId", sessionId},
            {"cocrewmates", Json::array()}, {"flows", Json::array()}});
        if (kind == "dive") {
            context["diveId"] = sessionId;
            if (decisionFor.empty() && dive.contains("validationId")) context["validationPending"] = true;
            if (automaticDiveTurn && !automaticCheck.empty()) context["checkRunId"] = automaticCheck;
            if (!decisionFor.empty()) {
                const auto run = registry.flows().validationRun(sessionId, decisionFor);
                if (!run.empty()) context["checkRunId"] = run;
            }
        }
        const auto activity = registry.sessionActivity();
        if (routing && !coordinationRouting) context["directSessions"] = summaries(nav.at("sessions"), activity);
        for (const auto& flow : config.at("flows")) {
            // Use the turn's saved revision, not a live definition that may have changed during recovery.
            auto inputs = Json::array();
            for (const auto& stage : flow.at("definition").at("stages")) for (const auto& node : stage)
                if (node.value("input", false)) inputs.push_back({{"id", node.at("id")}, {"name", node.at("name")}});
            if (inputs.empty()) inputs.push_back({{"id", "input"}, {"name", "Input"}});
            context["flows"].push_back({{"id", flow.at("id")}, {"name", flow.at("name")},
                {"scope", flow.contains("crewmateId") ? "crewmate" : "user"}, {"inputs", std::move(inputs)}});
        }
        for (const auto& other : state.at("crewmates")) {
            const auto& peers = config.at("cocrewmateIds");
            if (std::find(peers.begin(), peers.end(), other.at("id")) != peers.end())
                context["cocrewmates"].push_back({{"id", other.at("id")}, {"name", other.at("name")}});
        }
        Json memories{{"crewmateNotes", recent(nav.at("memories"), 8000)}};
        if (kind == "dive") memories["diveNotes"] = recent(dive.at("memories"), 8000);
        notes = "\n" + memories.dump();
        auto past = summaries(nav.at("dives"), activity, sessionId);
        std::reverse(past.begin(), past.end());
        context["previousDives"] = recent(past, 8000);
        auto shared = Json::array();
        for (const auto& other : dive.at("exchanges")) {
            shared.push_back({{"crewmateId", other.at("crewmateId")}, {"sessionId", other.at("sessionId")},
                {"messages", recent(other.at("messages"), 4000)}});
        }
        context["sharedSessions"] = recent(shared, 12000);
    }
    session->setCrewmate(context.dump(), [executor = io.get_executor(), owner = weak_from_this(), workspace, sessionId, current]
        (const Json& args, const std::function<void()>& check) {
        // Serialize mutations with session and flow operations on the daemon owner thread.
        std::packaged_task<Json()> task([owner, workspace, sessionId, current, args, check] {
            const auto self = owner.lock();
            if (!self || self->closing || !self->session || self->session->getInfo().id != current) throw core::Cancelled();
            if (check) check();
            return self->crewmateAction(workspace, sessionId, args);
        });
        auto result = task.get_future();
        asio::post(executor, std::move(task));
        return result.get();
    }, automaticDiveTurn, std::move(notes), kind != "dive", workspace,
        kind == "dive" && dive.at("status") == "completed", passiveDiveTurn, coordinationRouting,
        nav.at("disabledMcps").get<std::set<std::string>>());
    return revision;
}

Json Integration::crewmateAction(const std::string& workspace, const std::string& sessionId, const Json& args) {
    registry.requireWorkspaceAvailable(workspace);
    auto& store = registry.crewmates();
    const auto id = store.owner(workspace, sessionId);
    const auto kind = store.kind(sessionId);
    const bool routing = kind == "routing";
    const bool coordinator = routing || kind == "session";
    if (id.empty() || !session || (coordinator && (session->getInfo().id != sessionId || routing != automaticDiveTurn)))
        throw std::logic_error("Crewmate conversation unavailable");
    const auto action = args.at("action").get<std::string>();
    if (webhook) {
        const bool allowed = routing ? !webhookResolved && (action == "list" || action == "read" || action == "start" ||
            action == "update" || action == "skip") : action == "outcome" && !args.contains("checkRunId");
        if (!allowed) throw std::logic_error("This action is unavailable for a webhook event");
    }
    if (action == "trigger") {
        const auto& info = session->getInfo();
        if (passiveDiveTurn || info.id != sessionId || info.navigationWorker || routing != info.crewmateRouting ||
                (!routing && (kind != "dive" || store.diveCompleted(sessionId))))
            throw std::logic_error("Only an unfinished dive or routing decision can request coordination");
        constexpr std::size_t MAX_TRIGGERS = 4;
        const auto need = coordinationNeed(args);
        if (!coordination) coordination = std::make_shared<CoordinationChain>();
        if (coordination->needs.contains(need)) throw std::logic_error("This coordination need was already sent. Do not retry.");
        if (coordination->needs.size() >= MAX_TRIGGERS) throw std::logic_error("Coordination trigger limit reached. Do not retry.");
        Json event{{"kind", "coordination"}, {"name", "Coordination"}, {"sourceSessionId", sessionId},
            {"finding", args.at("finding")}, {"relevance", args.at("relevance")},
            {"evidence", args.at("evidence")}, {"need", args.at("need")}};
        routeCrewmateEvent(workspace, id, std::move(event));
        coordination->needs.insert(need);
        return {{"ok", true}};
    }
    if (action == "listen" || action == "wait") {
        if (kind != "dive" || session->getInfo().id != sessionId || automaticDiveTurn || store.diveCompleted(sessionId))
            throw std::logic_error("Only a human-led unfinished dive can observe other dives");
        if (action == "wait" && (queuedMessage || !store.validationId(sessionId).empty()))
            throw std::logic_error("Cannot wait with pending input or validation");
        const auto now = std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::system_clock::now().time_since_epoch()).count();
        auto result = store.coordinateDive(workspace, sessionId, args, now);
        if (result.at("status") == "waiting") diveOutcome = DiveOutcome::WAITING;
        registry.scheduleCrewmateTimer();
        dispatchDiveObservations();
        return result;
    }
    if (automaticDiveTurn && (action == "check" || (action == "outcome" && args.contains("checkRunId")))) {
        if (automaticCheck.empty() || args.at(action == "check" ? "runId" : "checkRunId") != automaticCheck)
            throw std::logic_error("An automated turn can only review the check that woke it");
    }
    if (action == "check") {
        if (kind != "dive" || session->getInfo().id != sessionId || passiveDiveTurn || store.diveCompleted(sessionId))
            throw std::logic_error("Only the original unfinished dive can resolve this check");
        if (queuedMessage || !store.validationId(sessionId).empty() || diveOutcome != DiveOutcome::UNSPECIFIED)
            throw std::logic_error("Resolve pending input or human validation before acting on a check");
        const auto decision = args.at("checkAction").get<std::string>();
        // Never allow the model to dispatch the store's trusted validation or verdict actions.
        if (decision != "continue" && decision != "correct" && decision != "stop")
            throw std::invalid_argument("Expected continue, correct or stop");
        auto& flows = registry.flows();
        const auto flowId = flows.resolveCheck(workspace, sessionId, args.at("runId"), decision, args.value("instructions", ""));
        // Continuing a check is not authorization to start unrelated submissions.
        if (decision != "stop") dispatchJobs(flows.readyTriggeredJobs(workspace, flowId));
        registry.publishFlows();
        return {{"ok", true}};
    }
    if (action == "outcome") {
        if (kind != "dive" || session->getInfo().id != sessionId || passiveDiveTurn)
            throw std::logic_error("Only the current dive can declare its outcome");
        if (store.diveCompleted(sessionId)) throw std::logic_error("This dive is already completed");
        if (queuedMessage) throw std::logic_error("Cannot declare an outcome with pending input");
        const auto outcome = args.value("outcome", "");
        if (args.size() != 3 + args.count("checkRunId") || (outcome != "validation" && outcome != "completed") ||
                args.value("message", "").find_first_not_of(" \t\r\n\v\f") == std::string::npos)
            throw std::invalid_argument("Expected a dive outcome of validation or completed and a nonblank final message");
        if (!store.validationId(sessionId).empty())
            throw std::logic_error("Human validation is still pending. Discuss the work without declaring another outcome.");
        if (outcome == "completed" && registry.flows().hasDiveWork(sessionId))
            throw std::logic_error("This dive still has outstanding flow work. Wait for its result without polling.");
        if (outcome == "validation") {
            // An omitted checkRunId must never turn a check's approval into an unrelated
            // dive decision: refusal would otherwise leave the check free to continue.
            const auto reviews = registry.flows().pendingReviews(workspace, sessionId);
            auto run = args.value("checkRunId", automaticDiveTurn ? automaticCheck : std::string{});
            if (run.empty() && !reviews.empty()) {
                if (automaticDiveTurn || reviews.size() != 1)
                    throw std::invalid_argument("Specify the pending Crewmate Check to validate with checkRunId");
                run = *reviews.begin();
            }
            if (!run.empty() && !reviews.contains(run))
                throw std::invalid_argument("Select a pending Crewmate Check in this dive");
            validationCheck = std::move(run);
        } else if (args.contains("checkRunId")) {
            throw std::invalid_argument("Only validation accepts checkRunId");
        }
        diveOutcome = outcome == "validation" ? DiveOutcome::VALIDATION : DiveOutcome::COMPLETED;
        return {{"ok", true}};
    }
    const bool diveRead = action == "dive_read";
    if (diveRead && (kind != "dive" || session->getInfo().id != sessionId || args.size() != 2))
        throw std::invalid_argument("Expected a sessionId for another dive");
    if (action == "list" || action == "read" || diveRead) {
        const auto state = store.state(workspace, registry.flows());
        const auto& dives = byId(state.at("crewmates"), "id", id).at("dives");
        const auto activity = registry.sessionActivity();
        std::optional<std::string> bound;
        if (webhook) bound = store.webhookDive(workspace, *webhook);
        if (action == "list") return {{"dives", summaries(dives, activity, sessionId, bound)}};
        const auto other = args.at("sessionId").get<std::string>();
        if (other == sessionId) throw std::invalid_argument("Choose a different dive");
        if (bound && *bound != other)
            throw std::invalid_argument("Only the dive bound to this conversation can be read");
        const auto& dive = byId(dives, "sessionId", other);
        const bool result = args.value("result", false);
        auto report = previousDive(registry, other, result, diveRead);
        report["sessionId"] = other;
        report["status"] = dive.at("status");
        if (dive.contains("pauseReason")) report["pauseReason"] = dive.at("pauseReason");
        if (dive.contains("followUpAllowed")) report["followUpAllowed"] = dive.at("followUpAllowed");
        addActivity(report, activity);
        if (!webhook && coordinator && session->getInfo().memoryMode != MemoryMode::OFF)
            report["memories"] = recent(dive.at("memories"), 16000);
        if (coordinator && !result && !report.at("messages").empty() && (!webhook || !report.at("running").get<bool>()))
            reviewedDives[other] = {dive.value("followUpAllowed", false), webhook ? store.lastEvent(other) : std::string{}};
        return report;
    }
    if (coordinator && (action == "start" || action == "update" || (action == "stop_dive" && !routing)))
        return routeDive(workspace, sessionId, args);

    Json result{{"ok", true}};
    Json entry{{"source", routing ? "Routing" : coordinator ? "Session" : "Dive"},
        {"parentId", kind == "session" ? store.sessionRequest(sessionId) : store.lastEvent(sessionId)},
        {routing ? "routingId" : coordinator ? "sessionId" : "diveId", sessionId}};
    if (coordinator && action == "skip") {
        entry.update({{"action", "No action"}, {"text", args.at("text")}});
    } else if (routing && !coordinationRouting && action == "notify") {
        const auto target = args.at("sessionId").get<std::string>();
        if (store.owner(workspace, target) != id || store.kind(target) != "session" || registry.isLoading(target))
            throw std::invalid_argument("Choose an available direct session of this Crewmate");
        const auto text = args.at("text").get<std::string>();
        if (text.size() > 8192) throw std::invalid_argument("Crewmate update is too long");
        deliverNavigationResult({target, "Automated Crewmate update:\n" + text, {}});
        entry.update({{"action", "Notified user"}, {"text", text}, {"sessionId", target}});
    } else if (automaticDiveTurn) {
        throw std::logic_error("Automated Crewmate work is read-only");
    } else if (action == "note") {
        if (session->getInfo().memoryMode != MemoryMode::READ_WRITE) throw std::logic_error("Memory is not writable");
        Json note{{"type", "crewmate.note"}, {"crewmateId", id}, {"text", args.at("text")}};
        if (args.at("scope") == "dive" && !coordinator) note["sessionId"] = sessionId;
        else if (args.at("scope") != "crewmate") throw std::invalid_argument("Invalid Crewmate memory scope");
        if (args.contains("id")) note["id"] = args.at("id");
        if (auto before = store.applyNote(workspace, note)) result["previousText"] = std::move(*before);
        entry.update({{"action", noteAction(note)}, {"text", note.contains("sessionId") ? "Dive memory" : "Crewmate memory"}});
    } else if (session->getInfo().mode != ExecutionMode::SLOP) {
        throw std::logic_error("Crewmate delegation requires a Slop Discussion");
    } else if (action == "link_flow") {
        store.linkFlow(workspace, id, args.at("flowId"), registry.flows());
        entry.update({{"action", "Linked flow"}, {"text", args.at("flowId")}});
    } else if (action == "share") {
        shareDive(workspace, sessionId, args.at("peerId"), args.at("text"));
    } else throw std::invalid_argument("Unsupported Crewmate action");
    if (action != "share") {
        store.log(workspace, id, entry, [&](const std::string&) {
            if (webhook && action == "skip") store.resolveWebhook(workspace, *webhook, sessionId, {});
        });
        if (webhook && action == "skip") webhookResolved = true;
    }
    registry.publishSessionActivity(true);
    return result;
}
