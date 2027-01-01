#include "integration.hpp"
#include "../flows/flow_store.hpp"
#include "../crewmates/crewmate_store.hpp"
#include <asio/co_spawn.hpp>
#include <asio/post.hpp>
#include <asio/use_awaitable.hpp>
#include <iostream>
#include <set>

namespace {
// Match the editors' single-stage graph format. Only the store may assign the flow ID.
nlohmann::json newFlowDefinition(const Agent::FlowCreation& creation) {
    using nlohmann::json;
    auto nodes = json::array();
    for (const auto& input : creation.inputs) {
        if (input.size() != 2) throw std::invalid_argument("Flow inputs take only id and name");
        nodes.push_back({{"id", input.at("id")}, {"name", input.at("name")}, {"input", true},
            {"icon", "list-checks"}, {"color", "mist"}, {"mode", "slop"}, {"instructions", ""},
            {"criterion", ""}, {"onSuccess", ""}, {"onFailure", ""}, {"notify", false},
            {"notifySuccess", false}, {"notifyFailure", false}, {"scope", "flow"}, {"policy", "any"},
            {"minimum", 1}, {"rules", json::array()}});
    }
    for (const auto& agent : creation.agents) {
        const auto& sources = agent.at("rules");
        if (!sources.is_array() || sources.empty()) throw std::invalid_argument("Each agent needs at least one source");
        auto rules = json::array();
        for (const auto& source : sources) {
            const bool condition = source.at("event") == "condition";
            if (source.size() != (condition ? 3 : 2)) throw std::invalid_argument("Unexpected flow rule fields");
            rules.push_back({{"agentId", source.at("agentId")}, {"event", source.at("event")},
                {"count", 1}, {"match", ""}, {"required", false}});
            if (condition) rules.back()["conditionId"] = source.at("conditionId");
        }
        const auto policy = agent.value("policy", "any");
        if (policy != "any" && policy != "all") throw std::invalid_argument("Expected any or all for the verdict policy");
        const bool router = agent.value("switchNode", false);
        const bool validation = agent.value("humanValidation", false);
        const bool check = agent.value("crewmateCheck", false);
        const bool role = !router && !validation && !check;
        nodes.push_back({{"id", agent.at("id")}, {"name", agent.at("name")},
            {"mode", role ? agent.at("mode") : json(router ? "sane" : "slop")},
            {"icon", router ? "diamond" : check ? "compass" : validation ? "user-round-check" : "bot"}, {"color", check ? "cyan" : "mist"},
            {"instructions", role || check ? agent.at("instructions") : json("")}, {"criterion", role ? agent.at("criterion") : json("")},
            {"onSuccess", role ? agent.at("onSuccess") : json("")}, {"onFailure", role ? agent.at("onFailure") : json("")},
            {"notifyRunning", agent.value("notifyRunning", false)}, {"inboxRunning", agent.value("inboxRunning", false)},
            {"inboxSuccess", agent.value("inboxSuccess", false)}, {"inboxFailure", agent.value("inboxFailure", role)},
            {"notify", agent.value("notify", false)}, {"notifySuccess", agent.value("notifySuccess", false)},
            {"notifyFailure", agent.value("notifyFailure", role)}, {"scope", "flow"}, {"policy", policy},
            {"minimum", 1}, {"rules", std::move(rules)}});
        if (router) nodes.back().update({{"switchNode", true}, {"conditions", agent.at("conditions")}});
        if (validation) nodes.back().update({{"humanValidation", true}, {"notifyArrival", agent.value("notifyArrival", false)}});
        if (check) nodes.back()["crewmateCheck"] = true;
        if (agent.contains("selection")) nodes.back()["selection"] = agent.at("selection");
    }
    return {{"id", ""}, {"name", creation.name}, {"graph", true}, {"crewmateCheckSupport", true},
        {"stages", json::array({std::move(nodes)})}};
}
}

FlowStore& SessionRegistry::flows() {
    if (!flowStore) {
        auto store = std::make_shared<FlowStore>(directory, FlowStore::Clock{},
            [this](const std::string& id) { return !crewmates().isActive(id); });
        store->initializeRetention(*this);
        flowStore = std::move(store);
    }
    return *flowStore;
}

