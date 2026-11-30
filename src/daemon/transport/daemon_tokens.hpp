#ifndef SOS_DAEMON_TOKENS_HPP
#define SOS_DAEMON_TOKENS_HPP

#include <filesystem>
#include <string_view>

class DaemonTokens {
public:
    explicit DaemonTokens(std::filesystem::path file);
    bool accepts(std::string_view token) const;

private:
    std::filesystem::path file;
};

#endif // SOS_DAEMON_TOKENS_HPP
