#ifndef SOS_BASH_TOOL_HPP
#define SOS_BASH_TOOL_HPP

#include "../tool.hpp"
#include <atomic>
#include <chrono>
#include <future>
#include <optional>

struct BashArguments {
    std::string command;
    std::string mainCommand;
    std::optional<std::string> workdir;
    std::int64_t timeout = 120000;
};
void from_json(const nlohmann::json& json, BashArguments& arguments);

// One supervised process per turn at a time. Never outlives the Agent worker.
class BashJob {
public:
    explicit BashJob(std::function<bool()> pending, std::function<void(const std::string&)> slow = {})
        : inputPending(std::move(pending)), onSlow(std::move(slow)) {}
    ~BashJob();
    ToolResult run(const BashArguments& params, const ToolContext& context, const std::filesystem::path& cwd, bool wait);
    bool pending() const { return result.valid(); }
    bool ready() const;
    const std::string& id() const { return jobId; }
    void requestStop(const std::string& id);
    struct Outcome {
        std::string output;
        nlohmann::json metadata;
        bool isError = false;
    };
    Outcome finish();
private:
    std::function<bool()> inputPending;
    std::function<void(const std::string&)> onSlow;
    std::string jobId;
    std::atomic<bool> stop = false;
    std::atomic<std::chrono::steady_clock::time_point> started{};
    std::future<ToolResult> result;
};

class StopBackgroundJobTool final : public Tool {
public:
    ToolDefinition getDefinition() const override;
    ToolResult execute(const nlohmann::json& arguments, const ToolContext& context) const override;
};

class BashTool : public Tool {
public:
    ToolDefinition getDefinition() const override;
    ToolResult execute(const nlohmann::json& arguments, const ToolContext& context) const override;
};

class WaitTool : public BashTool {
public:
    ToolDefinition getDefinition() const override;
    ToolResult execute(const nlohmann::json& arguments, const ToolContext& context) const override;
};

class BashPromptTool : public BashTool {
public:
    ToolDefinition getDefinition() const override;
    ToolResult execute(const nlohmann::json& arguments, const ToolContext& context) const override;
};

#endif // SOS_BASH_TOOL_HPP