void SessionRegistry::startFlowTimers(asio::io_context& io, std::function<void()> dispatch) {
    expiryContext = &io;
    dispatchTriggeredJobs = std::move(dispatch);
    const auto restore = [this] {
        if (!dispatchTriggeredJobs) return;
        try {
            dispatchTriggeredJobs(); // Recover jobs committed just before shutdown, without replaying running jobs.
            scheduleFlowTimer();
        } catch (const std::exception& error) {
            std::cerr << "[sosd] Cannot restore flow timers: " << error.what() << '\n';
            if (flowStore) scheduleFlowTimer(true);
        }
    };
    // Let interrupted user turns reserve their original mailboxes before a pending flow can wake one.
    if (!recoveryEpoch().empty()) asio::post(io, restore);
    else restore();
}

void SessionRegistry::scheduleFlowTimer(bool retry) {
    if (!dispatchTriggeredJobs) return;
    // A failed commit leaves the batch due. Retry without spinning on its past deadline.
    auto when = std::chrono::system_clock::now() + std::chrono::seconds(5);
    if (!retry) {
        const auto deadline = flows().nextDeadline();
        if (!deadline) {
            flowTimer.reset();
            return;
        }
        when = std::chrono::system_clock::time_point(std::chrono::milliseconds(*deadline));
    }
    if (flowTimer && flowTimer->expiry() == when) return;
    flowTimer = std::make_shared<asio::system_timer>(*expiryContext, when);
    flowTimer->async_wait([this, pending = std::weak_ptr(flowTimer)](const asio::error_code& error) {
        // Even a wake already posted to the mailbox may have been superseded by a result.
        if (error || pending.expired()) return;
        flowTimer.reset();
        try {
            flows().expireTimers();
            dispatchTriggeredJobs();
            publishFlows(); // A leaf may have elapsed without satisfying the entire tree.
        } catch (const std::exception& failure) {
            std::cerr << "[sosd] Cannot process flow timer: " << failure.what() << '\n';
            scheduleFlowTimer(true);
        }
        notifyDrained();
    });
}

void SessionRegistry::publishFlows() {
    if (flowStore) scheduleFlowTimer();
    ++flowsVersion;
    for (const auto& [key, context] : executions) context->notifySessionsChanged(false);
}

asio::awaitable<void> Integration::decideFlow(const IntegrationRequest& request, const std::string& workspace) {
    auto& store = registry.flows();
    registry.requireWorkspaceAvailable(workspace);
    store.requireWaitingValidation(workspace, request.flowRunId, request.sessionId);

    // An Inbox decision borrows the target, never the viewer's permissions or mailbox.
    // Use the live journal if another viewer owns it. A cold attachment lasts only
    // through the commit and does not send history or switch the requesting peer.
    std::shared_ptr<SessionRegistry::Attachment> lease;
    auto target = session;
    if (target && target->getInfo().id == request.sessionId) {
        requireIdleSession();
    } else if (!request.inboxDecision) {
        throw std::logic_error("Open the validation session before deciding");
    } else if (auto owner = registry.sessionExecution(request.sessionId, this)) {
        if (owner->dispatching || owner->replacingView || !owner->workingSessionFamily().empty())
            throw std::logic_error("Validation session is busy. Try again shortly.");
        owner->requireIdleSession();
        target = owner->session;
    } else {
        target = co_await registry.loadAsync(request.sessionId, std::nullopt, {}, workspace);
        if (!peer || closing || peer->launchWorkspace != workspace)
            throw std::logic_error("Validation workspace changed");
        lease = registry.claimAttachment(request.sessionId, {}, peer->kind);
    }
    if (!target || target->getInfo().id != request.sessionId || target->isExecuting() ||
            !target->getInfo().activeImplementationId.empty())
        throw std::logic_error("Open the validation session before deciding");
    registry.requireWorkspaceAvailable(workspace);
    registry.requireWorkspaceAvailable(target->getInfo().executionDirectory());
    store.decide(workspace, request.flowRunId, request.sessionId, request.flowApproved,
        target->validationDiscussion(), request.text);
}

