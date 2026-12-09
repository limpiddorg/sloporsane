#include "bash.hpp"
#include "bash_analysis.hpp"
#include "output_capture.hpp"
#include "../fs/common.hpp"
#include "../../core/process.hpp"

#include <stdexcept>
#include <algorithm>
#include <limits>
#include <sstream>

void from_json(const nlohmann::json& json, BashArguments& arguments) {
    json.at("command").get_to(arguments.command);
    if (arguments.command.find_first_not_of(" \t\r\n") == std::string::npos || arguments.command.find('\0') != std::string::npos)
        throw std::invalid_argument("command must be nonempty and contain no null bytes");
    json.at("mainCommand").get_to(arguments.mainCommand);
    if (arguments.mainCommand.find_first_not_of(" \t\r\n") == std::string::npos || arguments.mainCommand.size() > 64 ||
        arguments.mainCommand.find_first_of("\r\n") != std::string::npos || arguments.mainCommand.find('\0') != std::string::npos)
        throw std::invalid_argument("mainCommand must be a nonempty single-line label of at most 64 bytes, without null bytes");
    arguments.workdir = json.contains("workdir") ? std::optional(json.at("workdir").get<std::string>()) : std::nullopt;
    if (json.contains("timeout")) {
        const auto& timeout = json.at("timeout");
        if (!timeout.is_number_integer() || timeout <= 0 || timeout > std::numeric_limits<std::int64_t>::max())
            throw std::invalid_argument("timeout must be a positive integer in milliseconds");
        arguments.timeout = timeout.get<std::int64_t>();
    }
}

ToolDefinition BashTool::getDefinition() const {
    return {"bash", "Execute a command using /bin/bash in the specified workdir (default: workspace directory). "
        "Supports pipes, redirects and &&. Use workdir instead of cd and quote paths containing spaces. "
        "Use this tool for package installation, builds, tests, git and launching programs; prefer the filesystem tools for file operations. "
        "To monitor an external operation until it finishes (such as a CI run or deployment), use wait instead. "
        "Read files with read, not cat, head or sed; use glob and grep for discovery and search. "
        "Each call is a fresh non-interactive shell with stdin closed: shell variables and cd do not persist. "
        "timeout is in milliseconds and defaults to 120000. "
        "On timeout the process group is terminated. Output includes stdout/stderr and exit status. "
        "Above 2000 lines or 50 KiB, full output is saved to a file and the tail is returned. "
        "Do not launch a long-running interactive program when a terminating test can verify the result.",
        {{"type", "object"}, {"properties", {
            {"command", {{"type", "string"}, {"description", "The shell command to execute"}}},
            {"mainCommand", {{"type", "string"}, {"minLength", 1}, {"maxLength", 64},
                {"description", "Short display-only name of the main command, without arguments (e.g. git, pytest, cmake). "
                    "For python -m pytest use pytest; for compound commands choose the one matching the main intent. "
                    "Does not affect execution or permissions."}}},
            {"workdir", {{"type", "string"}, {"description", "Working directory; defaults to the workspace"}}},
            {"timeout", {{"type", "integer"}, {"minimum", 1}, {"description", "Timeout in milliseconds"}}}
        }}, {"required", {"command", "mainCommand"}}}};
}

