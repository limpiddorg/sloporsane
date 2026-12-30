#include "integration.hpp"
#include "../navigators/navigator_store.hpp"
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
        if (result.is_object() && result.value("type", "") == "request.failed")
            co_await recordNavigatorEvent("Failed", "Voyage could not start: " + result.value("error", "Unknown error"));
        else co_await recordNavigatorEvent("Cancelled", "Voyage cancelled before starting.");
        co_return nullptr;
    }
    result.erase("requestId");
    result["turnRequestId"] = turnRequestId;
    co_return result;
}

asio::awaitable<void> Integration::recordNavigatorEvent(std::string action, std::string text) {
    if (!session || retracting || (closing && !session->getInfo().navigatorRouting)) co_return;
    try {
        const auto id = session->getInfo().id;
        const auto workspace = registry.voyageWorkspace(id);
        if (workspace.empty()) co_return;
        auto& store = registry.navigators();
        const auto kind = store.kind(id);
        const bool message = action == "Received message";
        std::optional<Message> objective;
        if (action == "Completed") {
            text = session->navigationAnswer(objective);
            if (text.empty()) text = "Execution completed.";
        }
        std::vector<std::string> destinations;
        std::string parent;
        if (!navigationParent.empty()) {
            // Legacy workers can finish an interrupted turn, but no new voyage starts one.
            if (message || action == "Waiting for input") co_return;
            destinations.push_back(navigationParent);
        } else {
            const auto source = kind == "session" ? "Session" : kind == "routing" ? "Routing" : "Voyage";
            Json entry{{"source", message ? "You" : source}, {"action", action}, {"text", text}, {kind + "Id", id}};
            if (!message) entry["parentId"] = kind == "session" ? store.sessionRequest(id) : store.lastEvent(id);
            parent = store.log(workspace, store.owner(workspace, id), entry);
            if (session->getInfo().navigatorRouting && kind == "routing" &&
                    (action == "Completed" || action == "Cancelled" || action == "Failed"))
                completedRouting = id;
            if (message || kind != "voyage") co_return;
            destinations = store.subscribers(id);
            text = "Voyage " + session->getInfo().title + " (" + id + ")\n\n" + text;
        }
        for (const auto& destination : destinations) {
            try {
                // A tab switch may have reserved a journal but not yet installed its mailbox.
                asio::steady_timer timer(io);
                const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(45);
                while (registry.isLoading(destination) && std::chrono::steady_clock::now() < deadline && !closing) {
                    timer.expires_after(std::chrono::milliseconds(5));
                    co_await timer.async_wait(asio::use_awaitable);
                }
                deliverNavigationResult({destination, text, std::move(objective), id, parent});
            } catch (const std::exception& failure) {
                std::cerr << "[sosd] Could not return voyage result: " << failure.what() << '\n';
            }
        }
    } catch (const std::exception& failure) {
        std::cerr << "[sosd] Could not record Navigator event: " << failure.what() << '\n';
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
    registry.requireNavigatorWritable(destination.getInfo());
    auto report = destination.saveNavigationResult(result.text, std::move(result.objective));
    // Record a receipt only after the actual append, including deferred deliveries.
    // The parent already contains the message. Do not copy it into the Logbook twice.
    if (!result.parentId.empty()) {
        try {
            auto& store = registry.navigators();
            const auto workspace = store.workspaceFor(result.destinationId);
            store.log(workspace, store.owner(workspace, result.destinationId), {{"source", "Voyage"},
                {"action", "Delivered to Session"}, {"text", ""}, {"sessionId", result.destinationId},
                {"voyageId", result.voyageId}, {"parentId", result.parentId}});
        } catch (const std::exception& error) {
            std::cerr << "[sosd] Could not record voyage delivery: " << error.what() << '\n';
        }
    }
    return report;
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