asio::awaitable<nlohmann::json> Integration::handleFlow(const IntegrationRequest& request) {
    // Attaching another session must never change where a flow can start work.
    if (!peer || peer->launchWorkspace.empty()) throw std::logic_error("Configure a workspace before using flows");
    const auto workspace = peer->launchWorkspace.string();
    auto& store = registry.flows();
    // An attached conversation can have a different mode from fresh job sessions.
    const auto defaultMemory = providers ? providers->defaultMemoryMode() : MemoryMode::OFF;
    std::string flowId = request.flowId;
    std::string blueprint;
    std::string pushRunId;
    std::optional<std::size_t> deleted;
    if (request.type == "flow.retention") {
        if (!request.flowRetention) throw std::invalid_argument("Specify an age and automatic deletion setting");
        store.saveRetention(*request.flowRetention);
    } else if (request.type == "flow.purge") {
        if (!request.flowRetention) throw std::invalid_argument("Specify an age and confirm permanent deletion");
        try { deleted = store.purge(registry, *request.flowRetention); }
        catch (...) { registry.publishFlows(); throw; }
    } else if (request.type == "flow.save") {
        registry.requireWorkspaceAvailable(workspace);
        flowId = store.save(workspace, request.flowDefinition);
        dispatchJobs(store.readyTriggeredJobs(workspace, flowId));
    } else if (request.type == "flow.export") {
        blueprint = store.exportBlueprint(workspace, flowId);
    } else if (request.type == "flow.import") {
        registry.requireWorkspaceAvailable(workspace);
        flowId = store.importBlueprint(workspace, request.text);
    } else if (request.type == "flow.read") {
        store.read(workspace, request.flowRunId, request.flowReadStatus);
    } else if (request.type == "flow.decide") {
        co_await decideFlow(request, workspace);
        dispatchFlows(workspace);
    } else if (request.type == "flow.delete") {
        store.deleteRun(workspace, request.flowRunId);
    } else if (request.type == "flow.remove") {
        if (flowId.empty()) throw std::invalid_argument("Missing flow ID");
        registry.requireWorkspaceAvailable(workspace);
        store.deleteFlow(workspace, flowId);
    } else if (request.type == "flow.submit") {
        submitFlowTask(workspace, {flowId, {}, request.text}, providerConnection.selection());
    } else if (request.type == "flow.trigger") {
        registry.requireWorkspaceAvailable(workspace);
        store.trigger(workspace, flowId, request.flowAgentId, request.flowRunIds, [&](const std::string& provider) {
            if (providers) providers->requireAuth(provider);
        });
        dispatchFlows(workspace);
    } else if (request.type == "flow.list") {
        if (peer->isRemote()) {
            if (request.flowPush) registry.flowPushes.subscribe(workspace, *request.flowPush);
            if (!request.flowPushReference.empty()) pushRunId = registry.flowPushes.resolve(workspace, request.flowPushReference);
        }
    } else {
        throw std::invalid_argument("Unknown flow request");
    }
    if (request.type != "flow.list" && request.type != "flow.submit" && request.type != "flow.export") registry.publishFlows();
    nlohmann::json result = {{"type", "flow.state"}, {"requestId", request.requestId}, {"flowId", flowId},
        {"flowRevision", registry.flowRevision()}, {"state", store.list(workspace)}};
    result["state"]["defaultMemoryMode"] = memoryModeName(defaultMemory);
    // Flow requests have no dialect. Keep the compatibility alias off model-facing catalogs.
    for (auto& flow : result.at("state").at("flows"))
        if (flow.contains("crewmateId")) flow["navigatorId"] = flow.at("crewmateId");
    if (deleted) result["deleted"] = *deleted;
    if (!blueprint.empty()) result["blueprint"] = std::move(blueprint);
    if (!pushRunId.empty()) {
        for (const auto& run : result.at("state").at("runs")) {
            if (run.at("id") == pushRunId && run.at("sessionId") != "") {
                result["flowPushRunId"] = pushRunId;
                break;
            }
        }
    }
    co_return result;
}

FlowSubmission Integration::submitFlowTask(const std::string& workspace, const Agent::FlowTask& task,
        const ProviderSelection& selection, const std::string& diveId) {
    registry.requireWorkspaceAvailable(workspace);
    if (providers) providers->requireAuth(selection.provider);
    auto receipt = registry.flows().submitWithReceipt(workspace, task.flowId, task.request, selection, task.inputId, diveId);
    dispatchFlows(workspace);
    registry.publishFlows();
    return receipt;
}

