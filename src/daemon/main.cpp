#include "main.hpp"
#include "config.hpp"
#include "transport/server_socket.hpp"
#include "transport/websocket_server.hpp"
#include "transport/daemon_tokens.hpp"
#include "integration/integration.hpp"
#include "mcp/connections.hpp"
#include "desktop/desktop.hpp"
#include <agent-runtime/providers/openrouter_provider.hpp>
#include <agent-runtime/common/path_resolution.hpp>
#include <agent-runtime/core/ripgrep.hpp>
#include <agent-runtime/tools/fs/read.hpp>
#include <agent-runtime/tools/fs/glob.hpp>
#include <agent-runtime/tools/fs/grep.hpp>
#include <agent-runtime/tools/fs/write.hpp>
#include <agent-runtime/tools/fs/edit.hpp>
#include <agent-runtime/tools/common/bash.hpp>
#include <agent-runtime/tools/common/webfetch.hpp>
#include <cstdlib>

#include <asio/co_spawn.hpp>
#include <asio/signal_set.hpp>
#include <asio/steady_timer.hpp>
#include <csignal>
#include <charconv>
#include <exception>
#include <functional>
#include <iostream>
#include <map>
#include <memory>
#include <mutex>
#include <optional>
#include <string>

namespace {
using Connections = std::map<std::size_t, std::shared_ptr<Integration>>;

std::unique_ptr<MessageChannel> asChannel(ConnectionSocket socket) {
    return std::make_unique<ConnectionSocket>(std::move(socket));
}

std::unique_ptr<MessageChannel> asChannel(std::unique_ptr<MessageChannel> channel) { return channel; }

// The installer's activation marker keeps every client of the replaced version away from sosd.
std::optional<std::string> updateActivation() {
    const auto marker = PathResolution::updateActivationMarker();
    if (!std::filesystem::exists(marker)) return std::nullopt;
    return "SOS is updating. Wait for installation to finish. If no installation is running, remove " +
        marker.parent_path().string();
}

void closeConnections(Connections& connections) {
    for (const auto& [id, connection] : connections) connection->close();
    connections.clear();
}

template<typename Server>
asio::awaitable<void> acceptConnections(asio::io_context& io, Server& server,
    SessionRegistry& registry, Connections& connections, asio::steady_timer& initialIdle,
    const bool& stopping, std::shared_ptr<ProviderConnections> providers,
    std::shared_ptr<mcp::Connections> mcps, std::size_t& nextId,
    const std::filesystem::path& remoteWorkspace) {
    while (!stopping) {
        auto socket = asChannel(co_await server.accept());
        if (!socket) co_return;
        if (stopping) {
            socket->close();
            co_return;
        }
        if (const auto activation = updateActivation()) {
            try { co_await socket->send({{"type", "daemon.unavailable"}, {"error", *activation}}); } catch (...) {}
            socket->close();
            continue;
        }
        initialIdle.cancel();
        auto connection = std::make_shared<Integration>(io, std::move(socket), registry, SessionTitleGenerator{},
            Integration::ReasoningEffortsLoader{}, IntegrationHealthSettings{}, providers,
             CompactionService::ProviderFactory{}, Integration::BtwProviderFactory{}, mcps, remoteWorkspace);
        const auto id = ++nextId;
        connections.emplace(id, connection);
        registry.retainExecution(connection); // Count it before run() gets its first turn.
        std::cout << "[sosd] New connection #" << id << std::endl;
        // Keep the socket alive until its pending read and completion callback finish.
        asio::co_spawn(io, connection->run(), [connection, id, &connections](std::exception_ptr error) {
            if (error) {
                try {
                    std::rethrow_exception(error);
                } catch (const std::exception& exception) {
                    std::cerr << "[sosd] Connection #" << id << ": " << exception.what() << '\n';
                }
            }
            connection->close();
            connections.erase(id);
            std::cout << "[sosd] Connection #" << id << " closed" << std::endl;
        });
    }
}

std::unique_ptr<Agent> createAgent(const SessionInfo& info, const ProviderConnections& providers, mcp::Connections& mcps,
        asio::io_context& io) {
    auto provider = providers.create(info.provider);
    // Switch evaluations build their own inspection-only catalogue, with no MCP or desktop bindings.
    if (info.flowSwitch) return std::make_unique<Agent>(std::move(provider), info.model, ToolRegistry{},
        ToolContext{info.executionDirectory(), info.executionDirectory()}, info.reasoning);
    const auto ripgrep = core::ensureRipgrep();
    ToolRegistry tools;
    tools.add(std::make_unique<ReadTool>());
    tools.add(std::make_unique<GlobTool>(ripgrep));
    tools.add(std::make_unique<GrepTool>(ripgrep));
    tools.add(std::make_unique<WriteTool>());
    tools.add(std::make_unique<EditTool>());
    tools.add(std::make_unique<BashTool>());
    tools.add(std::make_unique<WaitTool>());
    tools.add(std::make_unique<WebFetchTool>());
    ToolContext context{info.executionDirectory(), info.executionDirectory()};
    context.ask = [](const ToolPermissionRequest&) {
        throw std::runtime_error("Tool permissions have not been configured");
    };
    auto agent = std::make_unique<Agent>(std::move(provider), info.model,
        std::move(tools), std::move(context), info.reasoning);
    agent->enableProjectContext(info.executionDirectory(), info.configurationDirectory());
    mcps.bind(*agent, info.configurationDirectory(), Desktop::available(io));
    return agent;
}
}

