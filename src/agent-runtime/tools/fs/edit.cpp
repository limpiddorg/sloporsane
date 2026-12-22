#include "edit.hpp"
#include "batch_mutation.hpp"
#include "common.hpp"
#include "hashline.hpp"
#include "read.hpp"
#include "version.hpp"

#include <algorithm>
#include <stdexcept>

namespace {
namespace fs = std::filesystem;
using namespace fs_tools;
using nlohmann::json;

struct Preview {
    std::string positions;
    std::size_t first = 0;
    std::size_t count = 0;

    void changed(std::size_t line, std::size_t added) {
        if (!count) first = line;
        if (++count > 8) return;
        positions += count == 1 ? " " : ", ";
        if (!added) positions += "cut at ";
        positions += std::to_string(line);
        if (added > 1) positions += ":" + std::to_string(line + added - 1);
    }

    std::string describe(std::string_view text) const {
        if (!count) return {};
        std::string result = positions;
        if (count > 8) result += ", ... (" + std::to_string(count) + " changes)";
        if (text.starts_with("\xef\xbb\xbf")) text.remove_prefix(3);
        if (text.empty()) return result + " (empty file)";
        for (std::size_t line = 1; !text.empty(); ++line) {
            const auto end = text.find('\n');
            auto content = text.substr(0, end);
            if (content.ends_with('\r')) content.remove_suffix(1);
            if (line + 1 >= first) {
                result += '\n' + std::to_string(line) + ": ";
                std::size_t bytes = std::min<std::size_t>(content.size(), 180);
                if (bytes < content.size()) {
                    while (bytes && (static_cast<unsigned char>(content[bytes]) & 0xc0) == 0x80) --bytes;
                    result += std::string(content.substr(0, bytes)) + "... (line truncated)";
                } else result += content;
            }
            if (end == text.npos) break;
            text.remove_prefix(end + 1);
            if (line >= first + 1) {
                if (!text.empty()) result += "\n... (excerpt truncated)";
                break;
            }
        }
        return result;
    }
};

std::string literalEdit(std::string_view body, const EditSection& section, Preview& preview,
                        const ToolContext& context) {
    const auto& [from, to] = *section.replaceAll;
    std::string result;
    std::size_t line = 1;
    const auto added = std::ranges::count(to, '\n');
    for (auto match = body.find(from); match != body.npos; match = body.find(from)) {
        checkpoint(context);
        const auto prefix = body.substr(0, match);
        line += std::ranges::count(prefix, '\n');
        preview.changed(line, added + 1);
        line += added;
        result += prefix;
        result += to;
        body.remove_prefix(match + from.size());
    }
    if (!preview.count) throw std::runtime_error("REPLACE_ALL found no matches in " + section.path);
    result += body;
    return result;
}

// Copy untouched intervals byte for byte, including mixed line endings. Only
// supplied lines and a new separator at an unterminated EOF need formatting.
std::string lineEdits(std::string_view body, const EditSection& section, Preview& preview,
                      const ToolContext& context) {
    const std::string_view eol = body.contains("\r\n") ? "\r\n" : "\n";
    std::vector<std::size_t> offsets{0};
    while (offsets.back() < body.size()) {
        const auto end = body.find('\n', offsets.back());
        offsets.push_back(end == body.npos ? body.size() : end + 1);
    }
    const auto size = offsets.size() - 1;
    std::size_t cursor = 0, nextLine = 1;
    std::string result;
    for (const auto& change : section.edits) {
        checkpoint(context);
        if (change.end > size || (change.before && size && change.begin == size))
            throw std::out_of_range("Edit outside " + section.path + " (" + std::to_string(size) + " lines)");
        result += body.substr(offsets[cursor], offsets[change.begin] - offsets[cursor]);
        nextLine += change.begin - cursor;
        if (!result.empty() && !result.ends_with('\n')) result += eol;
        if (section.type != "add" || !change.lines.empty()) preview.changed(nextLine, change.lines.size());
        for (const auto& line : change.lines) {
            result += line;
            result += eol;
        }
        nextLine += change.lines.size();
        cursor = change.end;
    }
    result += body.substr(offsets[cursor]);
    if (!body.empty() && !body.ends_with('\n') && result.ends_with('\n')) {
        // A final empty line cannot be represented without its terminator.
        const auto end = result.size() - (result.ends_with("\r\n") ? 2 : 1);
        if (end && result[end - 1] != '\n') result.resize(end);
    }
    return result;
}

std::string changedText(const std::string& before, const EditSection& section, Preview& preview,
                        const ToolContext& context) {
    if (section.type == "move" && !section.replaceAll && section.edits.empty()) return before;
    std::string_view body = before;
    const bool bom = body.starts_with("\xef\xbb\xbf");
    if (bom) body.remove_prefix(3);
    auto after = section.replaceAll ? literalEdit(body, section, preview, context) : lineEdits(body, section, preview, context);
    if (bom) after.insert(0, "\xef\xbb\xbf");
    if (after == before && section.type != "add") throw std::runtime_error("No changes to " + section.path);
    return after;
}

struct CheckedPath {
    fs::path path;
    fs::path actual;
};

CheckedPath authorize(const ToolContext& context, const std::string& name) {
    const auto path = resolve(context, name);
    const auto actual = fs::weakly_canonical(path);
    checkExternal(context, actual);
    return {path, actual};
}
}

