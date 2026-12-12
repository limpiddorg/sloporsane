#include "launch.hpp"
#include "credentials.hpp"
#include "relay.hpp"
#include "host_control.hpp"
#include <agent-runtime/common/path_resolution.hpp>
#include <csignal>
#include <fcntl.h>
#include <poll.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

namespace sos::web {
pid_t spawnProcess(const std::vector<std::string>& arguments, int output, bool daemon) {
    std::vector<char*> argv;
    for (const auto& value : arguments) argv.push_back(const_cast<char*>(value.c_str()));
    argv.push_back(nullptr);
    const auto maxDescriptor = sysconf(_SC_OPEN_MAX);
    const auto child = fork();
    if (child < 0) throw std::runtime_error("Cannot start subprocess");
    if (child == 0) {
        setsid();
        if (!daemon) {
            // Docker is a system executable, not part of the PyInstaller library bundle.
            for (const auto* name : {"LD_LIBRARY_PATH", "DYLD_LIBRARY_PATH"}) {
                const auto original = std::string(name) + "_ORIG";
                if (const auto* value = std::getenv(original.c_str())) setenv(name, value, 1);
                else unsetenv(name);
            }
        }
        const int input = open("/dev/null", O_RDONLY);
        if (input >= 0) dup2(input, STDIN_FILENO);
        if (output >= 0) { dup2(output, STDOUT_FILENO); if (daemon) dup2(output, STDERR_FILENO); }
        // Never leak listening sockets, TLS connections or startup locks into children.
        for (int fd = 3; fd < maxDescriptor; ++fd) ::close(fd);
        if (daemon && chdir("/") != 0) _exit(126);
        execvp(argv[0], argv.data());
        _exit(127);
    }
    return child;
}
namespace {
#ifdef __linux__
constexpr const char* CONTAINER_REACHABLE_BIND = "0.0.0.0";
#else
// Docker Desktop and OrbStack forward host.docker.internal to host loopback.
constexpr const char* CONTAINER_REACHABLE_BIND = "127.0.0.1";
#endif
constexpr unsigned FIRST_WEB_PORT = 8000, LAST_WEB_PORT = 8099;

Tcp::endpoint loopback(unsigned short port) { return {net::ip::address_v4::loopback(), port}; }

bool portOccupied(unsigned short port) {
    net::io_context io;
    Tcp::acceptor probe(io, Tcp::v4());
    probe.set_option(Tcp::acceptor::reuse_address(true));
    boost::system::error_code error;
    probe.bind(loopback(port), error);
    if (!error) probe.listen(1, error);
    if (error == net::error::address_in_use) return true;
    if (error) throw boost::system::system_error(error, "Cannot check browser port " + std::to_string(port));
    return false;
}

net::awaitable<bool> waitForWeb(unsigned short port, std::string host, std::string launchId) {
    const auto executor = co_await net::this_coro::executor;
    const auto deadline = std::chrono::steady_clock::now() + 15s;
    net::steady_timer retry(executor);
    http::request<http::empty_body> request(http::verb::get, "/", 11);
    request.set(http::field::host, host);
    request.keep_alive(false);
    do {
        try {
            beast::tcp_stream stream(executor);
            stream.expires_after(500ms);
            co_await stream.async_connect(loopback(port), net::use_awaitable);
            co_await http::async_write(stream, request, net::use_awaitable);
            beast::flat_static_buffer<4096> buffer;
            http::response_parser<http::empty_body> response;
            response.header_limit(buffer.max_size());
            co_await http::async_read_header(stream, buffer, response, net::use_awaitable);
            if (response.get().result() == http::status::ok && response.get()[LAUNCH_HEADER] == launchId) co_return true;
        } catch (const boost::system::system_error&) {
            // Docker's loopback forwarding may come up after the attached client.
        }
        retry.expires_after(100ms);
        co_await retry.async_wait(net::use_awaitable);
    } while (std::chrono::steady_clock::now() < deadline);
    co_return false;
}

void browserOpenFailed() { std::cerr << "Could not open the browser. Open the URL above manually.\n"; }

struct CommandResult { int status; std::string output; };
CommandResult command(const std::vector<std::string>& arguments, std::chrono::seconds timeout = 30s) {
    int descriptors[2];
    if (pipe(descriptors) != 0) throw std::runtime_error("Cannot capture command output");
    pid_t child;
    try { child = spawnProcess(arguments, descriptors[1]); }
    catch (...) { ::close(descriptors[0]); ::close(descriptors[1]); throw; }
    ::close(descriptors[1]);
    fcntl(descriptors[0], F_SETFL, O_NONBLOCK);
    std::string output;
    int status = 0;
    const auto deadline = std::chrono::steady_clock::now() + timeout;
    for (;;) {
        char bytes[4096];
        ssize_t size;
        while ((size = read(descriptors[0], bytes, sizeof(bytes))) > 0) {
            if (output.size() < 65536) output.append(bytes, std::min<std::size_t>(size, 65536 - output.size()));
        }
        if (waitpid(child, &status, WNOHANG) == child) {
            while ((size = read(descriptors[0], bytes, sizeof(bytes))) > 0) {
                if (output.size() < 65536) output.append(bytes, std::min<std::size_t>(size, 65536 - output.size()));
            }
            break;
        }
        if (std::chrono::steady_clock::now() >= deadline) {
            kill(-child, SIGKILL);
            while (waitpid(child, &status, 0) < 0 && errno == EINTR) {}
            ::close(descriptors[0]);
            throw std::runtime_error("Docker command timed out");
        }
        pollfd waiting{descriptors[0], POLLIN, 0};
        poll(&waiting, 1, 50);
    }
    ::close(descriptors[0]);
    while (!output.empty() && (output.back() == '\n' || output.back() == '\r')) output.pop_back();
    return {WIFEXITED(status) ? WEXITSTATUS(status) : 1, output};
}
bool stopContainer(const std::string& name) {
    // The Docker client may exit while its container is still running. Only the
    // engine can confirm shutdown; a failed query is not evidence of absence.
    if (command({"docker", "stop", "--time", "3", name}, 10s).status == 0)
        (void)command({"docker", "rm", name}, 5s); // A created but never started container is not auto-removed.
    const auto remaining = command({"docker", "container", "ls", "--all", "--filter", "name=^/" + name + "$",
        "--format", "{{.ID}}"}, 5s);
    return remaining.status == 0 && remaining.output.empty();
}
struct LaunchDirectory {
    std::filesystem::path path;
    bool retained = false;
    LaunchDirectory() {
        auto base = PathResolution::webLaunchesDirectory();
        std::filesystem::create_directories(base);
        std::filesystem::permissions(base, std::filesystem::perms::owner_all);
        auto pattern = (base / "launch-XXXXXX").string();
        if (!mkdtemp(pattern.data())) throw std::runtime_error("Cannot create private web launch directory");
        path = pattern;
    }
    ~LaunchDirectory() { if (!retained) { std::error_code ignored; std::filesystem::remove_all(path, ignored); } }
};
std::string dockerImage(const std::string& reference) {
    if (reference.empty() || reference.front() == '-' || reference.find_first_not_of(
        "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789._:/@-") != std::string::npos)
        throw std::invalid_argument("Specify a valid web image; development builds require --image");
    const auto dockerHost = std::getenv("DOCKER_HOST");
    const auto context = std::getenv("DOCKER_CONTEXT");
    const auto endpoint = dockerHost && !(context && *context) ? std::string(dockerHost) :
        command({"docker", "context", "inspect", "--format", "{{(index .Endpoints \"docker\").Host}}"}).output;
    if (!endpoint.starts_with("unix://")) throw std::runtime_error("sos web requires a local Docker engine, not a remote Docker context");
    if (command({"docker", "info", "--format", "{{.ServerVersion}}"}).status != 0)
        throw std::runtime_error("Docker is unavailable; start Docker Desktop, OrbStack or Docker Engine");
    auto found = command({"docker", "image", "inspect", "--format", "{{.Id}}", reference});
    if (found.status != 0) {
        std::cout << "Pulling the SOS web image...\n" << std::flush;
        if (command({"docker", "pull", reference}, 600s).status != 0)
            throw std::runtime_error("Cannot pull the SOS web image; check Docker and registry access");
        found = command({"docker", "image", "inspect", "--format", "{{.Id}}", reference});
    }
    if (found.status != 0 || !found.output.starts_with("sha256:") || found.output.size() != 71)
        throw std::runtime_error("Cannot resolve the SOS web image; start Docker Desktop, OrbStack or Docker Engine");
    return found.output;
}
// No value means another listener claimed the port and this attempt was cleaned up.
std::optional<int> launchOnPort(const LaunchConfig& config, unsigned short port, const std::string& image) {
    if (updateActivating()) throw std::runtime_error(updateActivatingMessage());
    const auto workspace = std::filesystem::canonical(config.workspace);
    if (!std::filesystem::is_directory(workspace)) throw std::invalid_argument("Workspace must be a directory");
    const auto socket = std::filesystem::absolute(config.socket).string();
    LaunchDirectory directory;
    createCredentials(directory.path);
    net::io_context io;
    const auto updateState = config.updateState.empty() ? PathResolution::updatesDirectory() / directory.path.filename() : config.updateState;
    if (!config.updateHelper.empty()) {
        std::filesystem::create_directories(updateState);
        std::filesystem::permissions(updateState, std::filesystem::perms::owner_all);
        std::ofstream output(updateState / "config.json");
        output << Json{{"version", config.version}, {"workspace", workspace.string()}, {"socket", socket}, {"port", port}, {"state", updateState.string()}}.dump();
        output.close();
        if (!output) throw std::runtime_error("Cannot write private update configuration");
        if (config.updateState.empty()) spawnProcess({config.updateHelper.string(), "_web-update", "check", (updateState / "config.json").string()}, -1, true);
    }
    bool creating = true, stopping = false;
    auto stop = [&] { stopping = true; if (!creating) io.stop(); };
    HostControl control(io, CONTAINER_REACHABLE_BIND, directory.path / "host", updateState, config.updateHelper, config.version, stop);
    // Linux containers reach the host through the bridge gateway, not host loopback.
    // Both listeners require this launch's client certificate before any operation.
    Relay relay(io, {directory.path / "host", socket, config.daemon, CONTAINER_REACHABLE_BIND});
    const auto host = "127.0.0.1:" + std::to_string(port);
    const auto origin = "http://" + host;
    const auto name = "sos-web-" + directory.path.filename().string();
    Json settings{{"credentials", "/run/sos-web"}, {"assets", "/app/assets"}, {"origin", origin},
        {"launchId", name}, {"workspace", workspace.string()}, {"relayHost", "host.docker.internal"},
        {"relayPort", relay.port()}, {"controlPort", control.port()}};
    std::vector<std::string> devArguments;
    if (!config.devConfig.empty()) {
        const auto dev = readConfig(config.devConfig);
        devArguments = {"--cidfile", dev.at("containerId").get<std::string>()};
        if (dev.contains("remote")) {
            auto route = dev.at("remote");
            const auto cert = route.at("certificate").get<std::string>();
            std::filesystem::copy_file(cert, directory.path / "client/dev-ca.pem");
            route["certificate"] = "/run/sos-web/dev-ca.pem";
            settings["devRemote"] = std::move(route);
            devArguments.insert(devArguments.end(), {"--network", dev.at("network").get<std::string>()});
        }
    }
    {
        std::ofstream output(directory.path / "client/config.json");
        output << settings.dump();
        if (!output) throw std::runtime_error("Cannot write private web configuration");
    }
    const auto mount = (directory.path / "client").string();
    if (mount.find(',') != std::string::npos) throw std::runtime_error("The web state directory cannot contain commas");
    std::vector<std::string> arguments{"docker", "create", "--rm", "--init", "--pull", "never", "--name", name,
        "--read-only", "--cap-drop", "ALL", "--security-opt", "no-new-privileges", "--pids-limit", "64",
        "--user", std::to_string(getuid()) + ":" + std::to_string(getgid()),
        "--publish", host + ":8000",
        "--mount", "type=bind,src=" + mount + ",dst=/run/sos-web,readonly"};
#ifdef __linux__
    arguments.insert(arguments.end(), {"--add-host", "host.docker.internal:host-gateway"});
#endif
    arguments.insert(arguments.end(), devArguments.begin(), devArguments.end());
    arguments.insert(arguments.end(), {image, "serve", "--config", "/run/sos-web/config.json"});
    // Closing the terminal (SIGHUP) must stop the container like Ctrl+C: the setsid docker client survives it.
    net::signal_set signals(io, SIGINT, SIGTERM, SIGCHLD);
    signals.add(SIGHUP);
    {
        std::ofstream owner(directory.path / "owner.json");
        owner << Json{{"pid", getpid()}, {"controlPort", control.port()}, {"container", name}}.dump();
        owner.close();
        if (!owner) throw std::runtime_error("Cannot register web launch");
    }
    // Registration precedes this check: shutdown either sees this launch, or the
    // activation marker prevents it from creating a container after enumeration.
    if (updateActivating()) throw std::runtime_error(updateActivatingMessage());
    // Keep registration on an uncertain creation outcome, including abrupt launcher death.
    directory.retained = true;
    auto dockerClient = spawnProcess(arguments);
    bool creationConfirmed = false;
    net::steady_timer creationDeadline(io, 30s);
    creationDeadline.async_wait([&](boost::system::error_code error) { if (!error && creating) { stopping = true; io.stop(); } });
    int exitCode = 0;
    bool clientExited = false, ready = false;
    pid_t browser = -1;
    auto checkReady = [&] {
        net::co_spawn(io, waitForWeb(port, host, name), [&](std::exception_ptr error, bool served) {
            if (stopping || clientExited) return;
            if (error || !served) { exitCode = 1; io.stop(); return; }
            ready = true;
            std::cout << "SOS Web is ready at " << origin << "/\nPress Ctrl+C to stop the web container and host relay.\n" << std::flush;
            if (!config.openBrowser) return;
            try {
#ifdef __APPLE__
                browser = spawnProcess({"open", origin + "/"});
#else
                browser = spawnProcess({"xdg-open", origin + "/"});
#endif
            } catch (...) { browserOpenFailed(); }
        });
    };
    std::function<void()> observe;
    observe = [&] {
        signals.async_wait([&](boost::system::error_code error, int signal) {
            if (error) return;
            if (signal == SIGCHLD) {
                int status;
                pid_t child;
                while ((child = waitpid(-1, &status, WNOHANG)) > 0) {
                    control.childExited(child, status);
                    if (child == browser) {
                        browser = -1;
                        if (!WIFEXITED(status) || WEXITSTATUS(status) != 0) browserOpenFailed();
                    }
                    if (child == dockerClient) {
                        clientExited = true; exitCode = WIFEXITED(status) ? WEXITSTATUS(status) : 1;
                        if (creating) {
                            creating = false; creationDeadline.cancel();
                            creationConfirmed = WIFEXITED(status) && WEXITSTATUS(status) == 0;
                            if (creationConfirmed && !stopping) {
                                dockerClient = spawnProcess({"docker", "start", "--attach", name});
                                clientExited = false;
                                checkReady();
                            } else io.stop();
                        } else io.stop();
                    }
                }
                if (!io.stopped()) observe();
            } else { stop(); if (!io.stopped()) observe(); }
        });
    };
    observe();
    net::co_spawn(io, relay.run(), [&](std::exception_ptr error) { if (error) { exitCode = 1; io.stop(); } });
    net::co_spawn(io, control.run(), [&](std::exception_ptr error) { if (error) { exitCode = 1; io.stop(); } });
    io.run();
    // Only the uniquely named container belongs to this launch. Never stop sosd or a TUI.
    bool stopped = false;
    // A creation request may outlive its CLI. Absence is meaningful only after
    // creation completed; otherwise preserve the registration and block updates.
    try { if (creationConfirmed) stopped = stopContainer(name); } catch (...) {}
    if (!stopped) {
        directory.retained = true;
        std::ofstream(directory.path / "shutdown-failed") << name << '\n';
        std::cerr << "Cannot confirm container shutdown. Stop " << name << " manually, then remove " << directory.path << '\n';
        exitCode = 1;
    }
    if (!clientExited) {
        kill(-dockerClient, SIGTERM);
        while (waitpid(dockerClient, nullptr, 0) < 0 && errno == EINTR) {}
    }
    directory.retained = !stopped;
    if (!ready && !stopping) {
        // A Docker VM can start the container even when another host process owns the port.
        if (stopped && portOccupied(port)) return std::nullopt;
        std::cerr << "SOS Web did not become ready on port " << port << ".\n";
        if (exitCode == 0) exitCode = 1;
    }
    return exitCode;
}
}
int launch(const LaunchConfig& config) {
    if (updateActivating()) throw std::runtime_error(updateActivatingMessage());
    std::string image;
    for (unsigned port = config.port.value_or(FIRST_WEB_PORT); port <= config.port.value_or(LAST_WEB_PORT); ++port) {
        if (!portOccupied(port)) {
            if (image.empty()) image = dockerImage(config.image);
            if (const auto result = launchOnPort(config, port, image)) return *result;
        }
        if (config.port)
            throw std::runtime_error("Port " + std::to_string(port) + " is already in use. Choose another --port or omit it.");
    }
    throw std::runtime_error("No available port from 8000 to 8099. Choose another --port.");
}
void prepareWebImage(const std::string& reference) { (void)dockerImage(reference); }
}