namespace {
ToolResult runBash(const BashArguments& params, const ToolContext& context, const BashPromptFields& fields = {}) {
    const auto cwd = fs_tools::resolve(context, params.workdir.value_or(context.directory.string()));
    const auto analysis = analyzeBash(params.command, cwd, fields);
    if (analysis.promptVariables.size() != fields.size())
        throw std::invalid_argument("Reference each Bash prompt input as $NAME or ${NAME} in a valid command");
    ToolPermissionRequest permission{"bash", analysis.commands, analysis.approvalScopes,
        {{"command", params.command}, {"workdir", cwd.string()}, {"timeout", params.timeout}}};
    permission.readOnly = analysis.readOnly;
    context.ask(permission);
    auto pathContext = context;
    pathContext.ask = [&](ToolPermissionRequest request) {
        request.readOnly = analysis.readOnly;
        context.ask(request);
    };
    if (!std::filesystem::is_directory(cwd)) throw std::invalid_argument("workdir must be an existing directory");
    fs_tools::checkExternal(pathContext, cwd, true);
    for (const auto& path : analysis.paths) fs_tools::checkExternal(pathContext, path, std::filesystem::is_directory(path));
    OutputCapture capture(context.worktree / ".sos/tool-output");
    core::ProcessOptions options;
    options.timeout = std::chrono::milliseconds(params.timeout);
    options.mergeError = true;
    options.captureOutput = false;
    options.onOutput = [&](std::string_view chunk) { capture.append(chunk); };
    if (!fields.empty()) {
        const auto values = context.askBashPrompt(params.command, cwd, fields, context.checkCancelled);
        if (values.size() != fields.size()) throw std::invalid_argument("Bash prompt reply does not match the requested fields");
        for (const auto& [name, value] : values) {
            if (!fields.contains(name) || value.size() > 4096 || value.find('\0') != std::string::npos)
                throw std::invalid_argument("Invalid Bash prompt reply");
            options.environmentOverrides.emplace(analysis.promptVariables.at(name), value);
        }
    }
    core::ProcessResult result{};
    std::string output;
    // The owner checkpoints the workspace and already-journaled fallback files,
    // including when runProcess throws. Bash does not supply new journal paths.
    fs_tools::mutate(context, {}, [&] {
        result = core::runProcess("/bin/bash", {"-c", fields.empty() ? params.command : analysis.promptCommand},
            cwd, context.checkCancelled, {}, options);
        output = capture.finish();
    });
    if (output.empty()) output = "(no output)";
    if (capture.isTruncated()) output = "...output truncated...\n\nFull output saved to: " + capture.getPath().string() + "\n\n" + output;
    output += "\n\n<shell_metadata>\n";
    if (result.timedOut) output += "Command terminated after exceeding timeout " + std::to_string(params.timeout) + " ms.\n";
    else output += "Exit code: " + std::to_string(result.exitCode) + "\n";
    output += "</shell_metadata>";
    nlohmann::json metadata{{"exit", result.timedOut ? nlohmann::json(nullptr) : nlohmann::json(result.exitCode)},
        {"timedOut", result.timedOut}, {"truncated", capture.isTruncated()}};
    if (capture.isTruncated()) metadata["outputPath"] = capture.getPath().string();
    return {params.command, output, metadata, {}};
}
}

ToolResult BashTool::execute(const nlohmann::json& arguments, const ToolContext& context) const {
    return runBash(arguments.get<BashArguments>(), context);
}

ToolDefinition BashPromptTool::getDefinition() const {
    auto definition = BashTool::getDefinition();
    definition.id = "bash_prompt";
    definition.description =
        "Ask the user for input in a blocking dialog, then run Bash without seeing their reply. Use sparingly: "
        "when building or configuring something, normally prepare the setup and tell the user what values to supply and where, "
        "without opening the dialog. Use it when the user explicitly asks you to apply the values now (including after a handoff), "
        "or when the input is the only thing blocking a small action they directly requested. "
        "If a prompt is warranted, open it near the start of the turn, ideally immediately or after at most one or two essential checks. "
        "Do not interrupt an ongoing build or implementation with a late unsolicited prompt; explain what is missing and where to supply it instead. "
        "The dialog shows the exact command and directory. Use inputs as a map from uppercase names to {hidden: true or false}. "
        "Reference each input by its exact name, using quoted expansions such as \"$TOKEN\" or \"${TOKEN}\". "
        "Never evaluate inputs as code. Hidden values are masked in the dialog and not included in the command shown to the model. "
        "Stdout and stderr are returned normally, so do not print or save secrets. "
        "Bash permissions still apply. In Sane, use prompts only with read-only commands, for example "
        "grep -F -e \"$PATTERN\" -- file. Escape cancels the turn.";
    definition.parameters["properties"]["inputs"] = {{"type", "object"}, {"minProperties", 1}, {"maxProperties", 8},
        {"additionalProperties", {{"type", "object"}, {"properties", {{"hidden", {{"type", "boolean"}}}}},
            {"required", {"hidden"}}, {"additionalProperties", false}}}};
    definition.parameters["required"].push_back("inputs");
    return definition;
}

