#include "server.hpp"
#include "credentials.hpp"
#include "host_control.hpp"
#include <algorithm>
#include <cctype>
#include <charconv>

namespace sos::web {
namespace {
constexpr std::string_view CSP = "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; "
    "font-src 'self'; img-src 'self' data: blob:; connect-src 'self'; object-src 'none'; "
    "base-uri 'none'; frame-ancestors 'none'; form-action 'self'";
template<class Body> void headers(http::response<Body>& response) {
    response.keep_alive(false);
    response.set(http::field::cache_control, "no-store");
    response.set("Content-Security-Policy", CSP);
    response.set("Referrer-Policy", "no-referrer");
    response.set("X-Content-Type-Options", "nosniff");
}
net::awaitable<void> reply(beast::tcp_stream& stream, http::status status, std::string text) {
    http::response<http::string_body> response(status, 11);
    headers(response);
    response.set(http::field::content_type, "text/plain; charset=utf-8");
    response.body() = std::move(text);
    response.prepare_payload();
    stream.expires_after(IO_TIMEOUT);
    co_await http::async_write(stream, response, net::use_awaitable);
}
bool identityValid(std::string_view identity) {
    if (identity.size() != 36) return false;
    for (std::size_t i = 0; i < identity.size(); ++i) {
        if (i == 8 || i == 13 || i == 18 || i == 23) { if (identity[i] != '-') return false; }
        else if (!((identity[i] >= 'a' && identity[i] <= 'f') || (identity[i] >= '0' && identity[i] <= '9'))) return false;
    }
    return true;
}
RemoteDaemon parseRemote(const Json& request) {
    const auto url = request.at("url").get<std::string>();
    auto token = request.at("token").get<std::string>();
    if (!url.starts_with("wss://") || !url.ends_with("/sos") || url.size() > 270 ||
        token.empty() || token.size() > 256 || !std::all_of(token.begin(), token.end(), [](unsigned char ch) {
            return ch >= 33 && ch <= 126;
        })) throw std::invalid_argument("Invalid remote daemon target");
    const auto authority = url.substr(6, url.size() - 10);
    const auto separator = authority.find(':');
    const auto host = authority.substr(0, separator);
    const auto port = separator == std::string::npos ? std::string("443") : authority.substr(separator + 1);
    unsigned short portNumber = 0;
    const auto parsed = std::from_chars(port.data(), port.data() + port.size(), portNumber);
    if (host.empty() || host.size() > 253 || host.find_first_not_of("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-.") != std::string::npos ||
        parsed.ec != std::errc{} || parsed.ptr != port.data() + port.size() || portNumber == 0)
        throw std::invalid_argument("Invalid remote daemon authority");
    return {host, port, std::move(token)};
}
std::filesystem::path assetPath(const std::filesystem::path& root, std::string_view target) {
    if (target == "/") target = "/index.html";
    else if (!target.starts_with("/assets/")) return {};
    if (target.ends_with('/') || !std::all_of(target.begin(), target.end(), [](unsigned char ch) {
        return std::isalnum(ch) || ch == '/' || ch == '.' || ch == '-' || ch == '_';
    })) return {};
    auto result = root;
    for (const auto& segment : std::filesystem::path(target.substr(1))) {
        if (segment == "." || segment == ".." || segment.empty()) return {};
        result /= segment;
        if (std::filesystem::is_symlink(std::filesystem::symlink_status(result))) return {};
    }
    return std::filesystem::is_regular_file(result) ? result : std::filesystem::path{};
}
std::string mime(const std::filesystem::path& path) {
    const auto extension = path.extension();
    if (extension == ".html") return "text/html; charset=utf-8";
    if (extension == ".js") return "text/javascript; charset=utf-8";
    if (extension == ".css") return "text/css; charset=utf-8";
    if (extension == ".svg") return "image/svg+xml";
    if (extension == ".png") return "image/png";
    if (extension == ".webp") return "image/webp";
    if (extension == ".woff2") return "font/woff2";
    if (extension == ".txt") return "text/plain; charset=utf-8";
    return "application/octet-stream";
}
}
WebServer::WebServer(net::io_context& io, WebConfig config)
    : io(io), config(std::move(config)), acceptor(io) {
    if (!this->config.origin.starts_with("http://127.0.0.1:") || this->config.workspace.empty())
        throw std::invalid_argument("An explicit loopback origin and host workspace are required");
    if (this->config.managedSocket.empty()) configureTls(tls, this->config.credentials, false);
    if (this->config.devRemote) {
        devTls.load_verify_file(this->config.devRemote->certificate.string());
        devTls.set_verify_mode(ssl::verify_peer);
    }
    const Tcp::endpoint endpoint(net::ip::make_address(this->config.bind), this->config.port);
    acceptor.open(endpoint.protocol());
    acceptor.set_option(Tcp::acceptor::reuse_address(true));
    acceptor.bind(endpoint);
    acceptor.listen(16);
}
void WebServer::releaseAfterUnload(const std::string& identity, const std::shared_ptr<BrowserIntegration>& integration) {
    auto timer = std::make_shared<net::steady_timer>(io, config.unloadGrace);
    integration->pendingRelease = timer;
    timer->async_wait([this, identity, weak = std::weak_ptr(integration)](boost::system::error_code error) {
        const auto integration = weak.lock();
        if (error || !integration || integration->occupied) return;
        integration->release();
        const auto found = clients.find(identity);
        if (found != clients.end() && found->second == integration) {
            clients.erase(found);
            remoteTargets.erase(identity);
        }
    });
}
void WebServer::shutdown() {
    boost::system::error_code ignored;
    acceptor.close(ignored);
    for (const auto& [id, integration] : clients) integration->release();
}
net::awaitable<void> WebServer::run() {
    for (;;) {
        auto socket = co_await acceptor.async_accept(net::use_awaitable);
        if (active >= 64) { socket.close(); continue; }
        ++active;
        net::co_spawn(io, handle(std::move(socket)), [this](std::exception_ptr) { --active; });
    }
}
ssl::context& WebServer::daemonTls(const std::optional<RemoteDaemon>& target) {
    if (!target) return tls;
    if (config.devRemote && config.devRemote->matches(*target)) return devTls;
    if (!remoteTrustReady) {
        remoteTls.set_default_verify_paths();
        remoteTls.set_verify_mode(ssl::verify_peer);
        remoteTrustReady = true;
    }
    return remoteTls;
}
net::awaitable<void> WebServer::switchDaemon(beast::tcp_stream& stream, const http::request<http::string_body>& request) {
    if (request.method() != http::verb::post || request.count(http::field::origin) != 1 ||
        request[http::field::origin] != config.origin || request[http::field::content_type] != "application/json") {
        co_await reply(stream, http::status::forbidden, "Same-origin JSON POST required."); co_return;
    }
    std::string identity;
    std::optional<RemoteDaemon> target;
    bool valid = false;
    try {
        const auto value = parseMessage(request.body());
        identity = value.at("client").get<std::string>();
        const auto mode = value.at("mode").get<std::string>();
        if (mode == "remote" && value.size() == 4) target = parseRemote(value);
        valid = identityValid(identity) && (target || (mode == "local" && value.size() == 2));
    } catch (...) {}
    if (!valid) { co_await reply(stream, http::status::bad_request, "Use a wss://host[:port]/sos URL and a valid bearer token."); co_return; }
    if (switching.contains(identity) || (target && !remoteTargets.contains(identity) &&
        remoteTargets.size() + switching.size() >= MAX_INTEGRATIONS)) {
        co_await reply(stream, http::status::conflict, "Another switch is pending or too many remote tabs are open."); co_return;
    }
    std::erase_if(clients, [](const auto& entry) { return entry.second->closed; });
    if (!clients.contains(identity) && clients.size() >= MAX_INTEGRATIONS) {
        co_await reply(stream, http::status::service_unavailable, "Release an existing browser integration first."); co_return;
    }
    switching.insert(identity);
    std::shared_ptr<BrowserIntegration> next;
    bool connected = false;
    try {
        next = std::make_shared<BrowserIntegration>(io, daemonTls(target), config, target);
        co_await next->start();
        connected = acceptor.is_open() && !next->closed;
    } catch (const boost::system::system_error& error) {
        std::cerr << "[sos-web] Daemon connection failed: " << error.code().message() << '\n';
    } catch (...) {}
    switching.erase(identity);
    if (!connected) {
        if (next) next->stop();
        co_await reply(stream, http::status::bad_gateway, "Cannot connect to sosd protocol 7. Check the URL, certificate and token."); co_return;
    }
    if (const auto old = clients.find(identity); old != clients.end()) old->second->release();
    clients[identity] = std::move(next);
    if (target) remoteTargets.insert_or_assign(identity, std::move(*target));
    else remoteTargets.erase(identity);
    co_await reply(stream, http::status::ok, "Daemon connected.");
}
net::awaitable<void> WebServer::handle(Tcp::socket socket) {
    beast::tcp_stream stream(std::move(socket));
    stream.expires_after(IO_TIMEOUT);
    beast::flat_buffer data(16384);
    http::request_parser<http::string_body> parser;
    parser.header_limit(16384);
    parser.body_limit(4096);
    co_await http::async_read(stream, data, parser, net::use_awaitable);
    const auto request = parser.release();
    if (request.count(http::field::host) != 1 || request[http::field::host] != config.origin.substr(7)) {
        co_await reply(stream, http::status::forbidden, "The advertised loopback host is required."); co_return;
    }
    if (!config.managedSocket.empty() && request.target() == "/managed/release") {
        if (request.method() != http::verb::post || !identityValid(request.body())) {
            co_await reply(stream, http::status::bad_request, "Invalid integration identity."); co_return;
        }
        if (const auto found = clients.find(request.body()); found != clients.end()) {
            found->second->release();
            clients.erase(found);
        }
        co_await reply(stream, http::status::no_content, ""); co_return;
    }
    if (request.target() == "/host/daemon" && config.managedSocket.empty()) { co_await switchDaemon(stream, request); co_return; }
    if (request.target() == "/host/update") {
        if (request.method() != http::verb::post || request.count(http::field::origin) != 1 || request[http::field::origin] != config.origin ||
            request[http::field::content_type] != "application/json") {
            co_await reply(stream, http::status::forbidden, "Same-origin JSON POST required."); co_return;
        }
        Json result;
        bool valid = false;
        try {
            const auto operation = parseMessage(request.body());
            const auto type = operation.at("type").get<std::string>();
            valid = (type == "update.status" && operation.size() == 1) ||
                (type == "update.start" && operation.size() == 2 && operation.at("offerId").is_string() && operation.at("offerId").get<std::string>().size() <= 64);
            if (valid) {
                if (config.controlPort) result = co_await controlRequest(tls, config.relayHost, config.controlPort, operation);
                else result = {{"enabled", false}, {"current", "dev"}, {"phase", "idle"}};
            }
        } catch (...) { result = {{"error", "Host update control is unavailable."}}; }
        if (!valid) { co_await reply(stream, http::status::bad_request, "Unsupported update operation."); co_return; }
        http::response<http::string_body> response(http::status::ok, 11);
        headers(response); response.set(http::field::content_type, "application/json"); response.body() = result.dump(); response.prepare_payload();
        co_await http::async_write(stream, response, net::use_awaitable);
        co_return;
    }
    if (request.method() != http::verb::get || !request.body().empty()) {
        co_await reply(stream, http::status::method_not_allowed, "GET required."); co_return;
    }
    const std::string target(request.target());
    if (!target.starts_with("/sos?")) {
        const auto path = assetPath(config.assets, target);
        if (path.empty()) {
            co_await reply(stream, target == "/" ? http::status::service_unavailable : http::status::not_found,
                target == "/" ? "Web assets are unavailable." : "Not found.");
            co_return;
        }
        http::response<http::file_body> response(http::status::ok, 11);
        headers(response);
        if (target == "/" && !config.launchId.empty()) response.set(LAUNCH_HEADER, config.launchId);
        response.set(http::field::content_type, mime(path));
        boost::system::error_code error;
        response.body().open(path.c_str(), beast::file_mode::scan, error);
        if (error) { co_await reply(stream, http::status::not_found, "Not found."); co_return; }
        response.content_length(response.body().size());
        stream.expires_after(IO_TIMEOUT);
        co_await http::async_write(stream, response, net::use_awaitable);
        co_return;
    }
    if (request.count(http::field::origin) != 1 || request[http::field::origin] != config.origin) {
        co_await reply(stream, http::status::forbidden, "A same-origin browser is required."); co_return;
    }
    constexpr std::string_view PREFIX = "/sos?client=";
    const bool expectRemote = target.ends_with("&remote=1");
    const auto clientId = std::string_view(target).substr(PREFIX.size(), expectRemote ? 36 : std::string_view::npos);
    if (!target.starts_with(PREFIX) || !identityValid(clientId) ||
        (expectRemote && target.size() != PREFIX.size() + 36 + std::string_view("&remote=1").size()) ||
        !ws::is_upgrade(request) || data.size() != 0) {
        co_await reply(stream, http::status::bad_request, "A browser identity and WebSocket upgrade are required."); co_return;
    }
    const std::string identity(clientId);
    if (switching.contains(identity)) {
        co_await reply(stream, http::status::conflict, "A daemon switch is pending."); co_return;
    }
    std::erase_if(clients, [](const auto& entry) { return entry.second->closed; });
    auto found = clients.find(identity);
    if (found != clients.end() && found->second->occupied) {
        co_await reply(stream, http::status::conflict, "This browser integration is already open."); co_return;
    }
    bool starting = found == clients.end();
    if (starting && clients.size() >= MAX_INTEGRATIONS) {
        co_await reply(stream, http::status::service_unavailable, "Release an existing browser integration before opening another."); co_return;
    }
    const auto remote = remoteTargets.find(identity);
    if (expectRemote != (remote != remoteTargets.end())) {
        co_await reply(stream, http::status::conflict, "Select a daemon again to reconnect."); co_return;
    }
    const auto targetDaemon = remote == remoteTargets.end() ? std::nullopt : std::optional(remote->second);
    auto integration = starting ? std::make_shared<BrowserIntegration>(io, daemonTls(targetDaemon), config, targetDaemon) : found->second;
    clients[identity] = integration;
    integration->occupied = true;
    // The same tab returned within the unload grace period: this was a reload.
    if (integration->pendingRelease) { integration->pendingRelease->cancel(); integration->pendingRelease.reset(); }
    bool failed = false;
    if (starting) {
        try { co_await integration->start(); }
        catch (...) {
            integration->stop(); integration->occupied = false; failed = true;
            if (const auto current = clients.find(identity); current != clients.end() && current->second == integration)
                clients.erase(current);
        }
    }
    if (failed) {
        co_await reply(stream, http::status::service_unavailable, "Cannot connect to sosd protocol 7."); co_return;
    }
    stream.expires_never();
    auto browser = std::make_shared<Browser>(stream.release_socket());
    try {
        co_await browser->accept(request);
        integration->attach(browser);
        while (browser->active()) {
            const auto text = co_await browser->receive();
            Json value;
            try {
                value = parseMessage(text);
                if (value.is_object() && value.value("type", "") == "integration.close") {
                    if (value.size() == 2 && value.value("reason", "") == "unload") releaseAfterUnload(identity, integration);
                    else if (value.size() == 1) {
                        integration->release();
                        if (const auto current = clients.find(identity); current != clients.end() && current->second == integration) {
                            clients.erase(current);
                            remoteTargets.erase(identity);
                        }
                    }
                    else throw std::invalid_argument("Invalid integration release");
                    break;
                }
                integration->request(value);
            } catch (const Json::exception&) {
                browser->send(Json{{"type", "request.failed"}, {"error", "Invalid browser request."}}.dump());
            } catch (const std::invalid_argument&) {
                browser->send(Json{{"type", "request.failed"}, {"requestId", value.is_object() ? value.value("requestId", Json(nullptr)) : Json(nullptr)},
                    {"error", "Invalid browser request."}}.dump());
            }
        }
    } catch (const boost::system::system_error& error) {
        // Network error codes contain no protocol payloads or credentials.
        browser->stop(error.code().message());
    } catch (...) { browser->stop("Invalid browser frame or request"); }
    integration->detach(browser);
    if (!config.managedSocket.empty() && !integration->closed && !integration->pendingRelease) {
        if (const auto found = clients.find(identity); found != clients.end() && found->second == integration)
            releaseAfterUnload(identity, integration);
    }
}
}