Agent::FlowHandler Integration::flowHandler(const IntegrationRequest& request, const std::string& crewmateId) {
    // Neither the current viewer nor a workspace switch may retarget an accepted turn.
    const auto sender = request.remoteSource.lock();
    const auto launch = request.queuedLaunchWorkspace.empty() && sender ? sender->launchWorkspace : request.queuedLaunchWorkspace;
    if (launch.empty()) return {};
    return [executor = io.get_executor(), owner = weak_from_this(), workspace = launch.string(), crewmateId,
            selection = providerConnection.selection()]
        (Agent::FlowAction operation, const std::function<void()>& check) {
        // The worker waits for the daemon's decision, including any committed ID on cancellation.
        std::packaged_task<nlohmann::json()> action([owner, workspace, crewmateId, selection, operation = std::move(operation), check]() -> nlohmann::json {
            auto self = owner.lock();
            if (!self || self->closing) throw core::Cancelled();
            if (check) check();
            auto& registry = self->registry;
            auto& store = registry.flows();
            // Scope every model operation, including direct IDs that bypass discovery. Human editors
            // manage the whole workspace separately through the flow protocol.
            if (std::holds_alternative<std::monostate>(operation)) {
                auto result = store.catalog(workspace);
                auto& flows = result.at("flows").get_ref<nlohmann::json::array_t&>();
                std::erase_if(flows, [&](const auto& flow) {
                    return flow.contains("crewmateId") && flow.at("crewmateId") != crewmateId;
                });
                if (!crewmateId.empty()) for (auto& flow : flows)
                    flow["scope"] = flow.erase("crewmateId") ? "crewmate" : "user";
                return result;
            }
            std::visit([&](const auto& action) {
                if constexpr (requires { action.flowId; }) {
                    const auto id = store.crewmateId(workspace, action.flowId);
                    if (!id.empty() && id != crewmateId) throw std::invalid_argument("Unknown flow");
                }
            }, operation);
            if (const auto* query = std::get_if<Agent::FlowDefinition>(&operation)) {
                auto result = store.definition(workspace, query->flowId);
                result["workspace"] = workspace;
                return result;
            }
            if (const auto* query = std::get_if<Agent::FlowJobs>(&operation))
                return store.jobs(workspace, query->flowId, query->taskId, query->offset, query->limit);
            if (const auto* query = std::get_if<Agent::FlowJob>(&operation))
                return store.job(workspace, query->flowId, query->runId, query->taskId);

            // These operations have already committed. A Logbook failure must not
            // turn a successful submission into a retry or disclose its request.
            const auto logFlow = [&](const char* action, const std::string& flowId, const std::string& taskId = {}) {
                if (crewmateId.empty()) return;
                try {
                    auto& crewmates = registry.crewmates();
                    const auto& id = self->navigationParent.empty() ? self->session->getInfo().id : self->navigationParent;
                    const bool direct = crewmates.kind(id) == "session";
                    crewmates.log(workspace, crewmateId, {{"source", direct ? "Session" : "Dive"}, {"action", action},
                        {"text", taskId.empty() ? flowId : flowId + " (task " + taskId + ")"},
                        {direct ? "sessionId" : "diveId", id}, {"parentId", crewmates.lastEvent(id)}});
                    registry.publishSessionActivity(true);
                } catch (const std::exception& error) {
                    std::cerr << "[sosd] Could not log Crewmate flow action: " << error.what() << '\n';
                }
            };
            if (const auto* task = std::get_if<Agent::FlowTask>(&operation)) {
                // A Session, a linked personal flow and a completed dive have no return route.
                // Only the active human-led dive can bind work to its own conversation.
                std::string diveId;
                if (!crewmateId.empty() && store.crewmateId(workspace, task->flowId) == crewmateId) {
                    auto& crew = registry.crewmates();
                    const auto& id = self->session->getInfo().id;
                    if (!self->automaticDiveTurn && self->navigationParent.empty() && crew.kind(id) == "dive" &&
                            crew.owner(workspace, id) == crewmateId && !crew.diveCompleted(id)) diveId = id;
                }
                const auto receipt = self->submitFlowTask(workspace, *task, selection, diveId);
                logFlow("Submitted flow task", task->flowId, receipt.taskId);
                return {{"taskId", receipt.taskId}, {"flowId", task->flowId}, {"inputId", task->inputId},
                    {"taskNumber", receipt.taskNumber}, {"flowName", receipt.flowName}, {"inputName", receipt.inputName}};
            }
            registry.requireWorkspaceAvailable(workspace);
            const FlowStore::Journal journal = [&](FlowChange change, const auto& commit) {
                self->session->recordFlow(std::move(change), commit);
            };
            if (const auto* creation = std::get_if<Agent::FlowCreation>(&operation)) {
                if (creation->crewmateOwned && (crewmateId.empty() || self->automaticDiveTurn ||
                        self->session->getInfo().mode != ExecutionMode::SLOP))
                    throw std::logic_error("Crewmate flow creation requires a Slop dive");
                const auto id = store.save(workspace, newFlowDefinition(*creation), journal,
                    creation->crewmateOwned ? crewmateId : std::string{});
                logFlow("Created flow", id);
                registry.publishFlows();
                if (!crewmateId.empty()) return {{"flowId", id}, {"scope", creation->crewmateOwned ? "crewmate" : "user"}};
                return {{"flowId", id}};
            }
            if (const auto* edit = std::get_if<Agent::FlowEdit>(&operation)) {
                const auto& id = edit->flowId;
                store.edit(workspace, id, edit->etag, edit->patch, journal);
                logFlow("Updated flow", id);
                self->dispatchJobs(store.readyTriggeredJobs(workspace, id));
                registry.publishFlows();
                const auto saved = store.definition(workspace, id);
                return {{"flowId", id}, {"version", saved.at("flow").at("version")}, {"etag", saved.at("etag")}};
            }
            const auto& removal = std::get<Agent::FlowDelete>(operation);
            const auto& id = removal.flowId;
            // Permission may have waited for a human. Recheck both the approved definition
            // and every revision's live jobs on the store thread, without yielding.
            if (store.definition(workspace, id).at("etag").get<std::string>() != removal.etag)
                throw std::invalid_argument("Flow changed. Read its definition again before requesting deletion.");
            store.deleteFlow(workspace, id, journal);
            logFlow("Deleted flow", id);
            registry.publishFlows();
            return {{"flowId", id}, {"deleted", true}};
        });
        auto result = action.get_future();
        asio::post(executor, std::move(action));
        return result.get();
    };
}