int main(int argc, char* argv[]) {
    try {
        std::uint16_t remotePort = 0;
        std::filesystem::path remoteWorkspace;
        int first = 1;
        const auto usage = [] { return std::invalid_argument("Usage: sosd [--remote-port PORT [--workspace PATH]] [socket-path] [sessions-directory]"); };
        while (first < argc && std::string_view(argv[first]).starts_with("--")) {
            const std::string_view option = argv[first++];
            if (first == argc) throw usage();
            const std::string_view arg = argv[first++];
            if (option == "--remote-port" && remotePort == 0) {
                const auto result = std::from_chars(arg.data(), arg.data() + arg.size(), remotePort);
                if (result.ec != std::errc{} || result.ptr != arg.data() + arg.size() || remotePort == 0) throw usage();
            } else if (option == "--workspace" && remoteWorkspace.empty() && !arg.empty()) {
                remoteWorkspace = arg;
            } else throw usage();
        }
        if (argc - first > 2 || (!remotePort && !remoteWorkspace.empty())) throw usage();
        const bool persistent = remotePort != 0;
        if (persistent) {
            if (remoteWorkspace.empty()) remoteWorkspace = std::filesystem::current_path();
            if (!std::filesystem::is_directory(remoteWorkspace))
                throw std::invalid_argument("Daemon workspace must be an existing directory: " + remoteWorkspace.string());
            remoteWorkspace = std::filesystem::canonical(remoteWorkspace);
        }
        const std::filesystem::path socketPath = argc > first ? argv[first] : daemon_config::DEFAULT_SOCKET_PATH;
        if (const auto activation = updateActivation()) {
            std::cerr << "[sosd] " << *activation << '\n';
            return daemon_config::UPDATE_ACTIVATING_EXIT_CODE;
        }
        asio::io_context io;
        ServerSocket server(io, socketPath);
        auto providers = std::make_shared<ProviderConnections>();
        auto mcps = std::make_shared<mcp::Connections>();
        SessionRegistry registry(argc > first + 1 ? std::filesystem::path(argv[first + 1]) : PathResolution::sessionsDirectory(),
            [providers, mcps, &io](const SessionInfo& info) { return createAgent(info, *providers, *mcps, io); });
        Connections connections;
        server.listen();
        std::cout << "[sosd] Listening on " << socketPath.string() << std::endl;
        std::optional<WebSocketServer> remote;
        if (persistent) {
            remote.emplace(remotePort, [tokens = DaemonTokens(PathResolution::daemonTokenFile())](std::string_view token) {
                return tokens.accepts(token);
            });
            std::cout << "[sosd] WebSocket listener on 127.0.0.1:" << remotePort << "/sos" << std::endl;
        }

        asio::signal_set signals(io, SIGINT, SIGTERM);
        asio::steady_timer initialIdle(io, daemon_config::INITIAL_CONNECTION_TIMEOUT);
        bool stopping = false;
        std::size_t nextId = 0;
        const auto stop = [&] {
            if (stopping) return;
            stopping = true;
            mcps->cancelAll();
            initialIdle.cancel();
            server.close();
            if (remote) remote->close();
            // Session switches can create contexts without a listener entry.
            registry.closeExecutions();
            closeConnections(connections);
            signals.cancel();
        };
        if (!persistent) registry.onExecutionsDrained([&] {
            // A restored timer can complete before the launching client connects.
            if (!stopping && (nextId != 0 || initialIdle.expiry() <= std::chrono::steady_clock::now())) {
                std::cout << "[sosd] No integrations remain; shutting down" << std::endl;
                stop();
            }
        });
        if (!persistent) initialIdle.async_wait([&](const asio::error_code& error) {
            if (!error && connections.empty() && !registry.hasExecutions() && !registry.pendingExpiry()) {
                std::cout << "[sosd] No integration connected; shutting down" << std::endl;
                stop();
            }
        });
        signals.async_wait([&](const asio::error_code& error, int) {
            if (error) return;
            std::cout << "[sosd] Shutting down server" << std::endl;
            stop();
        });
        int exitCode = 0;
        const auto listenerFinished = [&](std::exception_ptr error) {
            if (!error || stopping) return;
            try {
                std::rethrow_exception(error);
            } catch (const asio::system_error& exception) {
                if (exception.code() != asio::error::operation_aborted) {
                    std::cerr << "[sosd] " << exception.what() << '\n';
                    exitCode = 1;
                }
            } catch (const std::exception& exception) {
                std::cerr << "[sosd] " << exception.what() << '\n';
                exitCode = 1;
            }
            stop();
        };
        // The worker template survives restarts but not an explicit Stop/Start.
        // Reserve interrupted sessions before accepting competing attachments.
        if (const auto* epoch = std::getenv("SOS_SESSION_RECOVERY_EPOCH"); persistent && epoch && *epoch) {
            for (const auto& turn : registry.takeInterruptedTurns(epoch)) {
                auto context = std::make_shared<Integration>(io, std::unique_ptr<MessageChannel>{}, registry,
                    SessionTitleGenerator{}, Integration::ReasoningEffortsLoader{}, IntegrationHealthSettings{}, providers,
                    CompactionService::ProviderFactory{}, Integration::BtwProviderFactory{}, mcps, remoteWorkspace);
                registry.retainExecution(context);
                asio::co_spawn(io, context->run(turn), [context, id = turn.sessionId](std::exception_ptr error) {
                    if (error) std::cerr << "[sosd] Background execution failed for session " << id << '\n';
                    context->close();
                });
            }
        }
        registry.startExpiry(io);
        registry.startFlowTimers(io, [&] {
            Integration dispatcher(io, std::unique_ptr<MessageChannel>{}, registry, SessionTitleGenerator{},
                Integration::ReasoningEffortsLoader{}, IntegrationHealthSettings{}, providers,
                CompactionService::ProviderFactory{}, Integration::BtwProviderFactory{}, mcps);
            dispatcher.dispatchTriggeredJobs();
        });
        registry.startNavigatorTimers(io, [&] {
            Integration dispatcher(io, std::unique_ptr<MessageChannel>{}, registry, SessionTitleGenerator{},
                Integration::ReasoningEffortsLoader{}, IntegrationHealthSettings{}, providers,
                CompactionService::ProviderFactory{}, Integration::BtwProviderFactory{}, mcps);
            dispatcher.dispatchDueNavigators();
        });
        asio::co_spawn(io, acceptConnections(io, server, registry, connections, initialIdle, stopping, providers, mcps,
             nextId, remoteWorkspace), listenerFinished);
        if (remote) asio::co_spawn(io, acceptConnections(io, *remote, registry, connections, initialIdle, stopping,
              providers, mcps, nextId, remoteWorkspace), listenerFinished);
        io.run();
        return exitCode;
    } catch (const std::exception& error) {
        std::cerr << "[sosd] " << error.what() << '\n';
        return 1;
    }
}
