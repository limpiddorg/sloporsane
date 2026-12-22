#include "version.hpp"
#include "common.hpp"

#include <openssl/evp.h>
#include <array>
#include <istream>
#include <memory>
#include <stdexcept>

namespace fs_tools {
namespace {
// Validate without allocating another copy of a potentially large file. A
// multibyte character may straddle the sample or any subsequent I/O boundary.
struct Utf8 {
    int remaining = 0;
    unsigned char low = 0x80, high = 0xbf;

    bool append(std::string_view bytes) {
        for (const unsigned char c : bytes) {
            if (remaining) {
                if (c < low || c > high) return false;
                --remaining;
                low = 0x80;
                high = 0xbf;
            } else if (c == 0) return false;
            else if (c >= 0x80) {
                if (c < 0xc2 || c > 0xf4) return false;
                remaining = c < 0xe0 ? 1 : c < 0xf0 ? 2 : 3;
                if (c == 0xe0) low = 0xa0;
                if (c == 0xed) high = 0x9f;
                if (c == 0xf0) low = 0x90;
                if (c == 0xf4) high = 0x8f;
            }
        }
        return true;
    }
};

class ContentDigest {
public:
    ContentDigest() {
        if (!state || EVP_DigestInit_ex(state.get(), EVP_sha256(), nullptr) != 1)
            throw std::runtime_error("Cannot initialize file version");
    }

    void append(std::string_view bytes) {
        if (EVP_DigestUpdate(state.get(), bytes.data(), bytes.size()) != 1)
            throw std::runtime_error("Cannot update file version");
    }

    std::string finish() {
        std::array<unsigned char, EVP_MAX_MD_SIZE> digest;
        if (EVP_DigestFinal_ex(state.get(), digest.data(), nullptr) != 1)
            throw std::runtime_error("Cannot compute file version");
        constexpr char HEX[] = "0123456789ABCDEF";
        std::string version;
        for (std::size_t i = 0; i < 16; ++i) {
            version += HEX[digest[i] >> 4];
            version += HEX[digest[i] & 15];
        }
        return version;
    }
private:
    std::unique_ptr<EVP_MD_CTX, decltype(&EVP_MD_CTX_free)> state{EVP_MD_CTX_new(), EVP_MD_CTX_free};
};
}

std::string contentVersion(std::string_view bytes) {
    ContentDigest digest;
    digest.append(bytes);
    return digest.finish();
}

bool editableText(std::string_view bytes) {
    Utf8 utf8;
    return utf8.append(bytes) && !utf8.remaining;
}

std::optional<std::string> scanText(std::istream& file, const ToolContext& context,
    std::size_t maxLineBytes, const LineVisitor& visit, std::string_view sample) {
    ContentDigest digest;
    std::array<char, 64 * 1024> buffer;
    Utf8 utf8;
    std::string line;
    std::size_t number = 0;
    bool clipped = false;
    bool first = true;
    while (!sample.empty() || file) {
        checkpoint(context);
        auto bytes = sample;
        sample = {};
        if (bytes.empty()) {
            file.read(buffer.data(), buffer.size());
            bytes = {buffer.data(), static_cast<std::size_t>(file.gcount())};
        }
        if (!utf8.append(bytes)) return std::nullopt;
        digest.append(bytes);
        if (first && bytes.starts_with("\xef\xbb\xbf")) bytes.remove_prefix(3);
        first = false;
        while (!bytes.empty()) {
            const auto end = bytes.find('\n');
            const auto part = bytes.substr(0, end == std::string_view::npos ? end : end + 1);
            const auto available = maxLineBytes - line.size();
            clipped |= part.size() > available;
            line.append(part.substr(0, available));
            bytes.remove_prefix(part.size());
            if (end != std::string_view::npos) {
                visit(++number, line, clipped);
                line.clear();
                clipped = false;
            }
        }
    }
    if (file.bad() || !file.eof() || utf8.remaining) return std::nullopt;
    if (!line.empty() || clipped) visit(++number, line, clipped);
    checkpoint(context);
    return digest.finish();
}
}
