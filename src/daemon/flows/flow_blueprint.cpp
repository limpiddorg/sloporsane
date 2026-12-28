#include "flow_blueprint.hpp"
#include <agent-runtime/tools/common/output_capture.hpp>
#include <nlohmann/json.hpp>
#include <openssl/evp.h>
#include <stdexcept>
#include <zlib.h>

namespace flow_blueprint {
namespace {
using nlohmann::json;
constexpr std::string_view PREFIX = "SOSF1:";
constexpr std::size_t MAX_TEXT = 512 * 1024;
constexpr std::size_t MAX_JSON = 1024 * 1024;
constexpr int MAX_DEPTH = 80; // Includes 32 trigger groups and their children arrays.
constexpr auto CORRUPT = "Invalid or incomplete flow string. Copy the entire string and try again.";
constexpr auto TOO_LARGE = "Flow too large to share (512 KiB encoded, 1 MiB uncompressed).";
}

std::string encode(const json& definition) {
    const auto data = definition.dump();
    if (data.size() > MAX_JSON) throw std::invalid_argument(TOO_LARGE);
    auto size = compressBound(data.size());
    std::string compressed(size, '\0');
    if (compress(reinterpret_cast<Bytef*>(compressed.data()), &size,
            reinterpret_cast<const Bytef*>(data.data()), data.size()) != Z_OK)
        throw std::runtime_error("Could not compress flow definition");
    compressed.resize(size);
    auto text = std::string(PREFIX) + tool_output::base64(compressed);
    if (text.size() > MAX_TEXT) throw std::invalid_argument(TOO_LARGE);
    return text;
}

json decode(std::string_view text) {
    if (text.size() > MAX_TEXT) throw std::invalid_argument(TOO_LARGE);
    const auto start = text.find_first_not_of(" \t\r\n");
    if (start == text.npos) throw std::invalid_argument("Paste a flow string to import.");
    text = text.substr(start, text.find_last_not_of(" \t\r\n") - start + 1);
    if (!text.starts_with("SOSF")) throw std::invalid_argument(CORRUPT);
    if (!text.starts_with(PREFIX)) throw std::invalid_argument("Unsupported flow string version.");
    text.remove_prefix(PREFIX.size());
    if (text.empty() || text.size() % 4) throw std::invalid_argument(CORRUPT);

    std::string bytes(text.size() / 4 * 3, '\0');
    const int size = EVP_DecodeBlock(reinterpret_cast<unsigned char*>(bytes.data()),
        reinterpret_cast<const unsigned char*>(text.data()), text.size());
    const int padding = text.ends_with("==") ? 2 : text.ends_with("=") ? 1 : 0;
    if (size <= padding) throw std::invalid_argument(CORRUPT);
    bytes.resize(size - padding);
    if (tool_output::base64(bytes) != text) throw std::invalid_argument(CORRUPT);

    // Read exactly one checksummed zlib stream, with a fixed output budget.
    std::string data(MAX_JSON, '\0');
    uLongf length = data.size();
    uLong consumed = bytes.size();
    const auto status = uncompress2(reinterpret_cast<Bytef*>(data.data()), &length,
        reinterpret_cast<const Bytef*>(bytes.data()), &consumed);
    if (status == Z_BUF_ERROR) throw std::invalid_argument(TOO_LARGE);
    if (status != Z_OK || consumed != bytes.size()) throw std::invalid_argument(CORRUPT);
    data.resize(length);
    auto definition = json::parse(data, [](int depth, json::parse_event_t, json&) {
        if (depth > MAX_DEPTH) throw std::invalid_argument("Flow definition is too deeply nested.");
        return true;
    }, false);
    // Reject duplicate keys and trailing data rather than interpreting an ambiguous definition.
    if (!definition.is_object() || definition.dump() != data) throw std::invalid_argument(CORRUPT);
    return definition;
}
}
