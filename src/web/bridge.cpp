#include "bridge.hpp"
#include <boost/uuid/random_generator.hpp>
#include <boost/uuid/uuid_io.hpp>

namespace sos::web {
namespace {
std::int64_t nowMilliseconds() {
    return std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::system_clock::now().time_since_epoch()).count();
}
BridgeInfo decodeInfo(const Json& value) {
    const auto model = value.find("execution_model");
    return {model != value.end() && !model->is_null() && !model->get<std::string>().empty(),
        value.value("auto_plan_running", false), value.value("implementation_view", false),
        value.value("discussion_id", ""), value.dump(),
        std::chrono::steady_clock::now() + std::chrono::milliseconds(value.value("send_wait_ms", 0))};
}
BridgeSession decodeSession(const Json& value) {
    return {value.at("id").get<std::string>(), value.dump()};
}
BridgePrompt decodePrompt(const Json& value, const char* identity) {
    return {value.at(identity).get<std::string>(), value.dump()};
}
std::optional<BridgeImplementation> decodeImplementation(const Json& value) {
    if (value.is_null()) return std::nullopt;
    return BridgeImplementation{value.value("status", "") == "running", value.dump()};
}
template<class T> Json forwarded(const std::optional<T>& value) {
    return value ? Json::parse(value->serialized) : Json(nullptr);
}
}
Browser::Browser(Tcp::socket socket) : websocket(std::move(socket)), deadline(websocket.get_executor()) {}
net::awaitable<void> Browser::accept(const http::request<http::string_body>& request) {
    websocket.read_message_max(MAX_FRAME_BYTES);
    websocket.text(true);
    websocket.set_option(ws::stream_base::timeout{IO_TIMEOUT, 45s, true});
    co_await websocket.async_accept(request, net::use_awaitable);
}
void Browser::stop(std::string_view reason) {
    if (stopped) return;
    std::cerr << "[sos-web] " << nowMilliseconds() << ' ' << reason << " (queued frames=" << queue.size() << ", bytes=" << bytes << ")\n";
    stopped = true;
    deadline.cancel();
    boost::system::error_code ignored;
    beast::get_lowest_layer(websocket).socket().close(ignored);
    // The writer retains its in-flight buffer until its completion callback.
}
net::awaitable<std::string> Browser::receive() {
    beast::flat_buffer data(MAX_FRAME_BYTES);
    co_await websocket.async_read(data, net::use_awaitable);
    if (!websocket.got_text()) throw std::runtime_error("JSON text required");
    co_return beast::buffers_to_string(data.data());
}
void Browser::send(std::string text) {
    if (stopped) return;
    // Short tool/history bursts are not stalled browsers. Bound both memory and
    // tiny-frame overhead, while the write deadline still rejects a blocked peer.
    if (queue.size() >= MAX_BROWSER_QUEUE_FRAMES) { stop("Browser queue frame limit exceeded"); return; }
    if (bytes + text.size() > MAX_QUEUE_BYTES) { stop("Browser queue byte limit exceeded"); return; }
    bytes += text.size();
    queue.push_back(std::move(text));
    if (writing) return;
    writing = true;
    net::co_spawn(websocket.get_executor(), pump(), [self = shared_from_this()](std::exception_ptr error) {
        if (error) self->stop("WebSocket write failed");
    });
}
net::awaitable<void> Browser::pump() {
    while (!queue.empty() && !stopped) {
        // Pop before awaiting: bounded queued frames are separate from the one in flight.
        auto text = std::move(queue.front());
        queue.pop_front();
        bytes -= text.size();
        deadline.expires_after(IO_TIMEOUT);
        deadline.async_wait([weak = weak_from_this()](boost::system::error_code error) {
            if (!error) if (auto self = weak.lock()) self->stop("WebSocket write timed out");
        });
        co_await websocket.async_write(net::buffer(text), net::use_awaitable);
        deadline.cancel();
    }
    writing = false;
}
BrowserIntegration::BrowserIntegration(net::io_context& io, ssl::context& tls, const WebConfig& config,
    std::optional<RemoteDaemon> remote) : daemon(io, tls), local(io), config(config), remote(std::move(remote)) {}
