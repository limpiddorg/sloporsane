#ifndef SOS_PROCESS_RESULT_HPP
#define SOS_PROCESS_RESULT_HPP

#include <filesystem>
#include <map>
#include <functional>
#include <string>
#include <vector>
#include <chrono>
#include <string_view>
#include <optional>
#include <spawn.h>

namespace core {
struct ProcessResult {
    int exitCode;
    std::string output;
    std::string error;
    bool stopped;
    bool timedOut = false;
};

struct ProcessOptions {
    std::chrono::milliseconds timeout{30000};
    bool mergeError = false;
    bool captureOutput = true;
    std::function<void(std::string_view)> onOutput;
    std::function<void(std::string_view)> onStdout;
    std::optional<std::filesystem::path> inputFile;
    std::map<std::string, std::string> environmentOverrides;
    std::function<void(std::chrono::steady_clock::time_point)> onStarted;
};

// Call after redirecting stdin, stdout and stderr. No other descriptors cross exec.
void configureStdioOnlySpawn(posix_spawn_file_actions_t& actions, posix_spawnattr_t& attributes);

// Executes an argv directly, without a shell. A false onLine result stops the process.
ProcessResult runProcess(const std::filesystem::path& executable, const std::vector<std::string>& arguments,
    const std::filesystem::path& directory, const std::function<void()>& checkCancelled = {},
    const std::function<bool(const std::string&)>& onLine = {}, const ProcessOptions& options = {});
}

#endif // SOS_PROCESS_RESULT_HPP