TurnFiles::NavigateFlows Integration::flowNavigation() {
    if (!peer || peer->launchWorkspace.empty()) return {};
    return [executor = io.get_executor(), owner = weak_from_this(), workspace = peer->launchWorkspace.string()]
        (std::vector<FlowChange> changes, bool redo, bool resume) {
        // Navigation runs on a worker; only the daemon thread can compare and restore records.
        std::packaged_task<void()> action([owner, workspace, changes = std::move(changes), redo, resume] {
            const auto self = owner.lock();
            if (!self || self->closing) throw core::Cancelled();
            self->registry.requireWorkspaceAvailable(workspace);
            self->registry.flows().navigate(workspace, changes, redo, resume);
            self->registry.publishFlows();
        });
        auto result = action.get_future();
        asio::post(executor, std::move(action));
        result.get();
    };
}

void Integration::dispatchFlows(const std::string& workspace) {
    dispatchJobs(registry.flows().ready(workspace));
}

void Integration::dispatchTriggeredJobs() {
    dispatchJobs(registry.flows().readyTriggeredJobs());
}

void Integration::dispatchJobs(std::vector<FlowLaunch> jobs) {
    auto& store = registry.flows();
    std::set<std::pair<std::string, std::string>> released;
    const auto dispatch = [&](FlowLaunch& launch) {
        store.beforeLaunch(registry);
        const auto& workspace = launch.workspace;
        try {
            const auto title = launch.agentName + " · #" + std::to_string(launch.runNumber);
            if (launch.validationSource) {
                const auto validation = registry.createValidation(*launch.validationSource, title, launch.prompt);
                pushFlowEvent(workspace, launch.runId, store.start(launch.runId, validation->getInfo().id));
                store.noteActivity(validation->getInfo().id, validation->getInfo().updatedAt);
                return;
            }
            // Use the ordinary detached mailbox, journal and permission checks. Each agent
            // gets a fresh permission manager, even when it consumes the same result.
            auto target = std::make_shared<Integration>(io, std::unique_ptr<MessageChannel>{}, registry,
                titleGenerator, reasoningEffortsLoader, IntegrationHealthSettings{}, providers, summaryProvider, btwProvider, mcps,
                std::filesystem::path{}, notifyReply);
            target->switchConditions = std::move(launch.switchConditions);
            const bool evaluating = !target->switchConditions.is_null();
            target->permissions->configure(workspace, evaluating ? ExecutionMode::SANE : launch.mode, true);
            target->providerConnection.restoreSelection(launch.selection);
            target->flowSelectionSource = launch.selectionSource;
            IntegrationRequest request;
            request.workspace = workspace;
            auto info = target->makeSessionInfo(request);
            info.title = title;
            info.flowSwitch = evaluating;
            info.memoryMode = evaluating ? MemoryMode::OFF : launch.memoryMode.value_or(info.memoryMode);
            target->session = registry.create(std::move(info), launch.instructions);
            target->flowRunId = launch.runId;
            target->flowWorkspace = workspace;
            target->flowRequest = std::move(launch.request);
            target->flowPrompt = std::move(launch.prompt);
            pushFlowEvent(workspace, launch.runId, store.start(launch.runId, target->session->getInfo().id));
            store.noteActivity(target->session->getInfo().id, target->session->getInfo().updatedAt);
            registry.retainExecution(target);
            asio::co_spawn(io, target->run(), [target](std::exception_ptr error) {
                if (error && !target->flowRunId.empty()) target->finishFlowTurn("Agent session stopped unexpectedly");
                target->close();
            });
        } catch (const std::exception& error) {
            recordFlowResult(workspace, launch.runId, std::nullopt, error.what());
            released.emplace(workspace, launch.flowId);
        }
    };
    for (auto& job : jobs) dispatch(job);
    // Checked tasks serialize siblings. Even a launch failure can release the next
    // one. Drain after the original batch so we never launch its other jobs twice.
    while (!closing && !released.empty()) {
        const auto [workspace, flow] = *released.begin();
        released.erase(released.begin());
        for (auto& job : store.readyTriggeredJobs(workspace, flow)) dispatch(job);
    }
    dispatchDiveEvents();
}

