#include "integration.hpp"
#include "../transport/await_future.hpp"

asio::awaitable<nlohmann::json> Integration::handleWalkthrough(const IntegrationRequest& request) {
    requireIdleSession();
    const auto workspace = currentWorkspace();
    if (workspace.empty() || !pendingWorkspace.empty() || (session && (!session->getInfo().discussionId.empty() ||
        workspace != executionPermissionRoot(request.remoteSource.lock()))))
        throw std::invalid_argument("Open a discussion at the repository root to use Walkthrough");
    const auto selection = providerConnection.selection();
    SessionInfo info;
    if (session) info = session->getInfo();
    info.workspace = workspace;
    info.model = selection.model;
    info.provider = selection.provider;
    info.reasoning = selection.reasoning;
    const auto cancel = summaryCancellation;
    SessionRegistry::CatalogRead reading(registry);
    auto job = std::async(std::launch::async, [sessions = registry.storageDirectory(), info, options = request.walkthrough,
            cancel, factory = summaryProvider, connections = providers] {
        return walkthrough::run(sessions, info.workspace, options, [&](const std::string& instructions, const std::string& input) {
            core::CancellationCheck check = [cancel] { return cancel && cancel->load(); };
            core::checkCancellation(check);
            auto provider = factory ? factory(info) : connections ? connections->create(info.provider) : nullptr;
            if (!provider) throw std::runtime_error("Connect a provider to generate a walkthrough");
            provider->setCancellationCheck(check);
            Conversation conversation(provider->getFormat());
            conversation.append(Message{"walkthrough_system", MessageRole::SYSTEM, {TextContent{instructions}}});
            conversation.append(Message{"walkthrough_input", MessageRole::USER, {TextContent{input}}});
            conversation.append(provider->generate(conversation.getProviderFormat(), info.model, {}, info.reasoning));
            std::string result;
            for (const auto& part : conversation.getMessages().back().content) {
                if (std::holds_alternative<ToolCallContent>(part)) throw std::runtime_error("Unexpected tool in walkthrough");
                if (const auto* text = std::get_if<TextContent>(&part)) result += text->text;
            }
            core::checkCancellation(check);
            return result;
        });
    });
    co_await awaitFuture(job);
    summaryCancellation.reset();
    auto reply = job.get();
    reply["type"] = "walkthrough.result";
    reply["requestId"] = request.requestId;
    co_return reply;
}
