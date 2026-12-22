#ifndef SOS_HASHLINE_HPP
#define SOS_HASHLINE_HPP

#include <nlohmann/json.hpp>
#include <optional>
#include <string>
#include <vector>

namespace fs_tools {
// Half-open, zero-based boundaries in the original file. An empty interval
// denotes an insertion, an empty payload a cut.
struct LineEdit {
    std::size_t begin;
    std::size_t end;
    std::vector<std::string> lines;
    bool before = false;
};

struct EditSection {
    std::string path;
    std::string version;
    std::string type;
    std::string movePath;
    std::vector<LineEdit> edits;
    std::optional<std::pair<std::string, std::string>> replaceAll;
};

std::vector<EditSection> parseEdits(const std::string& edits);
// Display projection only. Never used to authorize or execute a call.
nlohmann::json editFileArguments(const nlohmann::json& arguments);
}

#endif // SOS_HASHLINE_HPP
