#include "integration.hpp"
#include "../flows/flow_store.hpp"
#include <asio/co_spawn.hpp>
#include <iostream>

FlowStore& SessionRegistry::flows() {
    if (!flowStore) flowStore = std::make_shared<FlowStore>(directory);
    return *flowStore;
}

void SessionRegistry::publishFlows() {
    ++flowsVersion;
    for (const auto& [key, context] : executions) context->notifySessionsChanged(false);
}

nlohmann::json Integration::handleFlow(const IntegrationRequest& request) {
    // Attaching another session must never change where a flow can start work.
    if (!peer || peer->launchWorkspace.empty()) throw std::logic_error("Configure a workspace before using flows");
    const auto workspace = peer->launchWorkspace.string();
    auto& store = registry.flows();
    std::string flowId = request.flowId;
    if (request.type == "flow.save") {
        flowId = store.save(workspace, request.flowDefinition);
    } else if (request.type == "flow.read") {
        store.read(workspace, request.flowRunId);
    } else if (request.type == "flow.submit") {
        registry.requireWorkspaceAvailable(workspace);
        if (providers) providers->requireAuth(providerConnection.selection().provider);
        store.submit(workspace, flowId, request.text, providerConnection.selection());
        dispatchFlows(workspace);
    } else if (request.type == "flow.pause") {
        store.pause(workspace, flowId, request.flowPaused);
        if (!request.flowPaused) dispatchFlows(workspace);
    } else if (request.type != "flow.list") {
        throw std::invalid_argument("Unknown flow request");
    }
    if (request.type != "flow.list") registry.publishFlows();
    return {{"type", "flow.state"}, {"requestId", request.requestId}, {"flowId", flowId},
        {"flowRevision", registry.flowRevision()}, {"state", store.list(workspace)}};
}

void Integration::dispatchFlows(const std::string& workspace) {
    auto& store = registry.flows();
    for (auto& launch : store.ready(workspace)) {
        try {
            // Use the ordinary detached mailbox, journal and permission checks. Each agent
            // gets a fresh permission manager, even when it consumes the same result.
            auto target = std::make_shared<Integration>(io, std::unique_ptr<MessageChannel>{}, registry,
                titleGenerator, reasoningEffortsLoader, IntegrationHealthSettings{}, providers, summaryProvider, btwProvider, mcps);
            target->permissions->configure(workspace, launch.mode, true);
            target->providerConnection.restoreSelection(launch.selection);
            IntegrationRequest request;
            request.workspace = workspace;
            auto info = target->makeSessionInfo(request);
            info.title = launch.agentName + " · #" + std::to_string(launch.runNumber);
            target->session = registry.create(std::move(info), launch.instructions);
            target->flowRunId = launch.runId;
            target->flowWorkspace = workspace;
            target->flowText = std::move(launch.request);
            target->flowPrompt = std::move(launch.prompt);
            store.start(launch.runId, target->session->getInfo().id);
            registry.retainExecution(target);
            asio::co_spawn(io, target->run(), [target](std::exception_ptr error) {
                if (error && !target->flowRunId.empty()) target->finishFlowTurn("Agent session stopped unexpectedly");
                target->close();
            });
        } catch (const std::exception& error) {
            store.finish(launch.runId, std::nullopt, error.what());
        }
    }
}

asio::awaitable<void> Integration::launchFlowTurn() {
    IntegrationRequest request;
    request.type = "message.send";
    request.requestId = "flow_" + flowRunId;
    request.text = std::exchange(flowText, {});
    request.model.clear();
    request.queuedRoot = flowWorkspace;
    request.interpretCommands = false;
    try {
        co_await sendMessage(request);
        if (!session->isExecuting()) finishFlowTurn("Agent session did not start");
    } catch (const std::exception& error) {
        preparingCancellation.reset();
        finishFlowTurn(error.what());
    }
}

void Integration::finishFlowTurn(std::string error) {
    const auto runId = std::exchange(flowRunId, {});
    std::optional<bool> verdict;
    if (error.empty()) {
        const auto result = nlohmann::json::parse(flowText, nullptr, false);
        if (result.contains("success") && result.at("success").is_boolean() && result.contains("output") &&
                result.at("output").is_string() && result.at("output").get_ref<const std::string&>().find_first_not_of(" \t\r\n") != std::string::npos) {
            verdict = result.at("success").get<bool>();
            error = result.at("output").get<std::string>();
        } else error = "The agent did not return a boolean success and a non-empty output.";
    }
    flowText.clear();
    try {
        registry.flows().finish(runId, verdict, error);
        if (!closing) dispatchFlows(flowWorkspace);
        registry.publishFlows();
    } catch (const std::exception& failure) {
        std::cerr << "[sosd] Could not record flow result: " << failure.what() << '\n';
    }
}
