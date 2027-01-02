#ifndef SOS_MCP_TOOL_ADAPTER_HPP
#define SOS_MCP_TOOL_ADAPTER_HPP

#include "manager.hpp"
#include <agent-runtime/tools/tool.hpp>

namespace mcp {
// Binds a definition to its approved server identity. Its runtime ID also
// includes the definition fingerprint, so old manual grants cannot target a
// changed tool after reconnecting.
class ToolAdapter final : public ::Tool {
public:
    using Invoke = std::function<nlohmann::json(const ToolDefinition&, const nlohmann::json&, core::CancellationCheck)>;
    ToolAdapter(std::shared_ptr<Manager> manager, const ServerStatus& server, ToolDefinition definition);
    // Agent-private stdio servers are not part of a shared workspace manager.
    ToolAdapter(std::string server, std::string identity, ToolDefinition definition, Invoke invoke);
    ::ToolDefinition getDefinition() const override;
    ToolResult execute(const nlohmann::json& arguments, const ToolContext& context) const override;
private:
    Invoke call;
    std::string serverName, identity, id;
    bool local;
    ToolDefinition definition;
};

std::vector<std::unique_ptr<::Tool>> makeTools(const std::shared_ptr<Manager>& manager,
    const std::set<std::string>& disabled = {});
}

#endif // SOS_MCP_TOOL_ADAPTER_HPP
