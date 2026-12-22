#ifndef SOS_RIPGREP_HPP
#define SOS_RIPGREP_HPP

#include <filesystem>
#include <functional>
#include <string>

namespace core {
// Read-only jobs can search with an existing installation, never install one.
std::filesystem::path installedRipgrep(const std::filesystem::path& binDirectory = {});
// The optional download function allows installation tests without network access.
using ArchiveDownload = std::function<std::string(const std::string& url)>;
std::filesystem::path ensureRipgrep(const std::filesystem::path& binDirectory = {},
    const ArchiveDownload& download = {});
}

#endif // SOS_RIPGREP_HPP
