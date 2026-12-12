#ifndef SOS_WEB_LAUNCH_HPP
#define SOS_WEB_LAUNCH_HPP
#include "common.hpp"
#include <optional>
#include <sys/types.h>
#include <vector>
namespace sos::web {
struct LaunchConfig {
    std::string image;
    std::string socket;
    std::filesystem::path daemon;
    std::filesystem::path workspace;
    std::optional<unsigned short> port;
    bool openBrowser = false;
    std::filesystem::path updateHelper;
    std::filesystem::path updateState;
    std::string version = "dev";
    std::filesystem::path devConfig;
};
pid_t spawnProcess(const std::vector<std::string>& arguments, int output = -1, bool daemon = false);
int launch(const LaunchConfig& config);
void prepareWebImage(const std::string& reference);
}
#endif
