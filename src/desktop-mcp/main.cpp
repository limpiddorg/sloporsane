#include "apps.hpp"
#include "catalogue.hpp"
#include "screen.hpp"
#include <openssl/evp.h>
#include <chrono>
#include <cstdlib>
#include <filesystem>
#include <iostream>
#include <stdexcept>
#include <thread>

namespace {
using Json = nlohmann::json;
using Clock = std::chrono::steady_clock;
using namespace std::chrono_literals;
constexpr auto PROTOCOL = "2025-11-25";

void checkpoint() {
    // The daemon must be able to interrupt a batch while the stdio request is pending.
    const auto* runtime = std::getenv("XDG_RUNTIME_DIR");
    if (runtime && std::filesystem::exists(std::filesystem::path(runtime) / "interrupt"))
        throw std::runtime_error("Desktop input interrupted; inspect before continuing");
}

Json waitFor(Screen& screen, const Json& args, uint64_t before) {
    const bool stable = args.value("condition", "stable") == "stable";
    const auto quiet = std::chrono::milliseconds(args.value("stableMs", 400));
    const auto start = Clock::now(), deadline = start + std::chrono::milliseconds(args.value("timeoutMs", 5000));
    auto lastChange = start;
    auto previous = before;
    bool changed = false;
    for (;;) {
        checkpoint();
        screen.refresh();
        const auto current = screen.digest();
        const auto now = Clock::now();
        if (previous != current) {
            changed = true;
            lastChange = now;
            previous = current;
        }
        if (stable ? now - lastChange >= quiet : changed)
            return {{"visualChanged", changed}, {"wait", stable ? "stable" : "changed"},
                    {"elapsedMs", std::chrono::duration_cast<std::chrono::milliseconds>(now - start).count()}};
        if (now >= deadline) throw std::runtime_error(stable ? "Timed out waiting for a stable screen" : "Timed out waiting for a visual change");
        std::this_thread::sleep_until(std::min(deadline, now + 65ms));
    }
}

void inject(Screen& screen, const std::string& name, const Json& args) {
    checkpoint();
    if (name == "key") screen.key(args.at("chord"));
    else if (name == "type") screen.type(args.at("text"));
    else if (name == "move") screen.move(args.at("x"), args.at("y"));
    else if (name == "click") {
        screen.click(args.at("x"), args.at("y"), args.at("button"), args.at("count"));
        // XTEST has acknowledged the press/release pairs. Report them before
        // any waits or later steps can fail, never for wheel or drag input.
        if (std::getenv("SOS_DESKTOP_CLICKS")) {
            Json click{{"x", args.at("x")}, {"y", args.at("y")}, {"count", args.at("count")}};
            std::cout << Json{{"jsonrpc", "2.0"}, {"method", "notifications/sos/desktop/click"},
                              {"params", std::move(click)}}.dump() << std::endl;
        }
    } else if (name == "drag") screen.drag(args.at("x"), args.at("y"), args.at("toX"), args.at("toY"));
    else if (name == "scroll") {
        const int steps = args.at("steps");
        if (!steps) throw std::invalid_argument("Specify nonzero scroll steps");
        screen.click(args.at("x"), args.at("y"), steps > 0 ? 5 : 4, std::abs(steps));
    } else if (name == "clipboard") {
        if ((args.at("action") == "set") != args.contains("text")) throw std::invalid_argument("Only set requires clipboard text");
        screen.clipboard(args.at("action"), args.value("text", ""));
    } else throw std::invalid_argument("Expected one desktop input action");
}

void sequence(Screen& screen, const Json& actions, Json& result) {
    auto& steps = result["steps"] = Json::array();
    for (const auto& action : actions) {
        if (!action.is_object() || action.size() != 1) throw std::invalid_argument("Expected a single key per action");
        const auto name = action.begin().key();
        Json args = action.begin().value();
        if (name == "type" || name == "key") args = Json{{name == "type" ? "text" : "chord", args}};
        if (args.contains("screenshot") || args.contains("waitForStableScreen"))
            throw std::invalid_argument("Set screenshot and waitForStableScreen on the sequence");
        screen.refresh();
        validate(catalogue(screen), name, args);
        inject(screen, name, args);
        steps.push_back({{"step", steps.size() + 1}, {"action", name}, {"injected", true}});
        if (name == "click") result["click"] = {{"x", args.at("x")}, {"y", args.at("y")}};
        std::this_thread::sleep_for(65ms);
    }
}

Json capture(const Screen& screen, const Json& args, Json& result) {
    const auto region = args.value("region", Json::object());
    const auto x = region.value("x", 0), y = region.value("y", 0);
    const auto w = region.value("width", screen.width()), h = region.value("height", screen.height());
    const auto zoom = args.value("zoom", 1);
    if (x + w > screen.width() || y + h > screen.height()) throw std::invalid_argument("Region extends outside desktop");
    if (w * h * zoom * zoom > 1920 * 1200) throw std::invalid_argument("Zoomed region exceeds 2304000 pixels; use a smaller region");
    result["imageWidth"] = w * zoom;
    result["imageHeight"] = h * zoom;
    const bool share = args.value("share", false);
    result["sharing"] = share ? "requested" : "private";
    // Use the hotspot from the exact XFixes sample composited into this PNG.
    std::pair<int, int> cursor;
    const bool showCursor = args.value("showCursor", false);
    auto encoded = screen.screenshot(x, y, w, h, zoom, showCursor ? &cursor : nullptr);
    if (showCursor) result["pointer"] = {{"x", cursor.first}, {"y", cursor.second}};
    if (encoded.size() > 4 * ((5 * 1024 * 1024 + 2) / 3)) throw std::runtime_error("PNG exceeds 5 MiB. Capture a smaller region.");
    if (args.contains("savePath") || args.value("save", false)) {
        if (!args.value("save", true)) throw std::invalid_argument("savePath conflicts with save:false");
        const auto path = args.value("savePath", "desktop-" + std::to_string(Clock::now().time_since_epoch().count()) + ".png");
        std::vector<unsigned char> png(encoded.size() / 4 * 3);
        const int length = EVP_DecodeBlock(png.data(), reinterpret_cast<const unsigned char*>(encoded.data()), encoded.size());
        if (length < 3) throw std::runtime_error("Cannot decode PNG");
        png.resize(length - (encoded.ends_with("==") ? 2 : encoded.ends_with("=") ? 1 : 0));
        result.update(Apps::savePng(path, png, share));
    }
    return {{"type", "image"}, {"mimeType", "image/png"}, {"data", std::move(encoded)}};
}

Json call(Screen& screen, Apps& apps, const Json& params) {
    const auto name = params.at("name").get<std::string>();
    const auto args = params.value("arguments", Json::object());
    screen.refresh();
    validate(catalogue(screen), name, args);
    Json result = Json::object();
    Json content = Json::array();
    try {
        if (name == "record") result = apps.record(args);
        else if (name == "windows") result = apps.windows(args);
        else if (name == "launch") result = apps.launch(args);
        else if (name == "wait") result = waitFor(screen, args, screen.digest());
        else if (name != "status" && name != "screenshot") {
            const auto before = screen.digest();
            result["applicationSuccess"] = "unknown";
            if (name == "actions") sequence(screen, args.at("actions"), result);
            else {
                inject(screen, name, args);
                result["injected"] = true;
                if (name == "click") result["click"] = {{"x", args.at("x")}, {"y", args.at("y")}};
            }
            if (args.value("waitForStableScreen", false)) result.update(waitFor(screen, args, before));
            else {
                std::this_thread::sleep_for(45ms);
                screen.refresh();
                result["visualChanged"] = before != screen.digest();
            }
        }
        screen.refresh();
        result.update(apps.status());
        const auto [x, y] = screen.pointer();
        result.update({{"active", true}, {"width", screen.width()}, {"height", screen.height()}, {"pointer", {{"x", x}, {"y", y}}}});
        if (name == "screenshot" || args.value("screenshot", false)) content.push_back(capture(screen, args, result));
    } catch (const std::exception& error) {
        if (result.contains("steps") && result.at("steps").size() < args.at("actions").size())
            result["failedStep"] = result.at("steps").size() + 1;
        result["error"] = error.what();
        if (args.value("share", false)) result["sharing"] = "failed";
    }
    content.push_back({{"type", "text"}, {"text", result.dump(-1, ' ', false, Json::error_handler_t::replace)}});
    return {{"isError", result.contains("error")}, {"content", std::move(content)}, {"structuredContent", std::move(result)}};
}

void serve(Screen& screen) {
    Apps apps(screen);
    bool initialized = false, ready = false;
    for (std::string line; std::getline(std::cin, line);) {
        const auto request = Json::parse(line, nullptr, false);
        if (!request.is_object() || !request.contains("jsonrpc") || request.at("jsonrpc") != "2.0" ||
            !request.contains("method") || !request.at("method").is_string()) {
            std::cout << Json{{"jsonrpc", "2.0"}, {"id", nullptr}, {"error", {{"code", request.is_discarded() ? -32700 : -32600},
                               {"message", "Malformed JSON-RPC request"}}}}.dump() << std::endl;
            continue;
        }
        const auto& method = request.at("method");
        if (!request.contains("id")) {
            if (initialized && method == "notifications/initialized") ready = true;
            continue;
        }
        Json response{{"jsonrpc", "2.0"}, {"id", request.at("id")}};
        if (method == "initialize" && !initialized) {
            response["result"] = {{"protocolVersion", PROTOCOL}, {"capabilities", {{"tools", Json::object()}}},
                                  {"serverInfo", {{"name", "sos-desktop"}, {"version", "2"}}}};
            initialized = true;
        } else if (method == "ping") response["result"] = Json::object();
        else if (!ready) response["error"] = {{"code", -32600}, {"message", "Initialize the MCP session first"}};
        else if (method == "tools/list") {
            screen.refresh();
            response["result"] = {{"tools", catalogue(screen)}};
        } else if (method == "tools/call") {
            try {
                response["result"] = call(screen, apps, request.at("params"));
            } catch (const std::exception& error) {
                response["result"] = {{"isError", true}, {"content", Json::array({{{"type", "text"}, {"text", error.what()}}})}};
            }
        } else response["error"] = {{"code", -32601}, {"message", "Unsupported method"}};
        std::cout << response.dump(-1, ' ', false, Json::error_handler_t::replace) << std::endl;
    }
}
}

int main() {
    try {
        Screen screen;
        serve(screen);
    } catch (const std::exception& error) {
        std::cerr << error.what() << '\n';
        return 1;
    }
}
