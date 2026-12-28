#include "host_control.hpp"
#include "credentials.hpp"
#include "launch.hpp"
#include <agent-runtime/common/path_resolution.hpp>
#include <csignal>
#include <fcntl.h>
#include <sys/wait.h>
#include <unistd.h>

namespace sos::web {
namespace {
constexpr std::size_t CONTROL_LIMIT = 4096;
std::string phase(const std::filesystem::path& state) {
    std::ifstream input(state / "phase");
    std::string value;
    std::getline(input, value);
    return value.empty() ? "idle" : value;
}
}
bool updateActivating() {
    return std::filesystem::exists(PathResolution::updateActivationMarker());
}
std::string updateActivatingMessage() {
    return "SOS is updating. Wait for installation to finish. If no installation is running, remove "
        + PathResolution::updateActivationMarker().parent_path().string();
}
HostControl::HostControl(net::io_context& io, const std::string& bind, const std::filesystem::path& credentials,
    std::filesystem::path state, std::filesystem::path helper, std::string version, std::function<void()> stop)
    : io(io), acceptor(io, Tcp::endpoint(net::ip::make_address(bind), 0)), state(std::move(state)), helper(std::move(helper)),
      version(std::move(version)), stop(std::move(stop)) {
    configureTls(tls, credentials, true);
}
Json HostControl::status() const {
    Json result{{"current", version}, {"enabled", !helper.empty()}, {"phase", "idle"}};
    if (helper.empty()) return result;
    const auto offer = state / "offer.json";
    if (std::filesystem::exists(offer)) {
        const auto saved = readConfig(offer);
        result["available"] = saved.value("available", "");
        result["offerId"] = saved.value("offerId", "");
        // A release without a host-issued offer is informational only.
        result["enabled"] = !result.value("offerId", "").empty();
    }
    result["phase"] = phase(state);
    if (!std::filesystem::exists(offer) && result["phase"] == "idle" && std::chrono::steady_clock::now() - created < 60s) result["phase"] = "checking";
    if (result.value("available", "") == version && result["phase"] == "restarting") result["phase"] = "completed";
    if (result["phase"] == "failed") result["error"] = "Update failed. See " + (state / "update.log").string() + " on the host. Previous application files are retained.";
    return result;
}
net::awaitable<void> HostControl::handle(Tcp::socket socket) {
    Tls stream(std::move(socket), tls);
    beast::get_lowest_layer(stream).expires_after(IO_TIMEOUT);
    co_await stream.async_handshake(ssl::stream_base::server, net::use_awaitable);
    std::string buffer;
    co_await net::async_read_until(stream, net::dynamic_buffer(buffer, CONTROL_LIMIT), '\n', net::use_awaitable);
    Json response;
    bool stopping = false;
    try {
        const auto request = parseMessage(buffer);
        const auto type = request.at("type").get<std::string>();
        if (type == "update.status" && request.size() == 1) response = status();
        else if (type == "launcher.stop" && request.size() == 1) { stopping = true; response = {{"stopping", true}}; }
        else if (type == "update.start" && request.size() == 2 && request.contains("offerId")) {
            response = status();
            if (!response.at("enabled").get<bool>() || response.value("available", "").empty() ||
                request.at("offerId") != response.value("offerId", "")) throw std::invalid_argument("No matching update offer");
            if (!started && response["phase"] == "idle") {
                // The helper and private configuration are launch-owned, never browser supplied.
                const int log = open((state / "update.log").c_str(), O_CREAT | O_APPEND | O_WRONLY | O_CLOEXEC | O_NOFOLLOW, 0600);
                if (log < 0) { std::ofstream(state / "phase") << "failed\n"; throw std::runtime_error("Cannot open update log"); }
                try {
                    std::ofstream progress(state / "phase");
                    progress << "preparing\n";
                    progress.close();
                    if (!progress) throw std::runtime_error("Cannot save update progress");
                    updater = spawnProcess({helper.string(), "_web-update", "install", (state / "config.json").string()}, log, true);
                }
                catch (...) { ::close(log); std::ofstream(state / "phase") << "failed\n"; throw; }
                ::close(log);
                started = true;
                std::cout << "Updating SOS in the background. Progress and restart log: " << state / "update.log" << '\n' << std::flush;
                response["phase"] = "preparing";
            }
        } else throw std::invalid_argument("Unsupported host operation");
    } catch (...) { response = {{"error", "Invalid or unavailable host operation."}}; }
    const auto text = response.dump() + "\n";
    co_await net::async_write(stream, net::buffer(text), net::use_awaitable);
    close(stream);
    if (stopping) stop();
}
net::awaitable<void> HostControl::run() {
    for (;;) {
        auto socket = co_await acceptor.async_accept(net::use_awaitable);
        if (active >= 8) { socket.close(); continue; }
        ++active;
        net::co_spawn(io, handle(std::move(socket)), [this](std::exception_ptr) { --active; });
    }
}
void HostControl::childExited(pid_t child, int status) {
    if (child == updater && (!WIFEXITED(status) || WEXITSTATUS(status) != 0))
        std::ofstream(state / "phase") << "failed\n";
}
net::awaitable<Json> controlRequest(ssl::context& tls, std::string host, unsigned short port, Json request) {
    const auto executor = co_await net::this_coro::executor;
    Tcp::resolver resolver(executor);
    const auto endpoints = co_await resolver.async_resolve(host, std::to_string(port), net::use_awaitable);
    Tls stream(executor, tls);
    beast::get_lowest_layer(stream).expires_after(IO_TIMEOUT);
    co_await beast::get_lowest_layer(stream).async_connect(endpoints, net::use_awaitable);
    co_await stream.async_handshake(ssl::stream_base::client, net::use_awaitable);
    const auto text = request.dump() + "\n";
    co_await net::async_write(stream, net::buffer(text), net::use_awaitable);
    std::string buffer;
    co_await net::async_read_until(stream, net::dynamic_buffer(buffer, CONTROL_LIMIT), '\n', net::use_awaitable);
    close(stream);
    co_return parseMessage(buffer);
}
bool shutdownWebLaunchers() {
    const auto directory = PathResolution::webLaunchesDirectory();
    if (!std::filesystem::exists(directory)) return true;
    for (const auto& entry : std::filesystem::directory_iterator(directory)) {
        if (std::filesystem::exists(entry.path() / "shutdown-failed")) return false;
        const auto owner = entry.path() / "owner.json";
        if (!std::filesystem::is_regular_file(owner)) continue;
        const auto metadata = readConfig(owner);
        const auto pid = metadata.at("pid").get<int>();
        if (pid <= 1) return false;
        if (kill(pid, 0) != 0 && errno == ESRCH) return false;
        // Never signal a stored PID: authenticate its launch instead, avoiding PID reuse.
        try {
            ssl::context tls(ssl::context::tls_client);
            configureTls(tls, entry.path() / "client", false);
            net::io_context io;
            bool acknowledged = false;
            net::co_spawn(io, controlRequest(tls, "127.0.0.1", metadata.at("controlPort").get<unsigned short>(), {{"type", "launcher.stop"}}),
                [&](std::exception_ptr error, Json result) { acknowledged = !error && result.value("stopping", false); });
            io.run();
            if (!acknowledged) return false;
        } catch (...) { return false; }
        // The launch directory disappears only after its container has stopped.
        for (int attempt = 0; attempt < 200 && std::filesystem::exists(owner); ++attempt) {
            if (std::filesystem::exists(entry.path() / "shutdown-failed")) return false;
            usleep(100000);
        }
        if (std::filesystem::exists(owner)) return false;
    }
    return true;
}
}
