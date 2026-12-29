#include "integration.hpp"
#include "../navigators/navigator_store.hpp"
#include "../session/session_journal.hpp"
#include <asio/co_spawn.hpp>
#include <asio/use_awaitable.hpp>
#include <iostream>

namespace {
using Json = nlohmann::json;

// Only the final visible answer and a published objective cross journals. Tool results, provider envelopes,
// intermediate steps and approvals stay with the execution that produced them.
std::string navigationAnswer(SessionRegistry& registry, const std::string& id, std::optional<Message>& objective) {
    SessionJournal journal(registry.storageDirectory() / id, {}, true);
    auto read = journal.reader({}, false);
    const auto& summaries = journal.summaries();
    std::optional<std::size_t> answer;
    for (auto index = summaries.size(); index;) {
        const auto& item = summaries[--index];
        if (item.startsTurn()) break;
        if (item.objectivePlan && !objective) objective = read(index);
        if (!answer && item.role == MessageRole::ASSISTANT && !item.objectivePlan && !item.compaction && !item.recap)
            answer = index;
    }
    if (answer) {
        const auto message = read(*answer);
        std::string text;
        for (const auto& part : message.content) {
            if (const auto* item = std::get_if<TextContent>(&part)) text += item->text;
            else if (std::holds_alternative<ToolCallContent>(part)) return {};
        }
        return text;
    }
    return {};
}
}

Json Integration::navigateVoyage(const std::string& workspace, const std::string& voyageId, const Json& args) {
    auto& store = registry.navigators();
    auto worker = store.navigationFor(voyageId);
    auto target = worker.empty() ? nullptr : registry.familyExecution(worker, this);
    if (args.at("action") == "stop") {
        if (!target || target->workingSessionFamily().empty()) return {{"stopped", false}};
        IntegrationRequest stop;
        stop.type = "execution.cancel";
        target->prepareRequest(stop);
        return {{"stopped", stop.cancelApplied}};
    }

    const auto& parent = session->getInfo();
    IntegrationRequest request;
    request.type = "message.send";
    request.navigationUserRequest = session->lastUserMessage();
    request.remoteSource = permissionOwner;
    request.interpretCommands = false;
    request.text = args.at("text").get<std::string>();
    if (request.text.find_first_not_of(" \r\n\t") == std::string::npos) throw std::invalid_argument("Empty mission");
    request.messageMode = parent.mode;
    request.queuedLaunchWorkspace = workspace;
    request.queuedRoot = permissions->root();
    const bool detached = !target;
    if (detached) {
        target = std::make_shared<Integration>(io, std::unique_ptr<MessageChannel>{}, registry,
            titleGenerator, reasoningEffortsLoader, IntegrationHealthSettings{}, providers, summaryProvider, btwProvider, mcps,
            std::filesystem::path{}, notifyReply);
        if (worker.empty()) {
            SessionInfo info;
            info.title = "Navigation";
            info.navigationWorker = true;
            info.workspace = parent.workspace;
            info.configurationWorkspace = parent.configurationWorkspace;
            info.mode = parent.mode;
            info.memoryMode = parent.memoryMode;
            info.provider = parent.provider;
            info.model = parent.model;
            info.reasoning = parent.reasoning;
            info.contextLimit = parent.contextLimit;
            target->session = registry.create(std::move(info));
            worker = target->session->getInfo().id;
            try { store.bindNavigation(workspace, voyageId, worker); }
            catch (...) {
                target->session.reset();
                registry.deleteSession(worker);
                throw;
            }
        } else target->session = registry.load(worker);
    }
    const auto& info = target->session->getInfo();
    if (target->replacingView || info.id != worker || info.frozen || info.flowJob || !info.activeImplementationId.empty())
        throw std::logic_error("Navigation is unavailable");
    request.sessionId = worker;
    request.requestId = "navigation_" + worker + "_" + std::to_string(target->session->messageCount());
    if (target->session->isExecuting()) {
        // Use the ordinary steering slot. A late update becomes a new turn, but
        // must never replace a pending update or inherit another mode's grants.
        if (info.mode != parent.mode) throw std::logic_error("Stop Navigation before changing its execution mode");
        if (target->queuedMessage) throw std::logic_error("Navigation already has a pending update");
        // A different client can schedule the next mission, but must not inject
        // text into a turn running under the previous client's permissions.
        const auto sender = permissionOwner.lock();
        const bool sameSender = sender && sender == target->navigationSender.lock();
        target->session->setPendingInput(request.text, {}, {}, sameSender);
        target->queuedMessage = std::move(request);
        return {{"updated", sameSender}, {"queued", !sameSender}, {"running", true}};
    }
    if (target->preparingCancellation || info.recovery || target->session->canRedo())
        throw std::logic_error("Navigation is preparing or has pending history");
    target->session->setMemoryMode(parent.memoryMode);
    target->navigationParent = voyageId;
    target->prepareRequest(request);
    target->events->push(NavigationMission{std::move(request), providerConnection.selection()});
    if (detached) {
        // Reserve the worker before yielding: an immediate tab switch joins this
        // mailbox, and closing Discussion does not cancel the mission.
        registry.retainExecution(target);
        asio::co_spawn(io, target->run(), [target](std::exception_ptr error) {
            if (error) std::cerr << "[sosd] Navigation stopped unexpectedly\n";
            target->close();
        });
    }
    registry.publishSessionActivity(true);
    return {{"started", true}, {"running", true}};
}

