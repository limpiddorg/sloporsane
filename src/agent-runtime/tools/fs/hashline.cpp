#include "hashline.hpp"
#include "common.hpp"

#include <algorithm>
#include <charconv>
#include <stdexcept>

namespace fs_tools {
namespace {
using nlohmann::json;

std::size_t coordinate(std::string_view text) {
    std::size_t n = 0;
    const auto [end, error] = std::from_chars(text.data(), text.data() + text.size(), n);
    if (error != std::errc{} || end != text.data() + text.size() || n == 0)
        throw std::invalid_argument("Expected a positive line number: " + std::string(text));
    return n;
}

LineEdit interval(std::string_view command) {
    const auto space = command.find(' ');
    const auto verb = command.substr(0, space);
    if (space == command.npos || (verb != "PUT" && verb != "CUT" && verb != "BEFORE" && verb != "AFTER"))
        throw std::invalid_argument("Unknown edit command: " + std::string(command));
    const auto range = command.substr(space + 1);
    const auto colon = range.find(':');
    const auto first = coordinate(range.substr(0, colon));
    if (verb == "BEFORE" || verb == "AFTER") {
        if (colon != range.npos) throw std::invalid_argument("Insertions take one line number");
        const auto boundary = verb == "BEFORE" ? first - 1 : first;
        return {boundary, boundary, {}, verb == "BEFORE"};
    }
    const auto last = colon == range.npos ? first : coordinate(range.substr(colon + 1));
    if (last < first) throw std::invalid_argument("Reversed edit range");
    return {first - 1, last, {}};
}

std::vector<std::string> payload(const std::vector<std::string>& input, std::size_t& i) {
    std::vector<std::string> result;
    while (i < input.size() && input[i].starts_with('+')) result.push_back(input[i++].substr(1));
    return result;
}

void parseCommand(EditSection& section, const std::vector<std::string>& input, std::size_t& i) {
    const auto& command = input[i++];
    if (command.starts_with("MOVE ")) {
        if (!section.movePath.empty() || command.size() == 5) throw std::invalid_argument("Expected one MOVE destination");
        section.type = "move";
        section.movePath = command.substr(5);
    } else if (command.starts_with("REPLACE_ALL ")) {
        const auto pair = json::parse(command.substr(12), nullptr, false);
        if (section.replaceAll || !pair.is_array() || pair.size() != 2 || !pair[0].is_string() || !pair[1].is_string())
            throw std::invalid_argument("Expected one REPLACE_ALL [\"literal\",\"replacement\"]");
        auto [from, to] = pair.get<std::pair<std::string, std::string>>();
        if (from.empty() || from == to || from.contains('\0') || to.contains('\0'))
            throw std::invalid_argument("REPLACE_ALL needs a nonempty literal, a different replacement and no null bytes");
        section.replaceAll.emplace(std::move(from), std::move(to));
    } else {
        auto change = interval(command);
        if (!command.starts_with("CUT ")) {
            change.lines = payload(input, i);
            if (change.lines.empty()) throw std::invalid_argument("Expected + lines after " + command);
        }
        section.edits.push_back(std::move(change));
    }
}

EditSection parseSection(const std::vector<std::string>& input, std::size_t& i) {
    const auto& header = input[i++];
    if (!header.starts_with('[') || !header.ends_with(']') || header.size() < 3 || i == input.size())
        throw std::invalid_argument("Expected [path#VERSION] and commands, or [path] and ADD");
    EditSection section;
    section.path = header.substr(1, header.size() - 2);
    const auto hash = section.path.rfind('#');
    const bool tagged = hash != std::string::npos && section.path.size() - hash == 33 &&
        section.path.find_first_not_of("0123456789ABCDEF", hash + 1) == std::string::npos;
    if (input[i] == "ADD") {
        if (tagged) throw std::invalid_argument("ADD must not have a version");
        ++i;
        section.type = "add";
        section.edits.push_back({0, 0, payload(input, i)});
        return section;
    }
    if (!tagged || hash == 0) throw std::invalid_argument("Read the file and copy its [path#VERSION] header: " + header);
    section.version = section.path.substr(hash + 1);
    section.path.resize(hash);
    if (input[i] == "DELETE") {
        ++i;
        section.type = "delete";
        return section;
    }
    section.type = "update";
    if (input[i].starts_with('[')) throw std::invalid_argument("Empty edit section: " + header);
    while (i < input.size() && !input[i].starts_with('[')) parseCommand(section, input, i);
    if (section.replaceAll && !section.edits.empty()) throw std::invalid_argument("Cannot mix REPLACE_ALL and line edits");
    std::ranges::sort(section.edits, {}, &LineEdit::begin);
    for (std::size_t j = 1; j < section.edits.size(); ++j) {
        const auto& previous = section.edits[j - 1];
        const auto start = section.edits[j].begin;
        if (start == previous.begin || start < previous.end)
            throw std::invalid_argument("Overlapping edits in " + section.path);
    }
    return section;
}
}

std::vector<EditSection> parseEdits(const std::string& edits) {
    const auto normalized = normalizeLines(edits);
    if (normalized.contains('\r')) throw std::invalid_argument("Use LF or CRLF command separators");
    const auto input = lines(normalized);
    if (input.empty() || edits.contains('\0')) throw std::invalid_argument("Expected nonempty edits without null bytes");
    std::vector<EditSection> sections;
    for (std::size_t i = 0; i < input.size();) {
        sections.push_back(parseSection(input, i));
    }
    return sections;
}

nlohmann::json editFileArguments(const nlohmann::json& arguments) {
    json files = json::array();
    if (const auto it = arguments.find("edits"); it != arguments.end()) {
        if (!it->is_string()) return json::object();
        try {
            for (const auto& section : parseEdits(it->get_ref<const std::string&>())) {
                json file{{"filePath", section.path}, {"type", section.type}};
                if (!section.movePath.empty()) file["movePath"] = section.movePath;
                files.push_back(std::move(file));
            }
        } catch (const std::invalid_argument&) { return json::object(); }
    } else if (arguments.contains("files") && arguments.at("files").is_array()) {
        for (const auto& item : arguments.at("files")) {
            if (!item.contains("filePath") || !item.at("filePath").is_string()) continue;
            json file{{"filePath", item.at("filePath")}};
            for (const auto* key : {"type", "movePath"})
                if (item.contains(key) && item.at(key).is_string()) file[key] = item.at(key);
            files.push_back(std::move(file));
        }
    }
    json paths = json::array();
    for (const auto& file : files) paths.push_back(file.at(file.contains("movePath") ? "movePath" : "filePath"));
    if (paths.empty() && arguments.contains("filePaths") && arguments.at("filePaths").is_array())
        for (const auto& path : arguments.at("filePaths")) if (path.is_string()) paths.push_back(path);
    if (paths.empty()) return json::object();
    json result{{"filePaths", paths}};
    if (!files.empty()) result["files"] = std::move(files);
    if (paths.size() == 1) result["filePath"] = paths[0];
    return result;
}
}
