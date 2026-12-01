#include "daemon_tokens.hpp"

#include <openssl/crypto.h>
#include <openssl/sha.h>
#include <algorithm>
#include <array>
#include <cerrno>
#include <charconv>
#include <chrono>
#include <fcntl.h>
#include <string>
#include <sys/stat.h>
#include <unistd.h>

namespace {
constexpr std::string_view HEX = "0123456789abcdef";
constexpr std::size_t DIGEST_LENGTH = SHA256_DIGEST_LENGTH * 2;
constexpr std::size_t MAX_STORE_BYTES = 64 * 1024;

bool isHexToken(std::string_view value) {
    return value.size() == DIGEST_LENGTH && value.find_first_not_of(HEX) == std::string_view::npos;
}

bool parseExpiry(std::string_view line, long long& expiry) {
    expiry = 0;
    if (line.size() == DIGEST_LENGTH) return true;
    if (line.size() <= DIGEST_LENGTH + 1 || line[DIGEST_LENGTH] != ' ') return false;
    const auto end = line.data() + line.size();
    const auto result = std::from_chars(line.data() + DIGEST_LENGTH + 1, end, expiry);
    return result.ec == std::errc{} && result.ptr == end && expiry > 0;
}

std::string readStore(const std::filesystem::path& file) {
    const auto invalid = [] { return std::runtime_error("Invalid daemon token store: expected an owner-only regular file of SHA-256 digests"); };
    struct Descriptor {
        int fd;
        ~Descriptor() { if (fd >= 0) ::close(fd); }
    } input{::open(file.c_str(), O_RDONLY | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC)};
    struct stat info{};
    if (input.fd < 0 || ::fstat(input.fd, &info) != 0 || !S_ISREG(info.st_mode) ||
        info.st_uid != ::geteuid() || (info.st_mode & 0777) != 0600)
        throw invalid();

    std::string store;
    std::array<char, 4096> buffer;
    for (;;) {
        const auto count = ::read(input.fd, buffer.data(), buffer.size());
        if (count == 0) break;
        if (count < 0 && errno == EINTR) continue;
        if (count < 0 || store.size() + static_cast<std::size_t>(count) > MAX_STORE_BYTES) throw invalid();
        store.append(buffer.data(), static_cast<std::size_t>(count));
    }
    auto lines = std::string_view(store);
    while (!lines.empty()) {
        const auto end = lines.find('\n');
        const auto line = lines.substr(0, end);
        long long expiry;
        if (!isHexToken(line.substr(0, DIGEST_LENGTH)) || !parseExpiry(line, expiry)) throw invalid();
        if (end == std::string_view::npos) break;
        lines.remove_prefix(end + 1);
    }
    return store;
}
}

DaemonTokens::DaemonTokens(std::filesystem::path file) : file(std::move(file)) { readStore(this->file); }

bool DaemonTokens::accepts(std::string_view token) const {
    if (!isHexToken(token)) return false;
    std::array<unsigned char, SHA256_DIGEST_LENGTH> digest{};
    if (!SHA256(reinterpret_cast<const unsigned char*>(token.data()), token.size(), digest.data())) return false;
    std::array<char, DIGEST_LENGTH> encoded{};
    for (std::size_t i = 0; i < digest.size(); ++i) {
        encoded[i * 2] = HEX[digest[i] >> 4];
        encoded[i * 2 + 1] = HEX[digest[i] & 15];
    }
    try {
        // Open the current file for every upgrade so an atomic replacement revokes future access.
        const auto store = readStore(file);
        auto lines = std::string_view(store);
        bool matched = false;
        const auto now = std::chrono::floor<std::chrono::seconds>(std::chrono::system_clock::now()).time_since_epoch().count();
        while (!lines.empty()) {
            const auto end = lines.find('\n');
            long long expiry;
            if (!parseExpiry(lines.substr(0, end), expiry)) return false;
            const bool same = CRYPTO_memcmp(encoded.data(), lines.data(), encoded.size()) == 0;
            matched |= same && (expiry == 0 || now < expiry);
            if (end == std::string_view::npos) break;
            lines.remove_prefix(end + 1);
        }
        return matched;
    } catch (const std::runtime_error&) {
        return false;
    }
}