asio::awaitable<void> Integration::launchFlowTurn() {
    // Finish binding the batch before an immediate preparation error can release a sibling.
    co_await asio::post(asio::use_awaitable);
    if (closing) {
        finishFlowTurn("Execution interrupted by daemon shutdown.", true);
        co_return;
    }
    IntegrationRequest request;
    request.type = "message.send";
    request.requestId = "flow_" + flowRunId;
    request.text = std::exchange(flowRequest, {});
    request.model.clear();
    request.queuedRoot = flowWorkspace;
    request.interpretCommands = false;
    try {
        const auto reply = co_await sendMessage(request);
        if (!session->isExecuting()) finishFlowTurn("Agent session did not start",
            reply.is_object() && reply.value("type", "") == "execution.cancelled");
    } catch (const std::exception& error) {
        finishFlowTurn(error.what(), consumePreparationCancellation());
    }
}

void Integration::recordFlowResult(const std::string& workspace, const std::string& runId, std::optional<bool> verdict,
                                   const std::string& output) {
    const auto resultWorkspace = verdict && session ? session->getInfo().executionDirectory().string() : std::string{};
    pushFlowEvent(workspace, runId, registry.flows().finish(runId, verdict, output, resultWorkspace));
}

void Integration::pushFlowEvent(const std::string& workspace, const std::string& runId, FlowDelivery channels) {
    if (!channels.push) return;
    for (auto& push : registry.flowPushes.take(workspace, channels.inbox ? std::string{} : runId)) notifyReply(std::move(push));
}

void Integration::finishFlowTurn(std::string error, bool cancelled) {
    const auto runId = std::exchange(flowRunId, {});
    auto result = std::exchange(flowResult, std::nullopt);
    const bool evaluating = session && session->getInfo().flowSwitch;
    try {
        if (evaluating && cancelled) {
            registry.flows().cancelSwitch(runId);
        } else if (!error.empty() || !result) {
            if (error.empty()) error = evaluating ? "The Switch did not return a complete evaluation." :
                "The agent did not return a boolean success and a non-empty output.";
            recordFlowResult(flowWorkspace, runId, std::nullopt, error);
        } else {
            if (evaluating) registry.flows().finishSwitch(runId, result->switchResults);
            else recordFlowResult(flowWorkspace, runId, result->success, result->output);
        }
        if (!closing) dispatchJobs(registry.flows().readyTriggeredJobs(flowWorkspace));
        registry.publishFlows();
    } catch (const std::exception& failure) {
        std::cerr << "[sosd] Could not record flow result: " << failure.what() << '\n';
    }
}
