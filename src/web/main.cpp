#include "bridge.hpp"
#include "credentials.hpp"
#include "launch.hpp"
#include "relay.hpp"
#include "server.hpp"
#include "host_control.hpp"
#include <charconv>
#include <csignal>
#include <map>
#include <sys/stat.h>
#include <sys/wait.h>

namespace sos::web {
namespace {
using Arguments = std::map<std::string, std::string>;
std::string take(Arguments& arguments, const std::string& name, std::string fallback = {}) {
    const auto found = arguments.find(name);
    if (found == arguments.end()) return fallback;
    auto result = found->second;
    arguments.erase(found);
    return result;
}
unsigned short port(const std::string& text, bool zero = false) {
    unsigned short value;
    const auto result = std::from_chars(text.data(), text.data() + text.size(), value);
    if (result.ec != std::errc{} || result.ptr != text.data() + text.size() || (!zero && value == 0))
        throw std::invalid_argument("Port must be an integer from 1 to 65535");
    return value;
}
void finished(const Arguments& arguments) {
    if (!arguments.empty()) throw std::invalid_argument("Unknown web option: " + arguments.begin()->first);
}
}
int main(int argc, char** argv) {
    if (argc == 2 && std::string_view(argv[1]) == "--help") {
        std::cout << "Native SOS web transport. Use sos web to launch the Docker application.\n"
                     "Internal commands: launch, serve --config FILE, relay --config FILE, credentials --directory DIR\n";
        return 0;
    }
    if (argc < 2) throw std::invalid_argument("Missing native web command");
    Arguments arguments;
    for (int i = 2; i < argc; i += 2) {
        if (i + 1 == argc || !std::string_view(argv[i]).starts_with("--") || !arguments.emplace(argv[i], argv[i + 1]).second)
            throw std::invalid_argument("Expected unique --option value pairs");
    }
    const std::string command = argv[1];
    if (command == "shutdown-web") { finished(arguments); return shutdownWebLaunchers() ? 0 : 1; }
    if (command == "prepare-image") { const auto image = take(arguments, "--image"); finished(arguments); prepareWebImage(image); return 0; }
    if (command == "credentials") {
        const auto directory = take(arguments, "--directory");
        finished(arguments);
        if (directory.empty()) throw std::invalid_argument("Missing credentials directory");
        createCredentials(directory);
        return 0;
    }
    if (command == "launch") {
        LaunchConfig config;
        config.image = take(arguments, "--image");
        config.socket = take(arguments, "--socket", "/tmp/sosd.sock");
        config.daemon = take(arguments, "--daemon");
        config.workspace = take(arguments, "--workspace", std::filesystem::current_path().string());
        if (arguments.contains("--port")) config.port = port(take(arguments, "--port"));
        config.openBrowser = take(arguments, "--open-browser") == "true";
        config.updateHelper = take(arguments, "--update-helper");
        config.updateState = take(arguments, "--update-state");
        config.version = take(arguments, "--version", "dev");
        config.devConfig = take(arguments, "--dev-config");
        finished(arguments);
        try {
            const auto result = launch(config);
            if (result != 0 && !config.updateState.empty()) std::ofstream(config.updateState / "phase") << "failed\n";
            return result;
        } catch (...) {
            if (!config.updateState.empty()) std::ofstream(config.updateState / "phase") << "failed\n";
            throw;
        }
    }
    if (command != "serve" && command != "relay" && command != "serve-managed") throw std::invalid_argument("Unknown native web command");
    const auto managed = take(arguments, "--socket");
    const auto filename = take(arguments, "--config");
    finished(arguments);
    if (command == "serve-managed" && (managed.empty() || !filename.empty())) throw std::invalid_argument("Managed web requires a Unix socket");
    if (command != "serve-managed" && !managed.empty()) throw std::invalid_argument("Unexpected managed socket");
    auto settings = command == "serve-managed" ? Json{{"credentials", ""}, {"assets", "/app/assets"},
        {"origin", "http://127.0.0.1:8000"}, {"workspace", "/data/workspace"}, {"relayHost", ""},
        {"relayPort", 1}, {"bind", "127.0.0.1"}} : readConfig(filename);
    net::io_context io;
    int exitCode = 0;
    bool stopping = false;
    std::unique_ptr<WebServer> server;
    std::unique_ptr<Relay> relay;
    if (command != "relay") {
        WebConfig config{settings.at("credentials"), settings.at("assets"), settings.at("origin"),
            settings.at("workspace"), settings.at("relayHost"), port(std::to_string(settings.at("relayPort").get<int>()))};
        config.bind = settings.value("bind", "0.0.0.0");
        config.port = port(std::to_string(settings.value("port", 8000)));
        config.controlPort = port(std::to_string(settings.value("controlPort", 0)), true);
        config.unloadGrace = std::chrono::milliseconds(settings.value("unloadGraceMs", 10000));
        config.launchId = settings.value("launchId", "");
        config.managedSocket = managed;
        if (settings.contains("devRemote")) {
            const auto& route = settings.at("devRemote");
            config.devRemote = DevRemoteRoute{route.at("host"), route.at("port"), route.at("connectHost"),
                route.at("connectPort"), route.at("certificate")};
        }
        server = std::make_unique<WebServer>(io, std::move(config));
        net::co_spawn(io, server->run(), [&](std::exception_ptr error) {
            if (error && !stopping) { exitCode = 1; io.stop(); }
        });
    } else {
        RelayConfig config{settings.at("credentials"), settings.at("socket").get<std::string>(),
            settings.value("daemon", ""), settings.value("bind", "127.0.0.1"), port(std::to_string(settings.value("port", 0)), true)};
        relay = std::make_unique<Relay>(io, std::move(config));
        net::co_spawn(io, relay->run(), [&](std::exception_ptr error) { if (error && !stopping) exitCode = 1; io.stop(); });
        std::cout << "Relay port: " << relay->port() << '\n' << std::flush;
    }
    net::signal_set signals(io, SIGINT, SIGTERM, SIGCHLD);
    net::steady_timer shutdown(io);
    std::function<void()> observe;
    observe = [&] {
        signals.async_wait([&](boost::system::error_code error, int signal) {
            if (error) return;
            if (signal == SIGCHLD) {
                while (waitpid(-1, nullptr, WNOHANG) > 0) {}
                observe();
            } else if (server) {
                stopping = true;
                server->shutdown();
                shutdown.expires_after(1s);
                shutdown.async_wait([&](boost::system::error_code) { io.stop(); });
            } else { stopping = true; io.stop(); }
        });
    };
    observe();
    io.run();
    return exitCode;
}
}
int main(int argc, char** argv) {
    umask(0077);
    std::signal(SIGPIPE, SIG_IGN);
    try { return sos::web::main(argc, argv); }
    catch (const std::exception& error) { std::cerr << "SOS web: " << error.what() << '\n'; return 1; }
}
