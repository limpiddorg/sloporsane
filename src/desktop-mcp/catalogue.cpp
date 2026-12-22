#include "catalogue.hpp"
#include "screen.hpp"
#include <algorithm>

namespace {
using Json = nlohmann::json;
Json integer(int min, int max) {
    return {{"type", "integer"}, {"minimum", min}, {"maximum", max}};
}
Json text(int limit) {
    return {{"type", "string"}, {"minLength", 1}, {"maxLength", limit}};
}
Json choice(Json values) {
    return {{"type", "string"}, {"enum", std::move(values)}};
}
Json object(Json properties, Json required) {
    return {{"type", "object"}, {"properties", std::move(properties)}, {"required", std::move(required)}, {"additionalProperties", false}};
}
void check(const Json& schema, const Json& value, const std::string& field) {
    const auto& type = schema.at("type");
    if (type == "object" && value.is_object()) {
        const auto& properties = schema.at("properties");
        for (const auto& key : schema.at("required"))
            if (!value.contains(key.get<std::string>())) throw std::invalid_argument("Missing argument: " + key.get<std::string>());
        for (const auto& [key, arg] : value.items()) {
            if (!properties.contains(key)) throw std::invalid_argument("Unexpected argument: " + key);
            check(properties.at(key), arg, key);
        }
        return;
    }
    if (type == "boolean" && value.is_boolean()) return;
    if (type == "integer" && value.is_number_integer() && (!value.is_number_unsigned() || value.get<uint64_t>() <= INT32_MAX) &&
        value >= schema.at("minimum") && value <= schema.at("maximum")) return;
    if (type == "string" && value.is_string()) {
        const auto& s = value.get_ref<const std::string&>();
        if (!s.empty() && !s.contains('\0') && s.size() <= schema.value("maxLength", 65536u) &&
            (!schema.contains("enum") || std::ranges::find(schema.at("enum"), value) != schema.at("enum").end())) return;
    }
    // Validate individual steps immediately before dispatch, so errors carry the step number.
    if (type == "array" && value.is_array() && !value.empty() && value.size() <= schema.at("maxItems").get<size_t>()) return;
    throw std::invalid_argument("Invalid desktop argument or range: " + field);
}
}

Json catalogue(const Screen& screen) {
    Json tools = Json::array();
    const Json flag{{"type", "boolean"}};
    const Json none = Json::array();
    const auto add = [&](const char* name, const char* description, Json properties, Json required, bool readOnly = false) {
        tools.push_back({{"name", name}, {"description", description}, {"annotations", {{"readOnlyHint", readOnly}}},
            {"inputSchema", object(std::move(properties), std::move(required))}});
    };
    const auto x = integer(0, screen.width() - 1), y = integer(0, screen.height() - 1);
    const auto w = integer(1, screen.width()), h = integer(1, screen.height());
    const auto region = object({{"x", x}, {"y", y}, {"width", w}, {"height", h}}, {"x", "y", "width", "height"});
    add("screenshot", "Private PNG by default. Top-left desktop pixels. For close-ups set region and zoom (1-4). savePath implies save, new relative workspace .png only. share explicitly attaches to this SOS conversation; never share secrets. Do not link a shared screenshot again. Mention the saved path as plain text if useful.",
        {{"region", region}, {"zoom", integer(1, 4)}, {"showCursor", flag}, {"save", flag}, {"savePath", text(4096)}, {"share", flag}}, none, true);
    add("status", "Inspect actual desktop size, active window, pointer, applications and recording.", Json::object(), none, true);
    add("launch", "Open one application or one HTTP(S) URL. Verify the resulting window.",
        {{"app", choice({"browser", "files", "editor", "images", "pdf", "terminal"})}, {"url", text(4096)}}, none);
    add("windows", "List windows or focus, move (x,y) or resize (width,height) by numeric id.",
        {{"action", choice({"list", "focus", "move", "resize"})}, {"id", integer(1, INT32_MAX)}, {"x", x}, {"y", y}, {"width", w}, {"height", h}}, {"action"});
    add("record", "Only on explicit request. Start with format mp4 or gif; stop with a new relative workspace savePath, or cancel to discard. Never record secrets. No automatic sharing.",
        {{"action", choice({"start", "stop", "cancel"})}, {"format", choice({"mp4", "gif"})}, {"savePath", text(4096)}}, {"action"});
    const auto timeout = integer(100, 30000), stable = integer(100, 5000);
    add("wait", "Wait for a pixel change or stable screen (default stableMs 400, timeoutMs 5000). A timeout is not application success.",
        {{"condition", choice({"change", "stable"})}, {"timeoutMs", timeout}, {"stableMs", stable}, {"screenshot", flag}}, {"condition"}, true);
    Json variants = Json::array();
    const auto input = [&](const char* name, const char* description, Json fields, Json required) {
        Json payload = object(fields, required);
        if (std::string_view(name) == "key") payload = fields.at("chord");
        if (std::string_view(name) == "type") payload = fields.at("text");
        variants.push_back(object({{name, payload}}, {name}));
        fields["screenshot"] = flag;
        fields["waitForStableScreen"] = flag;
        add(name, description, std::move(fields), std::move(required));
    };
    input("move", "Move the mouse to a pixel.", {{"x", x}, {"y", y}}, {"x", "y"});
    input("click", "Button: 1 left, 2 middle, 3 right. Count: 1 single, 2 double.",
        {{"x", x}, {"y", y}, {"button", integer(1, 3)}, {"count", integer(1, 2)}}, {"x", "y", "button", "count"});
    input("drag", "Drag with the left button.", {{"x", x}, {"y", y}, {"toX", x}, {"toY", y}}, {"x", "y", "toX", "toY"});
    input("scroll", "Positive steps move down, negative up.", {{"x", x}, {"y", y}, {"steps", integer(-20, 20)}}, {"x", "y", "steps"});
    input("key", "Press a case-sensitive X11 chord: Return, Escape, Tab, Ctrl+l, Alt+F4, Shift+Tab.", {{"chord", text(64)}}, {"chord"});
    input("type", "Enter UTF-8 (up to 65536 bytes), using paste for complex text. Does not press Return. Beware multiline terminal paste. Never enter secrets.", {{"text", text(65536)}}, {"text"});
    input("clipboard", "Native clipboard: copy selection, set text, paste without Return or clear. Never use secrets; contents are not returned.",
        {{"action", choice({"copy", "set", "paste", "clear"})}, {"text", text(65536)}}, {"action"});
    add("actions", "Ordered input, e.g. [{\"key\":\"Ctrl+t\"},{\"type\":\"https://example.org\"},{\"key\":\"Return\"}]. Stops on first error; never replay without inspection. Injection and screen changes do not prove application success. Never enter secrets.",
        {{"actions", {{"type", "array"}, {"minItems", 1}, {"maxItems", 32}, {"items", {{"oneOf", variants}}}}},
         {"waitForStableScreen", flag}, {"timeoutMs", timeout}, {"stableMs", stable}, {"screenshot", flag}}, {"actions"});
    return tools;
}

void validate(const Json& tools, const std::string& name, const Json& args) {
    for (const auto& tool : tools) if (tool.at("name") == name)
        return check(tool.at("inputSchema"), args, name);
    throw std::invalid_argument("Unknown desktop tool");
}