ToolDefinition EditTool::getDefinition() const {
    return fs_tools::withExplanation({"edit", R"(Edit one or more text files in one batch. Read the actual lines to change first (a signature alone is not enough). Copy each [path#VERSION] from read, verified grep or the last edit. On conflict read affected areas again; never guess a version or shift coordinates. Example:
[src/a.cpp#0123456789ABCDEF0123456789ABCDEF]
PUT 4:6
+return true;
CUT 12
AFTER 18
+// done
[new file]
ADD
+first line
One section per file. Use LF-separated commands, no blank separators. All lines are 1-based in the ORIGINAL file. PUT N or N:M replaces inclusive lines; CUT N or N:M removes them. BEFORE N or AFTER N inserts (BEFORE 1 for an empty file). Do not overlap or share a start boundary. Prefix every supplied line with + (alone for blank, ++ for leading +). Preserve final newline; empty files and ADD use LF. ADD alone creates an empty file. Paths are literal inside brackets; the final # and 32 uppercase hex digits are the version. DELETE alone removes a versioned file. MOVE destination may accompany line changes. ADD and MOVE destinations must not exist. Instead of line changes use REPLACE_ALL ["literal","replacement"] (two JSON strings, nonempty search).)",
        {{"type", "object"}, {"properties", {{"edits", {{"type", "string"}, {"minLength", 1}}}}},
            {"required", {"edits"}}, {"additionalProperties", false}}}, explained);
}

ToolResult EditTool::execute(const nlohmann::json& arguments, const ToolContext& context) const {
    const auto reason = explanation(arguments, explained);
    if (!arguments.contains("edits") || !arguments.at("edits").is_string() ||
        arguments.size() != (explained ? 2 : 1))
        throw std::invalid_argument("Expected one edits string and, during Implement, an explanation");
    checkpoint(context);
    const auto sections = parseEdits(arguments.at("edits").get_ref<const std::string&>());
    std::vector<CheckedPath> checked;
    for (const auto& section : sections) {
        checked.push_back(authorize(context, section.path));
        if (!section.movePath.empty()) checked.push_back(authorize(context, section.movePath));
    }
    std::unique_lock lock(mutationMutex());
    std::vector<fs::path> affected;
    std::vector<std::string> patterns;
    const auto checkPaths = [&] {
        for (const auto& [path, actual] : checked) {
            if (fs::weakly_canonical(path) != actual)
                throw std::runtime_error("Path changed during permission request: " + path.string() + ". Read again.");
        }
    };
    checkPaths();
    for (const auto& [path, actual] : checked) {
        affected.push_back(path);
        patterns.push_back(relative(context, path));
    }

    std::vector<BatchChange> changes;
    json files = json::array();
    std::string totalDiff, output;
    std::size_t pathIndex = 0;
    const std::string empty;
    for (const auto& section : sections) {
        checkpoint(context);
        BatchChange change{affected[pathIndex++]};
        if (!section.movePath.empty()) change.moveTo = affected[pathIndex++];
        const auto& target = change.moveTo ? *change.moveTo : change.path;
        if (section.type != "add") {
            change.before = readText(change.path);
            const auto actual = contentVersion(*change.before);
            if (section.version != actual)
                throw std::runtime_error("Version conflict in " + section.path + ": expected " + section.version +
                    ", found " + actual + ". Read affected lines again. No files were modified.");
            if (!isTextSample(change.path, change.before->substr(0, 4096)) || !editableText(*change.before))
                throw std::runtime_error("Cannot edit binary or non-UTF-8 file: " + section.path);
        }
        const auto& before = change.before ? *change.before : empty;
        if (section.type == "delete") output += "Deleted " + section.path + '\n';
        else {
            Preview preview;
            change.after = changedText(before, section, preview, context);
            const auto& name = change.moveTo ? section.movePath : section.path;
            if (change.moveTo) output += "Moved " + section.path + " to ";
            else output += section.type == "add" ? "Added " : "Updated ";
            output += "[" + name + "#" + contentVersion(*change.after) + "]" + preview.describe(*change.after) + '\n';
        }
        auto patch = diff(change.path, before, change.after ? *change.after : empty);
        totalDiff += patch;
        files.push_back({{"filePath", change.path.string()}, {"relativePath", relative(context, target)},
            {"movePath", target.string()}, {"type", section.type}, {"patch", std::move(patch)}});
        changes.push_back(std::move(change));
    }
    const auto batch = prepareBatch(std::move(changes), context);
    json metadata{{"files", std::move(files)}, {"diff", std::move(totalDiff)}};
    if (sections.size() == 1) {
        metadata["filepath"] = affected.back().string();
        metadata["exists"] = sections.front().type != "add";
    }
    lock.unlock();
    context.ask({"edit", patterns, {"*"}, metadata});
    lock.lock();
    checkpoint(context);
    checkPaths();
    batch.revalidate(context);
    mutate(context, affected, [&] { batch.apply(context); }, reason);
    return {sections.size() == 1 ? patterns.back() : std::to_string(sections.size()) + " files",
            std::move(output), std::move(metadata), {}};
}