asio::awaitable<Json> Integration::startNavigation(const NavigationMission& mission) {
    if (!session || mission.request.sessionId != session->getInfo().id) co_return nullptr;
    providerConnection.restoreSelection(mission.selection);
    auto result = co_await handleRequest(mission.request);
    if (!result.is_object() || result.value("type", "") != "message.accepted") {
        preparingCancellation.reset();
        co_await finishNavigation("Navigation could not start: " + (result.is_object() ? result.value("error", "cancelled") : "cancelled"));
        co_return nullptr;
    }
    result.erase("requestId");
    result["turnRequestId"] = turnRequestId;
    co_return result;
}

asio::awaitable<void> Integration::finishNavigation(std::string error) {
    try {
        std::optional<Message> objective;
        auto text = error.empty() ? navigationAnswer(registry, session->getInfo().id, objective) : error;
        if (text.empty()) text = "Navigation finished. Open Navigation for details.";
        // A tab switch may have reserved Discussion but not yet installed its mailbox.
        asio::steady_timer timer(io);
        const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(45);
        while (registry.isLoading(navigationParent) && std::chrono::steady_clock::now() < deadline && !closing) {
            timer.expires_after(std::chrono::milliseconds(5));
            co_await timer.async_wait(asio::use_awaitable);
        }
        deliverNavigationResult({navigationParent, std::move(text), std::move(objective)});
    } catch (const std::exception& failure) {
        std::cerr << "[sosd] Could not return Navigation result: " << failure.what() << '\n';
    }
}

void Integration::deliverNavigationResult(NavigationResult result) {
    if (auto owner = registry.familyExecution(result.voyageId, nullptr)) {
        owner->events->push(std::move(result));
        return;
    }
    auto destination = registry.load(result.voyageId);
    destination->saveNavigationResult(result.text, std::move(result.objective));
    destination->recordUnseenCompletion();
    registry.publishSessionActivity(true);
}

Json Integration::receiveNavigationResult(NavigationResult result) {
    try {
        auto destination = discussion ? discussion : session;
        if (!destination || destination->getInfo().id != result.voyageId) {
            // The user switched sessions while the event was in the mailbox.
            deliverNavigationResult(std::move(result));
        } else if (destination->isExecuting()) {
            deferredReports.push_back(std::move(result));
        } else {
            const auto report = destination->saveNavigationResult(result.text, std::move(result.objective));
            if (peers.empty() || destination != session) destination->recordUnseenCompletion();
            registry.publishSessionActivity(true);
            if (destination == session) return {{"type", "harness.message_arrived"}, {"sessionId", result.voyageId},
                {"messages", Json::array({report})}};
        }
    } catch (const std::exception& error) {
        std::cerr << "[sosd] Could not append Navigation result: " << error.what() << '\n';
    }
    return nullptr;
}
