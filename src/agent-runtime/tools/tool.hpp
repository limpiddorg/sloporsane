#ifndef SOS_TOOL_HPP
#define SOS_TOOL_HPP

#include "../file_attachment.hpp"
#include "../image.hpp"
#include "permission.hpp"

#include <nlohmann/json.hpp>
#include <filesystem>
#include <functional>
#include <map>
#include <optional>
#include <string>
#include <vector>

struct ToolDefinition {
    std::string id;
    std::string description;
    nlohmann::json parameters;
};

struct ToolResult {
    std::string title;
    std::string output;
    // Tool-specific data for the caller/UI; not automatically sent to the model.
    nlohmann::json metadata = nlohmann::json::object();
    std::vector<FileAttachment> attachments;
    std::vector<Image> images;
};

struct ApprovedToolAction {
    std::string id;
    std::string tool;
    nlohmann::json arguments;
    std::filesystem::path directory;
    std::filesystem::path workspace;
    std::optional<double> confidence;
};

using FileMutationHandler = std::function<void(const std::vector<std::filesystem::path>&, const std::function<void()>&, const std::string&)>;
// Optional observation of an authorized mutation. The returned function runs even on partial failure.
using MutationObserver = std::function<std::function<void()>(const std::filesystem::path&,
    const std::vector<std::filesystem::path>&, const std::string&, const std::string&)>;

using BashPromptFields = std::map<std::string, bool>;
using BashPromptValues = std::map<std::string, std::string>;
using BashPromptHandler = std::function<BashPromptValues(const std::string&, const std::filesystem::path&,
    const BashPromptFields&, const std::function<void()>&)>;

struct ToolContext {
    std::filesystem::path directory;
    std::filesystem::path worktree;
    // Returns only when allowed; throws on denial. The caller supplies the policy.
    std::function<void(const ToolPermissionRequest&)> ask;
    // Optional cancellation checkpoint; throws if execution should stop.
    std::function<void()> checkCancelled;
    // When set, this is the sole initially authorized root, independent of the session's working directory.
    std::optional<std::filesystem::path> permissionRoot;
    std::function<Image(const std::string&)> readImage;
    std::function<ApprovedToolAction(const std::string&)> approvedAction;
    std::function<std::string(const std::string&, const std::vector<std::string>&,
        const std::function<void()>&)> askQuestion;
    // Optional owner hook after permission/revalidation. Editing tools hold the
    // mutation lock; Bash passes no paths and does not hold it during execution.
    FileMutationHandler mutateFiles;
    BashPromptHandler askBashPrompt;
    MutationObserver observeMutation;
    std::string callId;
    // Only the principal Discussion worker may yield an authorized shell process.
    class BashJob* bashJob = nullptr;
    // Hard canonical boundary, independent of the working directory and any external grants.
    std::optional<std::filesystem::path> inspectionRoot;
};

class Tool {
public:
    virtual ~Tool() = default;
    virtual ToolDefinition getDefinition() const = 0;
    virtual ToolResult execute(const nlohmann::json& arguments, const ToolContext& context) const = 0;
};

#endif // SOS_TOOL_HPP