ToolResult BashPromptTool::execute(const nlohmann::json& arguments, const ToolContext& context) const {
    if (!context.askBashPrompt) throw std::runtime_error("Interactive Bash prompts are not available");
    const auto& inputs = arguments.at("inputs");
    if (!inputs.is_object() || inputs.empty() || inputs.size() > 8)
        throw std::invalid_argument("Expected one to eight Bash prompt fields");
    BashPromptFields fields;
    for (const auto& [name, field] : inputs.items()) {
        if (name.empty() || name.size() > 32 || name.front() < 'A' || name.front() > 'Z' ||
            name.find_first_not_of("ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_") != std::string::npos ||
            !field.is_object() || field.size() != 1 || !field.contains("hidden") || !field["hidden"].is_boolean())
            throw std::invalid_argument("Invalid Bash prompt field; use an uppercase name and a boolean hidden flag");
        fields.emplace(name, field["hidden"].get<bool>());
    }
    return runBash(arguments.get<BashArguments>(), context, fields);
}

ToolDefinition WaitTool::getDefinition() const {
    auto definition = BashTool::getDefinition();
    definition.id = "wait";
    definition.description =
        "Wait for an external operation to finish by running a monitoring command using /bin/bash. "
        "Use only to observe an external operation, such as a specific CI run, deployment or remote job. "
        "Provide a short status phrase (at most five words, preferably four or five) describing what is being awaited, "
        "e.g. Waiting for CI completion or Monitoring deployment progress. Waiting is common but not required. "
        "Do not include trailing dots; the UI animates them. This label does not affect execution or permissions. "
        "Use bash for ordinary execution, including tests, builds and installations, regardless of duration. "
        "Prefer an existing waiting command, e.g. gh run watch <run-id> --exit-status. "
        "If none exists, supply a bounded polling script with explicit success and failure conditions, "
        "a delay between checks and bounded retries for transient errors. A sleep alone does not verify completion. "
        "The command must stay alive until the observed condition is met; merely triggering a job is not enough. "
        "No intermediate output wakes the model: this tool returns only on process exit, timeout or cancellation. "
        "Timeout defaults to 3600000 ms (one hour); choose an explicit duration when appropriate. "
        "Timeout or cancellation stops the local process group, not the remote operation. "
        "Uses the same permissions, workdir, closed stdin and output capture as bash. "
        "Output includes stdout/stderr and exit status. Above 2000 lines or 50 KiB, full output is saved "
        "to a file and the tail is returned. Use workdir instead of cd.";
    definition.parameters["properties"]["status"] = {{"type", "string"}, {"minLength", 1}, {"maxLength", 80},
        {"description", "Display-only status phrase, at most five words (prefer four or five), without trailing dots. "
            "Use wording appropriate to the operation, usually Waiting, but Monitoring or other wording is welcome."}};
    definition.parameters["required"].push_back("status");
    return definition;
}

ToolResult WaitTool::execute(const nlohmann::json& arguments, const ToolContext& context) const {
    const auto status = arguments.at("status").get<std::string>();
    std::istringstream words(status);
    std::size_t count = 0;
    for (std::string word; words >> word;) ++count;
    if (count == 0 || count > 5 || status.size() > 80 || status.find_first_of("\r\n") != std::string::npos ||
        status.find('\0') != std::string::npos)
        throw std::invalid_argument("status must be a single-line phrase of at most five words and 80 bytes");
    auto params = arguments;
    if (!params.contains("timeout")) params["timeout"] = 3600000;
    return BashTool::execute(params, context);
}
