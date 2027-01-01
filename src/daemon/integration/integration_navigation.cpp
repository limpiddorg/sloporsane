#include "integration.hpp"
#include "../crewmates/crewmate_store.hpp"
#include <asio/use_awaitable.hpp>
#include <iostream>

namespace {
using Json = nlohmann::json;
}

asio::awaitable<Json> Integration::startNavigation(const NavigationMission& mission) {
    if (!session || mission.request.sessionId != session->getInfo().id) co_return nullptr;
    providerConnection.restoreSelection(mission.selection);
    auto result = co_await handleRequest(mission.request);
    if (!result.is_object() || result.value("type", "") != "message.accepted") {
        preparingCancellation.reset();
        // A second queued report must not spin on an undeliverable first one.
        if (!mission.request.diveEventId.empty()) registry.deferredFlowDives.erase(mission.request.sessionId);
        if (result.is_object() && result.value("type", "") == "request.failed")
            co_await recordCrewmateEvent("Failed", "Dive could not start: " + result.value("error", "Unknown error"));
        else co_await recordCrewmateEvent("Cancelled", "Dive cancelled before starting.");
        co_return nullptr;
    }
    result.erase("requestId");
    result["turnRequestId"] = turnRequestId;
    co_return result;
}

asio::awaitable<void> Integration::recordCrewmateEvent(std::string action, std::string text) {
    if (!session || retracting || (closing && !session->getInfo().crewmateRouting)) co_return;
    try {
        const auto id = session->getInfo().id;
        const auto workspace = registry.diveWorkspace(id);
        if (workspace.empty()) co_return;
        auto& store = registry.crewmates();
        const auto kind = store.kind(id);
        const bool message = action == "Received message";
        std::optional<Message> objective;
        // A dive's lifecycle is public, but its replies and requests for input stay in its Discussion.
        if (kind == "dive" && !message) {
            if (store.diveCompleted(id)) co_return;
            text.clear();
        } else if (action == "Completed") {
            text = session->navigationAnswer(objective);
            if (text.empty()) text = "Execution completed.";
        }
        if (!navigationParent.empty()) {
            // Only interrupted legacy workers return a result to their own Discussion.
            if (message || action == "Waiting for input") co_return;
            // A tab switch may have reserved a journal but not yet installed its mailbox.
            asio::steady_timer timer(io);
            const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(45);
            while (registry.isLoading(navigationParent) && std::chrono::steady_clock::now() < deadline && !closing) {
                timer.expires_after(std::chrono::milliseconds(5));
                co_await timer.async_wait(asio::use_awaitable);
            }
            deliverNavigationResult({navigationParent, std::move(text), std::move(objective)});
            co_return;
        }
        const auto source = kind == "session" ? "Session" : kind == "routing" ? "Routing" : "Dive";
        Json entry{{"source", message ? "You" : source}, {"action", action}, {"text", text}, {kind + "Id", id}};
        if (!message) entry["parentId"] = kind == "session" ? store.sessionRequest(id) : store.lastEvent(id);
        const bool bind = kind == "dive" && action == "Awaiting validation" && !validationCheck.empty();
        // Commit the hold before making a human decision available. If binding fails the
        // validation rolls back; a partial write in the other direction cannot authorize work.
        store.log(workspace, store.owner(workspace, id), entry, [&](const std::string& validationId) {
            if (bind) registry.flows().resolveCheck(workspace, id, validationCheck, "validation", validationId);
        });
        if (bind) registry.publishFlows();
        if (kind == "dive" && action == "Waiting for input") observeDive();
        if (session->getInfo().crewmateRouting && kind == "routing" &&
                (action == "Completed" || action == "Cancelled" || action == "Failed"))
            completedRouting = id;
    } catch (const std::exception& failure) {
        std::cerr << "[sosd] Could not record Crewmate event: " << failure.what() << '\n';
    }
}

void Integration::deliverNavigationResult(NavigationResult result) {
    if (auto owner = registry.familyExecution(result.destinationId, nullptr)) {
        owner->events->push(std::move(result));
        return;
    }
    auto destination = registry.load(result.destinationId);
    saveNavigationResult(*destination, result);
    destination->recordUnseenCompletion();
    registry.publishSessionActivity(true);
}

Message Integration::saveNavigationResult(Session& destination, NavigationResult& result) {
    registry.requireCrewmateWritable(destination.getInfo());
    return destination.saveNavigationResult(result.text, std::move(result.objective));
}

Json Integration::receiveNavigationResult(NavigationResult result) {
    try {
        auto destination = discussion ? discussion : session;
        if (!destination || destination->getInfo().id != result.destinationId) {
            // The user switched sessions while the event was in the mailbox.
            deliverNavigationResult(std::move(result));
        } else if (destination->isExecuting()) {
            deferredReports.push_back(std::move(result));
        } else {
            const auto report = saveNavigationResult(*destination, result);
            if (peers.empty() || destination != session) destination->recordUnseenCompletion();
            registry.publishSessionActivity(true);
            if (destination == session) return {{"type", "harness.message_arrived"}, {"sessionId", result.destinationId},
                {"messages", Json::array({report})}};
        }
    } catch (const std::exception& error) {
        std::cerr << "[sosd] Could not append Navigation result: " << error.what() << '\n';
    }
    return nullptr;
}
