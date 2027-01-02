#include "integration.hpp"
#include <string_view>

namespace {
std::string_view fieldName(const nlohmann::json& input, const char* name, const char* legacy) {
    if (!input.contains(legacy)) return name;
    if (input.contains(name) && input.at(name) != input.at(legacy))
        throw std::invalid_argument("Conflicting Crewmate fields");
    return legacy;
}
}

void from_json(const nlohmann::json& json, IntegrationRequest& request) {
    json.at("type").get_to(request.type);
    request.requestId = json.value("requestId", "");
    constexpr std::string_view LEGACY_PREFIX = "navigator.";
    request.legacyCrewmateProtocol = request.type.starts_with(LEGACY_PREFIX);
    if (request.legacyCrewmateProtocol) request.type.replace(0, LEGACY_PREFIX.size(), "crewmate.");
    if (request.type.starts_with("crewmate.")) {
        request.crewmateCommand = json;
        auto& command = request.crewmateCommand;
        command["type"] = request.type;
        const auto normalize = [&](const char* name, const char* legacy) {
            if (fieldName(command, name, legacy) == legacy) {
                command[name] = std::move(command.at(legacy));
                command.erase(legacy);
            }
        };
        normalize("crewmateId", "navigatorId");
        normalize("cocrewmateIds", "conavigatorIds");
        if (request.type == "crewmate.listen" && command.contains("listener")) {
            auto& listener = command.at("listener");
            if (listener.contains("kind") && listener.at("kind") == "voyage") listener["kind"] = "dive";
        }
    } else if (request.type == "flow.list") {
        if (json.contains("flowPush")) request.flowPush = FlowPush::parse(json.at("flowPush"));
        if (json.contains("flowPushReference")) request.flowPushReference = FlowPush::parseReference(json.at("flowPushReference"));
    } else if (request.type == "flow.retention" || request.type == "flow.purge") {
        // Reject malformed settings and missing confirmation in the request
        // handler, not by disconnecting a peer in the transport read loop.
        const bool saving = request.type == "flow.retention";
        const auto choice = json.find(saving ? "automatic" : "confirmed");
        if (json.contains("amount") && json.at("amount").is_number_integer() && json.contains("unit") &&
                json.at("unit").is_string() && choice != json.end() && choice->is_boolean() && (saving || *choice == true))
            request.flowRetention = FlowRetention{json.at("amount").get<std::int64_t>(), json.at("unit").get<std::string>(),
                saving && choice->get<bool>()};
    } else if (request.type == "flow.save") {
        request.flowDefinition = json.at("flow");
    } else if (request.type == "flow.read" || request.type == "flow.delete") {
        json.at("runId").get_to(request.flowRunId);
        if (request.type == "flow.read") request.flowReadStatus = json.value("status", "");
    } else if (request.type == "flow.import") {
        if (json.contains("blueprint") && json.at("blueprint").is_string()) json.at("blueprint").get_to(request.text);
    } else if (request.type == "flow.remove" || request.type == "flow.export") {
        if (json.contains("flowId") && json.at("flowId").is_string()) json.at("flowId").get_to(request.flowId);
    } else if (request.type == "flow.decide") {
        json.at("runId").get_to(request.flowRunId);
        json.at("sessionId").get_to(request.sessionId);
        json.at("approved").get_to(request.flowApproved);
        request.text = json.value("text", "");
        request.inboxDecision = json.value("inbox", false);
    } else if (request.type == "flow.resume" || request.type == "flow.chat") {
        // Use the ordinary send path (including cancellation and cooldown), but
        // never accept client overrides for a flow's workspace, model or mode.
        json.at("runId").get_to(request.flowRunId);
        json.at("sessionId").get_to(request.sessionId);
        json.at("text").get_to(request.text);
        if (request.flowRunId.empty()) throw std::invalid_argument("Missing flow job ID");
        request.validationChat = request.type == "flow.chat";
        if (!request.validationChat) request.switchActivation = json.value("switchActivation", "");
        request.type = "message.send";
        request.model.clear();
        request.interpretCommands = false;
    } else if (request.type == "flow.trigger") {
        json.at("flowId").get_to(request.flowId);
        json.at("agentId").get_to(request.flowAgentId);
        json.at("runIds").get_to(request.flowRunIds);
    } else if (request.type == "flow.submit") {
        json.at("flowId").get_to(request.flowId);
        json.at("request").get_to(request.text);
    } else if (request.type == "changes.explain") {
        request.sessionId = json.value("sessionId", "");
        request.explanationTurn = json.value("turnId", "");
    } else if (request.type == "walkthrough") {
        request.walkthrough = {json.at("action").get<std::string>(), json.value("scope", ""), json.value("base", ""),
            json.value("id", std::int64_t{}), json.value("version", std::int64_t{}), json.value("query", ""),
            json.value("offset", std::int64_t{}), json.value("confirmation", ""), json.value("end", ""), json.value("after", "")};
    } else if (request.type == "desktop.image" || request.type == "desktop.view") {
        json.at("sessionId").get_to(request.sessionId);
        if (request.type == "desktop.image") json.at("id").get_to(request.desktopImage);
        else {
            json.at("action").get_to(request.desktopAction);
            request.desktopId = json.value("desktopId", "");
            request.afterFrame = json.value("afterFrame", "");
            request.anchor = json.value("anchor", "");
            request.groupId = json.value("groupId", "");
            if (json.contains("tool") || json.contains("arguments") ||
                ((json.contains("anchor") || json.contains("groupId")) && (request.anchor.empty() || request.groupId.empty())))
                request.desktopAction.clear();
        }
    } else if (request.type == "workspace.file") {
        json.at("sessionId").get_to(request.sessionId);
        json.at("path").get_to(request.repositoryPath);
        if (request.repositoryPath.size() > 4096 || !json.at("offset").is_number_unsigned())
            throw std::invalid_argument("Invalid workspace file request");
        json.at("offset").get_to(request.fileOffset);
    } else if (request.type == "worktree.sizes") {
        request.worktreeCleanup = json.value("cleanup", "");
        request.progressiveSizes = json.value("progressive", false);
        request.sizeScan = json.value("scan", "");
    } else if (request.type == "worktree.list" || request.type == "workspace.info") {
    } else if (request.type == "workspace.browse" || request.type == "workspace.mkdir" || request.type == "workspace.switch") {
        request.worktreePath = json.value("path", "");
        request.worktreeName = json.value("name", "");
        if (request.type == "workspace.switch") request.setWorkspaceDefault = json.value("set_as_default", false);
    } else if (request.type == "worktree.preview" || request.type == "worktree.remove") {
        request.worktreeCleanup = json.value("cleanup", "");
        json.at("paths").get_to(request.worktreePaths);
        request.confirmation = json.value("confirmation", "");
        request.acceptLoss = json.value("acceptLoss", false);
        request.deleteSessions = json.value("deleteSessions", false);
    } else if (request.type == "worktree.create") {
        json.at("name").get_to(request.worktreeName);
    } else if (request.type == "worktree.switch" || request.type == "worktree.delete") {
        json.at("path").get_to(request.worktreePath);
    } else if (request.type == "mcp.cancel") {
        // Cancellation is applied immediately by the socket reader.
    } else if (request.type.starts_with("mcp.")) {
        request.mcpRequest = json.get<mcp::ManagementRequest>();
        if (json.contains("crewmateId")) {
            json.at("crewmateId").get_to(request.crewmateId);
            if (request.type != "mcp.list" || request.crewmateId.empty())
                throw std::invalid_argument("Invalid Crewmate MCP listing");
        }
    } else if (request.type.starts_with("auth.") || request.type.starts_with("provider.") || request.type.starts_with("model.")) {
        request.providerRequest = json.get<ProviderRequest>();
    } else if (request.type == "btw.send" || request.type == "btw.list" || request.type == "btw.history") {
        json.at("sessionId").get_to(request.sessionId);
        request.branchId = json.value("branchId", "");
        request.objectiveId = json.value("objectiveId", "");
        if (request.type == "btw.send") json.at("text").get_to(request.text);
    } else if (request.type == "message.image") {
        if (json.contains("sessionId") && json.at("sessionId").is_string()) json.at("sessionId").get_to(request.sessionId);
        if (json.contains("messageId") && json.at("messageId").is_string()) json.at("messageId").get_to(request.messageId);
        if (json.contains("id") && json.at("id").is_string()) json.at("id").get_to(request.imageId);
    } else if (request.type == "message.watch") {
        // Reject malformed watch requests without logging credential-bearing input.
        if (json.contains("sessionId") && json.at("sessionId").is_string()) json.at("sessionId").get_to(request.sessionId);
        if (json.contains("replyWatchId") && json.at("replyWatchId").is_string()) json.at("replyWatchId").get_to(request.replyWatchId);
        if (json.contains("replyPush")) request.replyPush = ReplyPush::parse(json.at("replyPush"));
    } else if (request.type == "message.retract" || request.type == "message.unqueue") {
        request.sessionId = json.value("sessionId", "");
        request.afterRequestId = json.value("afterRequestId", "");
        if (request.type == "message.unqueue") json.at("previousQueueId").get_to(request.previousQueueId);
    } else if (request.type == "message.send" || request.type == "message.queue" || request.type == "dive.decide") {
        if (request.type != "message.queue" && json.contains("expectedSessionId")) {
            const auto& expected = json.at("expectedSessionId");
            // A malformed guard must fail the send, never silently act as an unguarded draft.
            request.expectedSessionId = expected.is_string() ? expected.get<std::string>() : std::string{};
        }
        const auto id = fieldName(json, "crewmateId", "navigatorId");
        const auto direct = fieldName(json, "crewmateSession", "navigatorSession");
        if (json.contains(id) || json.contains(direct)) {
            if (request.type != "message.send" || !json.contains(id) || !json.at(id).is_string() ||
                    json.at(id).get_ref<const std::string&>().empty())
                throw std::invalid_argument("Invalid Crewmate selection");
            json.at(id).get_to(request.crewmateId);
            request.crewmateSession = json.value(direct, false);
        }
        request.retractable = request.type == "message.send" && json.value("retractable", false);
        if (request.type == "message.queue") {
            request.sessionId = json.value("sessionId", "");
            request.afterRequestId = json.value("afterRequestId", "");
            request.previousQueueId = json.value("previousQueueId", "");
            request.interpretCommands = json.value("interpretCommands", true);
        }
        if (request.type == "dive.decide") {
            json.at("sessionId").get_to(request.sessionId);
            json.at("validationId").get_to(request.validationId);
            json.at("verdict").get_to(request.diveDecision);
            if (request.sessionId.empty() || request.validationId.empty() ||
                    (request.diveDecision != "accepted" && request.diveDecision != "refused") ||
                    json.contains("images") || json.contains("attachments") || json.contains("skill") || json.contains("skills") ||
                    json.value("sane_request", false) || json.value("implementation_request", false))
                throw std::invalid_argument("Invalid dive decision");
            // Same sender, cooldown, preparation and acknowledgement as a direct message.
            // A decision is never queued, retractable or interpreted as a command.
            request.type = "message.send";
            request.interpretCommands = false;
            request.text = json.value("text", "");
        } else json.at("text").get_to(request.text);
        request.saneRequest = json.value("sane_request", false);
        request.implementationRequest = json.value("implementation_request", false);
        if (!request.saneRequest && !request.implementationRequest && json.contains("replyPush"))
            request.replyPush = ReplyPush::parse(json.at("replyPush"));
        if (request.implementationRequest && (request.saneRequest || request.text != "Implementation plan request" ||
            json.contains("images") || json.contains("skill") || json.contains("skills")))
            throw std::invalid_argument("Invalid implementation plan request");
        if (request.saneRequest && (request.text != "Sane Implementation request" || json.contains("images") || json.contains("skill") || json.contains("skills")))
            throw std::invalid_argument("Invalid Sane Implementation request");
        if (json.contains("skill") && json.contains("skills"))
            throw std::invalid_argument("Use either skill or skills, not both");
        if (json.contains("skill")) request.skills = {json.at("skill").get<SkillInvocation>()};
        if (json.contains("skills")) {
            request.skills = json.at("skills").get<std::vector<SkillInvocation>>();
            if (request.skills.empty() || request.skills.size() > MAX_STACKED_SKILLS)
                throw std::invalid_argument("Expected between 1 and 6 stacked skills");
        }
        request.images = json.value("images", std::vector<Image>{});
        validateImages(request.images);
        request.workspace = json.value("workspace", "");
        request.model = json.value("model", "");
        if (json.contains("reasoning")) request.reasoning = json.at("reasoning").get<std::string>();
        if (json.contains("mode")) request.messageMode = parseExecutionMode(json.at("mode").get<std::string>());
        if (request.saneRequest || request.implementationRequest) {
            if (request.messageMode && *request.messageMode != ExecutionMode::SANE)
                throw std::invalid_argument("Planning requests require Sane mode");
            request.messageMode = ExecutionMode::SANE;
        }
    } else if (request.type == "memory.set") {
        json.at("memoryMode").get_to(request.memoryMode);
    } else if (request.type == "memory.list") {
        json.at("scope").get_to(request.memory.scope);
    } else if (request.type == "memory.read" || request.type == "memory.delete" || request.type == "memory.update") {
        json.at("id").get_to(request.memory.id);
        if (request.type == "memory.update") {
            json.at("title").get_to(request.memory.title);
            json.at("description").get_to(request.memory.description);
            json.at("content").get_to(request.memory.content);
        }
    } else if (request.type == "reasoning.list") {
        if (json.contains("provider") || json.contains("model")) {
            json.at("provider").get_to(request.reasoningProvider);
            validateProviderId(request.reasoningProvider);
            json.at("model").get_to(request.model);
            validateModelId(request.model);
        }
    } else if (request.type == "reasoning.set") {
        request.reasoningProvider = json.value("provider", "");
        request.model = json.value("model", "");
        request.reasoning = json.value("reasoning", "");
    } else if (request.type == "message.check") {
        request.hasImages = json.value("has_images", false);
    } else if (request.type == "bash_prompt.reply" || request.type == "bash_prompt.reject") {
        json.at("questionId").get_to(request.questionId);
        if (request.type == "bash_prompt.reply") {
            const auto& values = json.at("values");
            if (!values.is_object() || values.size() > 8) throw std::invalid_argument("Invalid Bash prompt reply");
            request.bashPromptValues = values.get<BashPromptValues>();
        }
    } else if (request.type == "question.reply" || request.type == "question.reject") {
        json.at("questionId").get_to(request.questionId);
        if (request.type == "question.reply") {
            const auto& choice = json.at("choice");
            if (!choice.is_number_unsigned() && (!choice.is_number_integer() || choice.get<std::int64_t>() < 0))
                throw std::invalid_argument("Question choice must be a non-negative integer");
            request.questionChoice = choice.get<std::size_t>();
        }
    } else if (request.type == "implementation.open" || request.type == "implementation.view" || request.type == "implementation.close") {
        json.at("sessionId").get_to(request.sessionId);
        request.branchId = json.value("branchId", "");
        request.objectiveId = json.value("objectiveId", "");
    } else if (request.type == "implementation.start" || request.type == "implementation.auto_plan" || request.type == "implementation.resume" || request.type == "implementation.state" ||
        request.type == "implementation.validate" || request.type == "implementation.unvalidate" || request.type == "implementation.review" ||
        request.type == "implementation.review.cancel" || request.type == "implementation.rework" ||
        request.type == "implementation.rework.reject" || request.type == "implementation.history" || request.type == "implementation.directory" ||
        request.type == "implementation.revision.open" || request.type == "implementation.revision.review" ||
        request.type == "implementation.version" || request.type == "implementation.diff") {
        json.at("sessionId").get_to(request.sessionId);
        if (request.type == "implementation.version" || request.type == "implementation.diff") {
            if (!json.at("revision").is_number_integer() || json.at("revision") < 0)
                throw std::invalid_argument("Invalid historical revision");
        }
        if (request.type == "implementation.diff") {
            for (const auto key : {"step", "substep", "generation", "boundary"})
                if (!json.at(key).is_number_integer() || json.at(key) < 0)
                    throw std::invalid_argument("Invalid historical diff selection");
            request.stepIndex = json.at("step"); request.substepIndex = json.at("substep");
            request.detailGeneration = json.at("generation"); request.detailBoundary = json.at("boundary");
            request.reviewPath = json.at("path").get<std::string>();
            if (request.reviewPath.size() > 4096) throw std::invalid_argument("Historical path is too long");
            request.chunkedDiff = json.value("chunked", false);
            if (json.contains("field")) {
                request.diffField = json.at("field").get<std::string>();
                if (!request.chunkedDiff || (request.diffField != "patch" && request.diffField != "before" && request.diffField != "after") ||
                    !json.at("offset").is_number_integer() || json.at("offset") < 0)
                    throw std::invalid_argument("Invalid historical diff fragment");
                request.diffOffset = json.at("offset").get<std::size_t>();
            }
        }
        if (request.type == "implementation.directory") {
            if (!json.at("step").is_number_integer() || json.at("step") < 0 || json.at("step") > 30)
                throw std::invalid_argument("Invalid repository step");
            request.stepIndex = json.at("step").get<std::size_t>();
            request.repositoryTree = json.at("tree").get<std::string>();
            request.repositoryPath = json.value("path", std::string{});
            if (request.repositoryPath.size() > 4096) throw std::invalid_argument("Repository path is too long");
        }
        if (request.type == "implementation.start" || request.type == "implementation.auto_plan")
            request.implementationPace = json.at("pace").get<std::string>();
        if (json.contains("revision")) {
            if (!json.at("revision").is_number_integer() || json.at("revision") < 0)
                throw std::invalid_argument("Invalid revision");
            request.revisionProvided = true;
            request.revision = json.at("revision").get<std::uint64_t>();
        }
        if (request.type == "implementation.rework" || request.type == "implementation.rework.reject" || request.type == "implementation.revision.open") {
            if (!json.at("revision").is_number_integer() || json.at("revision") < 0)
                throw std::invalid_argument("Invalid revision");
            request.revision = json.at("revision").get<std::uint64_t>();
        }
        if (request.type == "implementation.revision.review") {
            request.text = json.at("text").get<std::string>();
            if (request.text.empty() || request.text.size() > 100000) throw std::invalid_argument("Invalid revision discussion text");
        }
        if (request.type == "implementation.history") {
            request.historyAll = json.value("all", false);
            if (!request.historyAll) {
                if (!json.at("step").is_number_integer() || json.at("step") < 0 || json.at("step") > 30) throw std::invalid_argument("Invalid history selection");
                request.stepIndex = json.at("step").get<std::size_t>();
            }
        }
        if (request.type == "implementation.validate" || request.type == "implementation.unvalidate" || request.type == "implementation.review") {
            for (const auto key : {"step", "substep"})
                if (!json.at(key).is_number_integer() || json.at(key) < 0 || json.at(key) > 30)
                    throw std::invalid_argument("Invalid implementation selection");
            request.stepIndex = json.at("step"); request.substepIndex = json.at("substep");
        }
        if (request.type == "implementation.review") {
            json.at("text").get_to(request.text);
            request.reviewPath = json.value("path", "");
            if (json.contains("hunk")) {
                if (!json.at("hunk").is_number_integer() || json.at("hunk") < 0)
                    throw std::invalid_argument("Invalid review hunk");
                request.reviewHunk = json.at("hunk").get<std::size_t>();
            }
            request.branchId = json.value("branchId", "");
            if (json.contains("skills")) {
                request.skills = json.at("skills").get<std::vector<SkillInvocation>>();
                if (request.skills.empty() || request.skills.size() > MAX_STACKED_SKILLS)
                    throw std::invalid_argument("Expected between 1 and 6 stacked skills");
            }
        }
    } else if (request.type == "session.list") {
        request.watchSessions = json.value("watch", false);
        request.knownCatalogVersion = json.value("catalogVersion", "");
    } else if (request.type == "session.rename") {
        json.at("sessionId").get_to(request.sessionId);
        json.at("title").get_to(request.text);
    } else if (request.type == "session.set_tags" || request.type == "session.add_tags") {
        json.at("sessionId").get_to(request.sessionId);
        json.at("tags").get_to(request.tags);
    } else if (request.type == "session.set_pinned") {
        json.at("sessionId").get_to(request.sessionId);
        json.at("pinned").get_to(request.pinned);
        request.pinIfUnset = json.value("ifUnset", false);
    } else if (request.type == "session.attach" || request.type == "session.preview" || request.type == "session.delete") {
        json.at("sessionId").get_to(request.sessionId);
        if (request.type == "session.attach" && json.contains("steeringToken") && json.at("steeringToken").is_string())
            json.at("steeringToken").get_to(request.steeringToken);
        if (request.type == "session.delete") request.stopRunning = json.value("stopRunning", false);
    } else if (request.type == "session.fork" || request.type == "session.undo") {
        request.anchor = json.value("anchor", "");
        if (request.type == "session.fork" || json.contains("anchor")) {
            json.at("sessionId").get_to(request.sessionId);
            if (request.anchor.empty() || request.sessionId.empty()) throw std::invalid_argument("Expected a session and user message anchor");
        }
    } else if (request.type == "session.history" || request.type == "session.activities" || request.type == "session.activity_detail" || request.type == "session.subsession") {
        json.at("sessionId").get_to(request.sessionId);
        request.direction = json.value("direction", "latest");
        request.anchor = json.value("anchor", "");
        request.clean = json.value("clean", false);
        if (request.type != "session.history") json.at("groupId").get_to(request.groupId);
        if (request.type == "session.subsession" && json.contains("offset")) {
            if (!json.at("offset").is_number_unsigned() || json.at("offset") > INT64_MAX)
                throw std::invalid_argument("Invalid subsession offset");
            json.at("offset").get_to(request.subsessionOffset);
        }
        if (request.type == "session.activity_detail") {
            const auto& index = json.at("activityIndex");
            if (!index.is_number_integer() || (!index.is_number_unsigned() && index.get<std::int64_t>() < 0))
                throw std::invalid_argument("Activity index must be a non-negative integer");
            request.activityIndex = index.get<std::size_t>();
        }
    } else if (request.type == "integration.pong") {
        json.at("pingId").get_to(request.pingId);
    } else if (request.type == "session.new") {
        request.workspace = json.value("workspace", "");
        request.ephemeral = json.value("ephemeral", false);
    } else if (request.type == "integration.configure" || request.type == "mode.set") {
        if (request.type == "mode.set" || json.contains("mode"))
            request.mode = parseExecutionMode(json.at("mode").get<std::string>());
        if (request.type == "integration.configure") {
            request.implementationSummaries = json.value("implementationSummaries", false);
            request.integrationKind = json.value("kind", "unknown");
            if (request.integrationKind.empty() || request.integrationKind.size() > 32 ||
                request.integrationKind.find_first_not_of("abcdefghijklmnopqrstuvwxyz0123456789-_") != std::string::npos)
                throw std::invalid_argument("Invalid integration kind");
            json.at("workspace").get_to(request.workspace);
            request.terminalSessionId = json.value("terminalSessionId", "");
            if (request.terminalSessionId.size() > 256)
                throw std::invalid_argument("Terminal session identity is too long");
        }
    } else if (request.type == "subsessions.configure") {
        if (json.contains("enabled")) request.subsessionsEnabled = json.at("enabled").get<bool>();
        if (json.contains("max_depth")) {
            const auto& depth = json.at("max_depth");
            if (!depth.is_number_integer() || depth < 1)
                throw std::invalid_argument("Maximum subsession depth must be a positive integer");
            request.maxSubsessionDepth = depth.get<std::uint64_t>();
        }
        if (!request.subsessionsEnabled && !request.maxSubsessionDepth)
            throw std::invalid_argument("Expected enabled or max_depth");
    } else if (request.type == "permissions.select") {
        request.permissionMode = parsePermissionMode(json.at("mode").get<std::string>());
        request.permissionKey = json.value("key", "");
        if (json.contains("model_config")) {
            if (json.value("check_version", nlohmann::json{}) != 1)
                throw std::invalid_argument("AI Check configuration requires check_version 1");
            request.permissionModel = json.at("model_config").get<PermissionVerifierConfig>();
        } else if (json.contains("check_version") && json.at("check_version") != 1) {
            throw std::invalid_argument("Unsupported AI Check configuration version");
        }
        if (json.contains("confidence")) {
            const auto& value = json.at("confidence");
            if (!value.is_number_integer() || value < 0 || value > 100)
                throw std::invalid_argument("Confidence must be an integer between 0 and 100");
            request.permissionConfidence = value.get<int>();
        }
    } else if (request.type == "permissions.get") {
        // No credentials are returned by this request.
    } else if (request.type == "permission.manual") {
        json.at("sessionId").get_to(request.sessionId);
        json.at("refusedMessageId").get_to(request.refusedMessageId);
        json.at("approved").get_to(request.manuallyApproved);
    } else if (request.type == "permission.reply") {
        json.at("permissionId").get_to(request.permissionId);
        request.decision = parsePermissionDecision(json.at("decision").get<std::string>());
    } else if (request.type != "session.unwatch" && request.type != "session.new" && request.type != "session.compact" && request.type != "session.recap" &&
                request.type != "session.redo" &&
               request.type != "execution.cancel" && request.type != "reasoning.next" &&
               request.type != "integration.close") {
        throw std::invalid_argument("Unknown request type: " + request.type);
    }
}