net::awaitable<Json> BrowserIntegration::receive() {
    for (;;) {
        Json result;
        if (remote) {
            beast::flat_buffer data(MAX_FRAME_BYTES);
            co_await daemon.async_read(data, net::use_awaitable);
            if (!daemon.got_text()) throw std::runtime_error("Daemon JSON text required");
            result = parseMessage(beast::buffers_to_string(data.data()));
        } else {
            std::size_t size;
            if (config.managedSocket.empty())
                size = co_await net::async_read_until(daemon.next_layer(), net::dynamic_buffer(buffer, MAX_FRAME_BYTES), '\n', net::use_awaitable);
            else size = co_await net::async_read_until(local, net::dynamic_buffer(buffer, MAX_FRAME_BYTES), '\n', net::use_awaitable);
            result = parseMessage(std::string_view(buffer).substr(0, size));
            buffer.erase(0, size);
        }
        if (!result.is_object() || !result.contains("type") || !result["type"].is_string())
            throw std::runtime_error("Invalid daemon message");
        if (result["type"] != "integration.ping") co_return result;
        send({{"type", "integration.pong"}, {"pingId", result.at("pingId").get<std::string>()}});
    }
}
net::awaitable<void> BrowserIntegration::start() {
    auto resolver = std::make_shared<Tcp::resolver>(daemon.get_executor());
    net::steady_timer handshakeDeadline(daemon.get_executor());
    if (remote || !config.managedSocket.empty()) {
        // Bound the whole startup, including DNS, independently of browser retries.
        handshakeDeadline.expires_after(12s);
        handshakeDeadline.async_wait([resolver, weak = weak_from_this()](boost::system::error_code error) {
            if (error) return;
            resolver->cancel();
            if (auto self = weak.lock()) self->stop("Daemon configuration timed out");
        });
    }
    if (!config.managedSocket.empty()) {
        co_await local.async_connect(Unix::endpoint(config.managedSocket.string()), net::use_awaitable);
    } else {
    const auto* route = remote && config.devRemote && config.devRemote->matches(*remote) ? &*config.devRemote : nullptr;
    // Docker routing can differ from the URL; SNI, hostname checks and Host still use the URL.
    const std::string connectHost = route ? route->connectHost : remote ? remote->host : config.relayHost;
    const std::string connectPort = route ? route->connectPort : remote ? remote->port : std::to_string(config.relayPort);
    const auto addresses = co_await resolver->async_resolve(connectHost, connectPort, net::use_awaitable);
    if (closed) throw std::runtime_error("Daemon connection closed during startup");
    beast::get_lowest_layer(daemon).expires_after(15s);
    co_await beast::get_lowest_layer(daemon).async_connect(addresses, net::use_awaitable);
    auto& tls = daemon.next_layer();
    const auto name = remote ? remote->host.c_str() : "sos-web-relay";
    if (!SSL_set_tlsext_host_name(tls.native_handle(), name))
        throw std::runtime_error("Cannot set TLS identity");
    if (remote) tls.set_verify_callback(ssl::host_name_verification(remote->host));
    co_await tls.async_handshake(ssl::stream_base::client, net::use_awaitable);
    if (remote) {
        beast::get_lowest_layer(daemon).expires_never();
        daemon.set_option(ws::stream_base::timeout{IO_TIMEOUT, 45s, true});
        daemon.read_message_max(MAX_FRAME_BYTES);
        daemon.text(true);
        daemon.set_option(ws::stream_base::decorator([this](ws::request_type& request) {
            request.set(http::field::authorization, "Bearer " + remote->token);
        }));
        const auto authority = remote->host + ':' + remote->port;
        ws::response_type response;
        boost::system::error_code error;
        co_await daemon.async_handshake(response, authority, "/sos", net::redirect_error(net::use_awaitable, error));
        if (error) {
            if (response.result_int() >= 400) std::cerr << "[sos-web] Remote daemon upgrade returned HTTP " << response.result_int() << '\n';
            throw boost::system::system_error(error);
        }
    }
    }
    auto ready = co_await receive();
    if (ready.value("type", "") != "daemon.ready" || ready.value("protocolVersion", 0) != 7)
        throw std::runtime_error("Unsupported daemon handshake: expected protocol 7");
    Json configure{{"type", "integration.configure"}, {"requestId", "bridge:configure"}, {"workspace", remote ? "" : config.workspace},
        {"kind", "web"}, {"implementationSummaries", true}};
    // Older protocol-7 daemons require an explicit mode and do not advertise one.
    if (!ready.contains("info") || !ready.at("info").contains("mode")) configure["mode"] = "sane";
    send(std::move(configure));
    auto configured = co_await receive();
    if (configured.value("type", "") != "integration.configured") throw std::runtime_error("Cannot configure workspace");
    auto configuredInfo = configured.value("info", Json::object());
    if (!configuredInfo.contains("mode") && configured.contains("mode")) configuredInfo["mode"] = configured.at("mode");
    workspace = configured.value("workspace", remote ? "" : config.workspace);
    if (remote) configuredInfo["workspace"] = workspace;
    info = decodeInfo(configuredInfo);
    handshakeDeadline.cancel();
    beast::get_lowest_layer(daemon).expires_never();
    net::co_spawn(daemon.get_executor(), listen(), [self = shared_from_this()](std::exception_ptr) { self->stop("Daemon stream ended or invalid event"); });
}
Json BrowserIntegration::live() const {
    return {{"executing", running}, {"turnRequestId", executionRequest}, {"startedAt", startedAt}, {"permission", forwarded(permission)}, {"question", forwarded(question)},
        {"implementation", forwarded(implementation)},
        {"summary", summary ? Json{{"kind", summary->kind}, {"requestId", summary->requestId}, {"automatic", summary->automatic},
            {"attempt", summary->attempt}, {"limit", summary->limit}} : Json(nullptr)},
        {"retry", retry ? Json{{"attempt", retry->attempt}, {"limit", retry->limit}, {"until", retry->until}} : Json(nullptr)},
        {"providerAuth", providerAuthorization ? Json{{"authId", providerAuthorization->id}, {"url", providerAuthorization->url},
            {"instructions", providerAuthorization->instructions}} : Json(nullptr)},
        {"mcpAuth", mcpAuthorization && !mcpAuthorization->url.empty() ? Json{{"name", mcpAuthorization->name}, {"identity", mcpAuthorization->identity},
            {"url", mcpAuthorization->url}, {"instructions", mcpAuthorization->instructions}} : Json(nullptr)}};
}
Json BrowserIntegration::observe(Json event) {
    const auto kind = event.at("type").get<std::string>();
    if (kind == "auth.started") providerAuthorization = BridgeAuthorization{event.at("authId").get<std::string>(), event.at("url").get<std::string>(), event.value("instructions", "")};
    if (kind == "auth.saved" || kind == "auth.cancelled" || (kind == "request.failed" && event.value("requestId", "") == providerAuthorizationRequest)) providerAuthorization.reset();
    if (kind == "mcp.oauth_started" && mcpAuthorization) {
        mcpAuthorization->url = event.at("url").get<std::string>();
        mcpAuthorization->instructions = event.value("instructions", "");
    }
    if (kind == "mcp.cancelled" || ((kind == "mcp.listed" || kind == "request.failed") && event.value("requestId", "") == mcpAuthorizationRequest)) mcpAuthorization.reset();
    if (event.contains("info")) {
        info = decodeInfo(event.at("info"));
        if (event["info"].is_object() && event["info"].contains("workspace") && event["info"]["workspace"].is_string())
            workspace = event["info"]["workspace"].get<std::string>();
    }
    if (kind == "session.reset" && event.contains("workspace") && event["workspace"].is_string())
        workspace = event["workspace"].get<std::string>();
    if (info.executing || info.autoPlanning) running = true;
    const bool parent = info.implementationView && event.value("sessionId", "") == info.discussionId;
    const auto purpose = event.value("purpose", "page");
    if ((kind == "session.created" || kind == "session.attach_started") && (purpose == "page" || purpose == "navigation") && !parent) {
        if (event.contains("session")) {
            auto next = decodeSession(event.at("session"));
            if (session && session->id != next.id) {
                hasQueuedMessage = false;
                executionRequest.clear();
                implementation.reset(); permission.reset(); question.reset(); summary.reset(); retry.reset();
                running = false;
            }
            session = std::move(next);
        }
    } else if (kind == "worktree.switched" && !session) {
        // A worktree switch before the first send creates an empty conversation.
        // Retain its identity immediately, including if the page closes before history arrives.
        session = decodeSession(Json{{"id", event.at("sessionId").get<std::string>()}});
    } else if (kind == "session.reset" || kind == "provider.selected") {
        hasQueuedMessage = false;
        executionRequest.clear();
        session.reset(); implementation.reset(); permission.reset(); question.reset(); summary.reset(); retry.reset();
        running = false;
    }
    if (kind == "execution.preparing" || kind == "message.accepted" || kind == "session.created") {
        if (event.contains("turnRequestId")) executionRequest = event.at("turnRequestId").get<std::string>();
        if (!running || !startedAt) startedAt = nowMilliseconds();
        running = true; retry.reset();
    }
    if (kind == "message.queued") hasQueuedMessage = !event.contains("queueError");
    if (kind == "message.queue_changed") hasQueuedMessage = event.contains("queued");
    if (kind == "message.unqueued") hasQueuedMessage = false;
    if (kind == "execution.completed" || kind == "execution.failed" || kind == "execution.cancelled" || kind == "message.retracted") {
        if (kind == "message.retracted") { executionRequest.clear(); summary.reset(); }
        hasQueuedMessage = false;
        running = false;
        permission.reset(); question.reset(); retry.reset();
    }
    if (event.contains("continued")) {
        hasQueuedMessage = false;
        executionRequest = event.at("continued").get<std::string>();
        running = true;
        startedAt = nowMilliseconds();
    }
    if (kind == "request.failed" && event.value("requestId", "") == executionRequest)
        running = event.value("code", "") == "send_cooldown" && info.executing;
    if (kind == "request.failed" && summary && event.value("requestId", "") == summary->requestId) summary.reset();
    if (kind == "recap.started" || kind == "compaction.started" || kind == "compaction.progress")
        summary = BridgeSummary{kind == "recap.started" ? "recap" : "compaction", event.value("requestId", ""),
            event.value("automatic", false), event.value("attempt", 1), event.value("limit", 3)};
    if (kind == "recap.completed" || kind == "recap.cancelled" || kind == "compaction.completed" ||
        kind == "compaction.cancelled" || kind == "compaction.failed") summary.reset();
    if (kind == "execution.retry") {
        const auto& value = event.at("retry");
        const auto now = nowMilliseconds();
        retry = BridgeRetry{value.at("attempt").get<int>(), value.at("limit").get<int>(), now + value.at("seconds").get<int>() * 1000};
    }
    if (kind == "permission.requested") permission = decodePrompt(event, "permissionId");
    else if ((kind == "permission.resolved" || kind == "permission.dismissed") && permission &&
             permission->id == event.value("permissionId", "")) permission.reset();
    if (kind == "question.requested" || kind == "bash_prompt.requested") question = decodePrompt(event, "questionId");
    else if ((kind == "question.dismissed" || kind == "question.answered" || kind == "bash_prompt.answered") &&
             question && question->id == event.value("questionId", "")) question.reset();
    if ((kind == "question.answered" || kind == "bash_prompt.answered" || kind == "request.failed") && questionReply &&
        questionReply->first == event.value("requestId", "")) {
        if (kind != "request.failed") {
            // A reloaded browser has no pending request map. Preserve correlation
            // when the acknowledgement arrives after its restored prompt.
            event["questionId"] = questionReply->second;
            if (question && question->id == questionReply->second) question.reset();
        }
        questionReply.reset();
    }
    if (kind == "implementation.updated") {
        implementation = decodeImplementation(event.value("implementation", Json(nullptr)));
        if (implementation && implementation->running) running = true;
    }
    if (kind == "session.attached" && !parent && event.contains("live")) {
        // Keep prompts from a detached turn available across subsequent browser reloads.
        auto& snapshot = event.at("live");
        hasQueuedMessage = snapshot.contains("queued");
        executionRequest = snapshot.value("turnRequestId", "");
        running = snapshot.value("executing", false);
        startedAt = running ? nowMilliseconds() - snapshot.value("elapsed_ms", std::int64_t{0}) : 0;
        snapshot["startedAt"] = startedAt;
        permission.reset(); question.reset();
        if (snapshot.contains("permission") && snapshot.at("permission").is_object()) permission = decodePrompt(snapshot.at("permission"), "permissionId");
        if (snapshot.contains("question") && snapshot.at("question").is_object()) question = decodePrompt(snapshot.at("question"), "questionId");
        implementation = decodeImplementation(snapshot.value("implementation", Json(nullptr)));
    }
    if (kind == "session.attached" && !parent && !restoreRequest.empty() && event.value("requestId", "") == restoreRequest) {
        if (event.contains("live")) event["live"].update(live());
        else event["live"] = live();
    }
    // A manual summary rejects history reads, so restoration waits for it to finish.
    if (restorePending && (!summary || summary->automatic)) restore();
    return event;
}
bool BrowserIntegration::obsoleteTransfer(const Json& event) {
    const auto kind = event.value("type", "");
    const auto id = event.value("requestId", "");
    const bool transfer = kind == "session.attach_started" || kind == "session.history_chunk" || kind == "session.attached" ||
        kind == "btw.started" || kind == "btw.chunk" || kind == "btw.finished";
    if (kind == "session.attach_started" || kind == "btw.started") transfers.insert(id);
    const bool obsolete = transfer && obsoleteTransfers.contains(id);
    if (kind == "session.attached" || kind == "btw.finished" || kind == "request.failed") {
        transfers.erase(id);
        obsoleteTransfers.erase(id);
    }
    return obsolete;
}
net::awaitable<void> BrowserIntegration::listen() {
    while (!closed) {
        auto event = co_await receive();
        // File replies belong exclusively to the waiting navigation or preview, including
        // late replies after a timeout. Never forward bytes into chat or history.
        const auto id = event.value("requestId", "");
        if (id.starts_with("bridge:file:")) {
            if (auto read = fileReads.find(id); read != fileReads.end()) {
                read->second.result = std::move(event);
                read->second.timeout.cancel();
            }
            continue;
        }
        event = observe(std::move(event));
        if (!obsoleteTransfer(event) && browser) browser->send(event.dump());
        // Give the browser writer a turn between buffered history frames.
        co_await net::post(net::use_awaitable);
    }
}
bool BrowserIntegration::servesFiles(std::string_view key) const {
    return browser && browser->active() && !closed && !releasing && !key.empty() && fileKey == key;
}
net::awaitable<Json> BrowserIntegration::fileChunk(const std::string& sessionId, const std::string& path, std::uint64_t offset) {
    if (!session || session->id != sessionId || fileReads.size() >= 4) co_return nullptr;
    const auto id = "bridge:file:" + std::to_string(++nextRead);
    send({{"type", "workspace.file"}, {"requestId", id}, {"sessionId", sessionId}, {"path", path}, {"offset", offset}});
    auto& read = fileReads.emplace(id, FileRead{net::steady_timer(daemon.get_executor(), 15s), {}}).first->second;
    boost::system::error_code error;
    co_await read.timeout.async_wait(net::redirect_error(net::use_awaitable, error));
    auto result = std::move(read.result);
    fileReads.erase(id);
    if (!session || session->id != sessionId || !result.is_object() || result.value("type", "") != "workspace.file_chunk") co_return nullptr;
    co_return result;
}
void BrowserIntegration::send(Json value) {
    if (closed) throw std::runtime_error("Daemon connection lost; request outcome unknown");
    auto text = value.dump();
    if (!remote) text += '\n';
    if (text.size() > MAX_FRAME_BYTES || outgoing.size() >= 32 || queuedBytes + text.size() > MAX_QUEUE_BYTES) {
        stop("Daemon write queue is full");
        throw std::runtime_error("Daemon write queue is full");
    }
    queuedBytes += text.size();
    outgoing.push_back(std::move(text));
    if (writing) return;
    writing = true;
    net::co_spawn(daemon.get_executor(), write(), [self = shared_from_this()](std::exception_ptr error) {
        if (error) self->stop("Daemon write failed");
    });
}
net::awaitable<void> BrowserIntegration::write() {
    while (!outgoing.empty() && !closed) {
        auto text = std::move(outgoing.front());
        outgoing.pop_front();
        queuedBytes -= text.size();
        // A separate timer avoids changing the concurrent TLS read deadline.
        net::steady_timer timer(daemon.get_executor(), IO_TIMEOUT);
        timer.async_wait([weak = weak_from_this()](boost::system::error_code error) {
            if (!error) if (auto self = weak.lock()) self->stop("Daemon write timed out");
        });
        if (remote) co_await daemon.async_write(net::buffer(text), net::use_awaitable);
        else if (!config.managedSocket.empty()) co_await net::async_write(local, net::buffer(text), net::use_awaitable);
        else co_await net::async_write(daemon.next_layer(), net::buffer(text), net::use_awaitable);
        timer.cancel();
    }
    writing = false;
    if (releasing) stop();
}
void BrowserIntegration::attach(std::shared_ptr<Browser> sink) {
    browser = std::move(sink);
    fileKey = boost::uuids::to_string(boost::uuids::random_generator()());
    // The new page never saw the start of transfers already streaming; it receives a fresh snapshot instead.
    obsoleteTransfers = transfers;
    // Reloading the page must not restart a cached cooldown.
    auto current = Json::parse(info.serialized);
    if (current.contains("send_wait_ms")) {
        const auto remaining = info.sendDeadline - std::chrono::steady_clock::now();
        current["send_wait_ms"] = remaining > 0ms ? std::chrono::ceil<std::chrono::milliseconds>(remaining).count() : 0;
    }
    browser->send(Json{{"type", "daemon.ready"}, {"protocolVersion", 7}, {"fileKey", fileKey}, {"info", std::move(current)},
        {"live", live()}, {"session", forwarded(session)}}.dump());
    restorePending = session.has_value();
    if (restorePending && (!summary || summary->automatic)) restore();
}
void BrowserIntegration::restore() {
    restorePending = false;
    if (!session) return;
    restoreRequest = "bridge:restore:" + std::to_string(++restores);
    // History excludes pending input. Reattach to the same live session to get
    // the daemon's authoritative slot without caching image data in the bridge.
    send({{"type", hasQueuedMessage ? "session.attach" : "session.history"}, {"requestId", restoreRequest},
        {"sessionId", session->id}, {"direction", "latest"}});
}
void BrowserIntegration::detach(const std::shared_ptr<Browser>& sink) {
    if (browser == sink) { browser->stop(); browser.reset(); }
    occupied = false;
}
void BrowserIntegration::request(Json value) {
    if (!value.is_object() || !value.contains("type") || !value["type"].is_string() ||
        !value.contains("requestId") || !value["requestId"].is_string()) throw std::invalid_argument("Invalid browser request");
    const auto kind = value["type"].get<std::string>();
    const auto id = value["requestId"].get<std::string>();
    if (id.empty() || id.size() > 128 || id.starts_with("bridge:") || kind.starts_with("integration.") || kind == "workspace.file")
        throw std::invalid_argument("Invalid browser request");
    // Managed web authenticates the portal upstream and filters browser frames
    // there. Local launches and remote web clients have no portal channel.
    if (config.managedSocket.empty() && (kind == "crewmate.webhookProfile" || kind == "navigator.webhookProfile" ||
            kind == "crewmate.ingest" || kind == "navigator.ingest"))
        throw std::invalid_argument("Invalid browser request");
    if (!config.managedSocket.empty() && kind == "auth.start" && value.value("method", "") == "browser")
        throw std::invalid_argument("Use device authorization for a portal daemon");
    if (kind == "message.send" || kind == "dive.decide" || kind == "flow.resume") {
        if (remote) value.erase("workspace");
        else if (!session) value["workspace"] = workspace.empty() ? config.workspace : workspace;
        executionRequest = id;
        startedAt = nowMilliseconds();
        running = true;
    }
    if ((kind == "question.reply" || kind == "question.reject" || kind == "bash_prompt.reply" || kind == "bash_prompt.reject") &&
        value.contains("questionId") && value["questionId"].is_string())
        questionReply = std::pair{id, value["questionId"].get<std::string>()};
    if (kind == "auth.start" || kind == "auth.poll") providerAuthorizationRequest = id;
    if (kind == "mcp.oauth_start") mcpAuthorization = BridgeMcpAuthorization{value.at("name").get<std::string>(), value.at("identity").get<std::string>(), "", ""};
    if (kind == "mcp.oauth_start" || kind == "mcp.oauth_poll") mcpAuthorizationRequest = id;
    send(std::move(value));
}
void BrowserIntegration::release() {
    if (closed || releasing) return;
    releasing = true;
    try { send({{"type", "integration.close"}}); }
    catch (...) { stop(); }
    if (browser) browser->stop();
}
void BrowserIntegration::stop(std::string_view reason) {
    if (closed) return;
    std::cerr << "[sos-web] " << nowMilliseconds() << ' ' << reason << '\n';
    closed = true;
    for (auto& [id, read] : fileReads) read.timeout.cancel();
    close(daemon.next_layer());
    boost::system::error_code ignored;
    local.close(ignored);
    if (browser) browser->stop(reason);
}
}
