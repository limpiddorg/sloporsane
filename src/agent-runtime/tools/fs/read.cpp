#include "read.hpp"
#include "common.hpp"
#include "version.hpp"
#include "outline.hpp"

#include <algorithm>
#include <array>
#include <cctype>
#include <fstream>
#include <limits>
#include <set>
#include <stdexcept>

namespace {
namespace fs = std::filesystem;
using nlohmann::json;

constexpr std::size_t DEFAULT_READ_LIMIT = 2000;
constexpr std::size_t MAX_LINE_LENGTH = 2000;
constexpr std::size_t MAX_BYTES = 50 * 1024;
constexpr std::size_t SAMPLE_BYTES = 4096;

using fs_tools::checkpoint;

std::size_t number(const json& value, const char* field) {
    if (!value.is_number_integer() || (!value.is_number_unsigned() && value.get<std::int64_t>() < 0))
        throw std::invalid_argument(std::string(field) + " must be a nonnegative integer");
    const auto result = value.get<std::uint64_t>();
    if (result > std::numeric_limits<std::size_t>::max()) throw std::invalid_argument("Read range is too large");
    return static_cast<std::size_t>(result);
}

std::string lower(std::string value) {
    for (auto& c : value) c = static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
    return value;
}

std::string mime(const std::string& sample) {
    if (sample.starts_with(std::string("\x89PNG\r\n\x1a\n", 8))) return "image/png";
    if (sample.starts_with(std::string("\xff\xd8\xff", 3))) return "image/jpeg";
    if (sample.starts_with("GIF87a") || sample.starts_with("GIF89a")) return "image/gif";
    if (sample.size() >= 12 && sample.starts_with("RIFF") && sample.substr(8, 4) == "WEBP") return "image/webp";
    if (sample.starts_with("%PDF-")) return "application/pdf";
    return {};
}

bool binary(const fs::path& path, const std::string& sample) {
    static const std::set<std::string> EXTENSIONS{
        ".zip", ".tar", ".gz", ".exe", ".dll", ".so", ".class", ".jar", ".war", ".7z",
        ".doc", ".docx", ".xls", ".xlsx", ".ppt", ".pptx", ".odt", ".ods", ".odp",
        ".bin", ".dat", ".obj", ".o", ".a", ".lib", ".wasm", ".pyc", ".pyo"
    };
    if (EXTENSIONS.contains(lower(path.extension().string()))) return true;
    std::size_t nonPrintable = 0;
    for (unsigned char c : sample) {
        if (c == 0) return true;
        if (c < 9 || (c > 13 && c < 32)) ++nonPrintable;
    }
    return !sample.empty() && static_cast<double>(nonPrintable) / sample.size() > 0.3;
}

std::string base64(const std::string& bytes) {
    constexpr char ALPHABET[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    std::string result;
    for (std::size_t i = 0; i < bytes.size(); i += 3) {
        const auto a = static_cast<unsigned char>(bytes[i]);
        const auto b = i + 1 < bytes.size() ? static_cast<unsigned char>(bytes[i + 1]) : 0;
        const auto c = i + 2 < bytes.size() ? static_cast<unsigned char>(bytes[i + 2]) : 0;
        result += ALPHABET[a >> 2];
        result += ALPHABET[((a & 3) << 4) | (b >> 4)];
        result += i + 1 < bytes.size() ? ALPHABET[((b & 15) << 2) | (c >> 6)] : '=';
        result += i + 2 < bytes.size() ? ALPHABET[c & 63] : '=';
    }
    return result;
}

std::string join(const std::vector<std::string>& lines, std::size_t limit = std::numeric_limits<std::size_t>::max()) {
    std::string result;
    for (std::size_t i = 0; i < std::min(lines.size(), limit); ++i) {
        if (i) result += '\n';
        result += lines[i];
    }
    return result;
}

// Bound display length without cutting a UTF-8 code point in half.
std::string shortLine(std::string_view line, bool& truncated) {
    if (line.ends_with('\n')) line.remove_suffix(1);
    if (line.ends_with('\r')) line.remove_suffix(1);
    std::size_t characters = 0;
    for (std::size_t i = 0; i < line.size(); ++i) {
        if ((static_cast<unsigned char>(line[i]) & 0xc0) == 0x80) continue;
        if (characters++ == MAX_LINE_LENGTH) {
            truncated = true;
            return std::string(line.substr(0, i)) + "... (line truncated to 2000 chars)";
        }
    }
    return std::string(line);
}

[[noreturn]] void missing(const fs::path& path) {
    std::string message = "File not found: " + path.string();
    std::error_code error;
    std::vector<std::string> suggestions;
    const auto base = lower(path.filename().string());
    for (fs::directory_iterator it(path.parent_path(), error), end; !error && it != end; it.increment(error)) {
        const auto name = lower(it->path().filename().string());
        if (name.find(base) != std::string::npos || base.find(name) != std::string::npos)
            suggestions.push_back(it->path().string());
        if (suggestions.size() == 3) break;
    }
    if (!suggestions.empty()) message += "\n\nDid you mean one of these?\n" + join(suggestions);
    throw std::runtime_error(message);
}

ToolResult directory(const fs::path& path, const std::string& title, std::size_t offset,
                     std::size_t limit, const ToolContext& context) {
    std::vector<std::string> entries;
    for (const auto& item : fs::directory_iterator(path)) {
        checkpoint(context);
        std::error_code error;
        entries.push_back(item.path().filename().string() + (item.is_directory(error) ? "/" : ""));
    }
    std::sort(entries.begin(), entries.end());
    const auto start = std::min(offset - 1, entries.size());
    const auto count = std::min(limit, entries.size() - start);
    std::vector<std::string> slice(entries.begin() + start, entries.begin() + start + count);
    const bool truncated = start + count < entries.size();
    std::string output = "<path>" + path.string() + "</path>\n<type>directory</type>\n<entries>\n" + join(slice);
    if (truncated)
        output += "\n\n(Showing " + std::to_string(count) + " of " + std::to_string(entries.size()) +
            " entries. Use 'offset' parameter to read beyond entry " + std::to_string(offset + count) + ")";
    else output += "\n\n(" + std::to_string(entries.size()) + " entries)";
    output += "\n</entries>";
    return {title, output, {{"preview", join(slice, 20)}, {"truncated", truncated}, {"loaded", json::array()},
        {"display", {{"type", "directory"}, {"path", path.string()}, {"entries", slice}, {"offset", offset},
                     {"totalEntries", entries.size()}, {"truncated", truncated}}}}, {}};
}

struct Section {
    std::size_t first;
    std::size_t last;
    std::string text;
};

ToolResult readPage(std::ifstream& file, std::string_view sample, const fs::path& path, const std::string& title,
                    const ReadArguments& params, const ToolContext& context) {
    const auto offset = std::max<std::size_t>(1, params.offset.value_or(1));
    const auto limit = params.limit.value_or(DEFAULT_READ_LIMIT);
    const auto& ranges = params.ranges;
    auto range = ranges.begin();
    std::vector<Section> sections;
    std::string output, preview;
    std::size_t total = 0, shown = 0, next = 0;
    bool cut = false, shortened = false;
    // Keep enough for 2000 four-byte characters, CRLF and a truncation check.
    const auto version = fs_tools::scanText(file, context, 4 * MAX_LINE_LENGTH + 3,
        [&](std::size_t number, std::string_view line, bool clipped) {
            total = number;
            if (next || number < offset) return;
            if (!ranges.empty()) {
                if (range != ranges.end() && number > range->last) ++range;
                if (range == ranges.end() || number < range->first) return;
            }
            if (shown == limit) { next = number; return; }
            const bool gap = !sections.empty() && sections.back().last + 1 < number;
            std::string prefix = gap ? "\n... (lines omitted)\n" : shown ? "\n" : "";
            prefix += std::to_string(number) + ": ";
            auto text = shortLine(line, clipped);
            if (output.size() + prefix.size() + text.size() > MAX_BYTES) {
                cut = true;
                next = number;
                return;
            }
            shortened |= clipped;
            output += prefix + text;
            if (shown < 20) {
                if (shown) preview += '\n';
                preview += text;
            }
            if (!shown || gap) sections.push_back({number, number, {}});
            else sections.back().text += '\n';
            sections.back().text += text;
            sections.back().last = number;
            ++shown;
        }, sample);
    if (!version) throw std::runtime_error("Failed to read text file: " + path.string());
    if (total < offset && !(total == 0 && offset == 1))
        throw std::out_of_range("Offset " + std::to_string(offset) + " is out of range for this file (" + std::to_string(total) + " lines)");
    if (!ranges.empty() && ranges.back().last > total)
        throw std::out_of_range("Requested range exceeds the file (" + std::to_string(total) + " lines)");

    const bool truncated = next || shortened;
    if (next) {
        output += cut ? "\n\n(Output capped at 50 KB. " : "\n\n(";
        output += "Showing " + std::to_string(shown) + " lines of " + std::to_string(total) +
            ". Use offset=" + std::to_string(next) + " to continue.)";
    } else if (!ranges.empty()) output += "\n\n(Requested ranges - total " + std::to_string(total) + " lines)";
    else output += "\n\n(End of file - total " + std::to_string(total) + " lines)";
    if (sections.empty()) sections.push_back({offset, offset - 1, {}});
    const auto& first = sections.front();
    json display = {{"type", "file"}, {"path", path.string()}, {"text", first.text}, {"lineStart", first.first},
                    {"lineEnd", first.last}, {"totalLines", total}, {"truncated", truncated}};
    if (!ranges.empty()) {
        for (const auto& section : sections)
            display["sections"].push_back({{"lineStart", section.first}, {"lineEnd", section.last}, {"text", section.text}});
    }
    return {title, "[" + path.string() + "#" + *version + "]\n" + output,
        {{"preview", preview}, {"version", *version}, {"truncated", truncated}, {"loaded", json::array()},
         {"display", std::move(display)}}, {}};
}
}

bool fs_tools::isTextSample(const fs::path& path, const std::string& sample) {
    return mime(sample).empty() && !binary(path, sample);
}

void from_json(const nlohmann::json& json, ReadArguments& arguments) {
    if (!json.is_object()) throw std::invalid_argument("read arguments must be an object");
    json.at("filePath").get_to(arguments.filePath);
    if (arguments.filePath.empty() || arguments.filePath.find('\0') != std::string::npos)
        throw std::invalid_argument("filePath must be a nonempty path without null bytes");
    arguments.offset = json.contains("offset") ? std::optional(number(json.at("offset"), "offset")) : std::nullopt;
    arguments.limit = json.contains("limit") ? std::optional(number(json.at("limit"), "limit")) : std::nullopt;
    arguments.outline = json.value("outline", false);
    if (arguments.outline && (arguments.offset || arguments.limit || json.contains("ranges")))
        throw std::invalid_argument("outline cannot be combined with offset, limit or ranges");
    arguments.ranges.clear();
    if (!json.contains("ranges")) return;
    if (arguments.offset || arguments.limit) throw std::invalid_argument("Use ranges instead of offset and limit");
    const auto& ranges = json.at("ranges");
    if (!ranges.is_array() || ranges.empty() || ranges.size() > DEFAULT_READ_LIMIT)
        throw std::invalid_argument("ranges must be an array of 1 to 2000 [first, last] pairs");
    for (const auto& pair : ranges) {
        if (!pair.is_array() || pair.size() != 2) throw std::invalid_argument("Expected a [first, last] range");
        const auto first = number(pair[0], "first");
        const auto last = number(pair[1], "last");
        if (!first || last < first || (!arguments.ranges.empty() && first <= arguments.ranges.back().last))
            throw std::invalid_argument("ranges must be positive, ascending and non-overlapping (first <= last)");
        arguments.ranges.push_back({first, last});
    }
}

ToolDefinition ReadTool::getDefinition() const {
    return {"read",
        "Read a file or directory from the local filesystem. filePath should be absolute. "
        "Text starts with [path#VERSION] for the complete file, followed by absolute line numbers. "
        "Use 1-based offset and limit (default 2000) or ranges. Text is capped at 50 KB and 2000 characters per line. "
        "Prefer outline=true for large or unfamiliar source files: signatures with inclusive source line ranges, "
        "or a bounded text preview if unavailable. Read the actual bodies with ranges or offset and limit before editing. "
        "Directories return sorted entries with / after subdirectories. "
        "Images (JPEG, PNG, GIF, WebP) and PDFs are returned as attachments. Other binary files are rejected.",
        {{"type", "object"}, {"properties", {
            {"filePath", {{"type", "string"}, {"description", "The absolute path to the file or directory to read"}}},
            {"outline", {{"type", "boolean"}, {"description", "Whole-file syntax map instead of code. Omit offset, limit and ranges."}}},
            {"offset", {{"type", "integer"}, {"minimum", 0}, {"description", "Starting line number (1-indexed)"}}},
            {"limit", {{"type", "integer"}, {"minimum", 0}, {"description", "Maximum lines or entries (default 2000)"}}},
            {"ranges", {{"type", "array"}, {"minItems", 1}, {"maxItems", DEFAULT_READ_LIMIT},
                {"items", {{"type", "array"}, {"minItems", 2}, {"maxItems", 2}, {"items", {{"type", "integer"}, {"minimum", 1}}}}},
                {"description", "Text only: sorted, non-overlapping [first,last] pairs, 1-based inclusive, e.g. [[1,5],[20,25]]. Instead of offset/limit. Up to 2000 lines total."}}}
        }}, {"required", {"filePath"}}}};
}

ToolResult ReadTool::execute(const nlohmann::json& arguments, const ToolContext& context) const {
    const auto params = arguments.get<ReadArguments>();
    checkpoint(context);
    if (!context.directory.is_absolute() || !context.worktree.is_absolute())
        throw std::invalid_argument("Tool context requires absolute directory and worktree paths");
    if (!context.ask) throw std::invalid_argument("Tool context requires a permission handler");
    const auto path = (fs::path(params.filePath).is_absolute() ? fs::path(params.filePath) :
        context.directory / params.filePath).lexically_normal();
    const auto actual = fs::weakly_canonical(path);
    fs_tools::checkExternal(context, actual, fs::is_directory(actual));
    const auto title = path.lexically_relative(context.worktree).generic_string();
    context.ask({"read", {title}, {"*"}, json::object()});
    checkpoint(context);
    if (fs::weakly_canonical(path) != actual) throw std::runtime_error("File path changed. Read again.");
    if (!fs::exists(path)) missing(path);
    if (fs::is_directory(path)) {
        if (!params.ranges.empty()) throw std::invalid_argument("ranges require a text file");
        return directory(path, title, std::max<std::size_t>(1, params.offset.value_or(1)),
                         params.limit.value_or(DEFAULT_READ_LIMIT), context);
    }
    if (!fs::is_regular_file(path)) throw std::runtime_error("Not a regular file: " + path.string());
    std::ifstream file(path, std::ios::binary);
    if (!file) throw std::runtime_error("Cannot read file: " + path.string());
    std::array<char, SAMPLE_BYTES> buffer{};
    file.read(buffer.data(), buffer.size());
    const std::string sample(buffer.data(), static_cast<std::size_t>(file.gcount()));
    if (file.bad()) throw std::runtime_error("Failed to read file: " + path.string());
    const auto attachmentMime = mime(sample);
    if (!attachmentMime.empty()) {
        if (!params.ranges.empty()) throw std::invalid_argument("ranges require a text file");
        std::string bytes = sample;
        while (file) {
            checkpoint(context);
            file.read(buffer.data(), buffer.size());
            bytes.append(buffer.data(), static_cast<std::size_t>(file.gcount()));
        }
        if (file.bad()) throw std::runtime_error("Failed to read attachment: " + path.string());
        const std::string output = attachmentMime == "application/pdf" ? "PDF read successfully" : "Image read successfully";
        return {title, output, {{"preview", output}, {"truncated", false}, {"loaded", json::array()}},
            {{attachmentMime, "data:" + attachmentMime + ";base64," + base64(bytes)}}};
    }
    if (binary(path, sample)) throw std::runtime_error("Cannot read binary file: " + path.string());
    if (!params.outline) return readPage(file, sample, path, title, params, context);
    std::string notice;
    if (auto result = outline::read(file, path, title, context, notice)) return std::move(*result);
    file.clear();
    file.seekg(0);
    if (!file) throw std::runtime_error("Cannot seek file: " + path.string());
    auto preview = readPage(file, {}, path, title, params, context);
    preview.output.insert(preview.output.find('\n') + 1, notice + "\n");
    preview.metadata["display"]["notice"] = notice;
    return preview;
}
