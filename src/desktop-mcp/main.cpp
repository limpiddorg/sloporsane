#include "screen.hpp"
#include <nlohmann/json.hpp>
#include <algorithm>
#include <iostream>
#include <stdexcept>

namespace {
using Json = nlohmann::json;
constexpr auto PROTOCOL = "2025-11-25";

Json integer(int min, int max) {
    return {{"type", "integer"}, {"minimum", min}, {"maximum", max}};
}

Json catalogue(const Screen& screen) {
    Json tools = Json::array();
    const auto add = [&](const char* name, const char* description, const Json& properties, bool readOnly = false) {
        Json required = Json::array();
        for (const auto& [key, _] : properties.items()) required.push_back(key);
        tools.push_back({{"name", name}, {"description", description}, {"annotations", {{"readOnlyHint", readOnly}}},
            {"inputSchema", {{"type", "object"}, {"properties", properties}, {"required", required}, {"additionalProperties", false}}}});
    };
    const auto x = integer(0, screen.width() - 1), y = integer(0, screen.height() - 1);
    add("screenshot", "Capture the current desktop at 1:1 pixel resolution. Origin is top left.", Json::object(), true);
    add("move", "Move the mouse to a pixel.", {{"x", x}, {"y", y}});
    add("click", "Click at a pixel. Button: 1 left, 2 middle, 3 right. Count: 1 single, 2 double.",
        {{"x", x}, {"y", y}, {"button", integer(1, 3)}, {"count", integer(1, 2)}});
    add("drag", "Drag with the left button from (x,y) to (toX,toY).", {{"x", x}, {"y", y}, {"toX", x}, {"toY", y}});
    add("scroll", "Scroll at a pixel. Positive steps move down, negative up.", {{"x", x}, {"y", y}, {"steps", integer(-20, 20)}});
    add("key", "Press a case-sensitive X11 key or chord: Return, Escape, Tab, Ctrl+l, Alt+F4, Shift+Tab.",
        {{"chord", {{"type", "string"}, {"minLength", 1}, {"maxLength", 64}}}});
    add("type", "Type printable ASCII in the focused window. Does not press Return. Never type secrets.",
        {{"text", {{"type", "string"}, {"minLength", 1}, {"maxLength", 512}}}});
    return tools;
}

void validate(const Json& properties, const Json& args) {
    if (!args.is_object() || args.size() != properties.size()) throw std::invalid_argument("Unexpected arguments");
    for (const auto& [name, schema] : properties.items()) {
        const auto& value = args.at(name);
        if (schema.at("type") == "integer") {
            if (!value.is_number_integer() || (value.is_number_unsigned() && value.get<uint64_t>() > INT32_MAX) ||
                value < schema.at("minimum") || value > schema.at("maximum"))
                throw std::invalid_argument("Invalid coordinate or input range: " + name);
        } else {
            const auto& text = value.get_ref<const std::string&>();
            if (text.empty() || text.size() > schema.at("maxLength").get<size_t>() || text.contains('\0'))
                throw std::invalid_argument("Invalid input: " + name);
        }
    }
}

Json call(Screen& screen, const Json& tools, const Json& params) {
    const auto name = params.at("name").get<std::string>();
    const auto args = params.value("arguments", Json::object());
    const auto tool = std::find_if(tools.begin(), tools.end(), [&](const Json& t) { return t.at("name") == name; });
    if (tool == tools.end()) throw std::invalid_argument("Unknown desktop tool");
    validate(tool->at("inputSchema").at("properties"), args);
    if (name == "screenshot") return {{"type", "image"}, {"mimeType", "image/png"}, {"data", screen.screenshot()}};
    if (name == "key") screen.key(args.at("chord"));
    if (name == "type") screen.type(args.at("text"));
    if (name == "move") screen.move(args.at("x"), args.at("y"));
    if (name == "click") screen.click(args.at("x"), args.at("y"), args.at("button"), args.at("count"));
    if (name == "drag") screen.drag(args.at("x"), args.at("y"), args.at("toX"), args.at("toY"));
    if (name == "scroll") {
        const int steps = args.at("steps");
        if (!steps) throw std::invalid_argument("Specify nonzero scroll steps");
        screen.click(args.at("x"), args.at("y"), steps > 0 ? 5 : 4, std::abs(steps));
    }
    return {{"type", "text"}, {"text", "Input sent"}};
}

void serve(Screen& screen) {
    const auto tools = catalogue(screen);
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
                                  {"serverInfo", {{"name", "sos-desktop"}, {"version", "1"}}}};
            initialized = true;
        } else if (method == "ping") response["result"] = Json::object();
        else if (!ready) response["error"] = {{"code", -32600}, {"message", "Initialize the MCP session first"}};
        else if (method == "tools/list") response["result"] = {{"tools", tools}};
        else if (method == "tools/call") {
            try {
                response["result"] = {{"content", Json::array({call(screen, tools, request.at("params"))})}};
            } catch (const std::exception& error) {
                response["result"] = {{"isError", true}, {"content", Json::array({{{"type", "text"}, {"text", error.what()}}})}};
            }
        } else response["error"] = {{"code", -32601}, {"message", "Unsupported method"}};
        std::cout << response.dump() << std::endl;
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
