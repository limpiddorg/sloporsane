#ifndef SOS_CUSTOM_PROVIDER_HPP
#define SOS_CUSTOM_PROVIDER_HPP

#include "provider.hpp"

enum class CustomProviderApiType { CHAT_COMPLETIONS, RESPONSES };

// Both wire protocols use Responses items in the runtime and journal.
class CustomProvider : public Provider {
public:
    CustomProvider(std::string baseUrl, std::string key, std::string name, CustomProviderApiType apiType);
    ProviderFormat getFormat() const override { return ProviderFormat::OPENAI_RESPONSES; }
    nlohmann::json generate(const nlohmann::json& input, const std::string& model,
        const std::vector<ToolDefinition>& tools = {}, const std::string& reasoningEffort = "medium") override;
    nlohmann::json generateVisible(const nlohmann::json& input, const std::string& model,
        const std::vector<ToolDefinition>& tools, const std::string& reasoningEffort, const OutputTextHandler& preview) override;
    std::optional<std::uint64_t> getUsedContext(const nlohmann::json& response) const override;
    static nlohmann::json prepareChatRequest(const nlohmann::json& input, const std::string& model,
        const std::vector<ToolDefinition>& tools);
    static nlohmann::json normalizeChatResponse(const nlohmann::json& response);
    static std::vector<ModelInfo> discoverModels(const std::string& baseUrl, const std::string& key,
        core::CancellationCheck cancelled = {});
    static std::string normalizeBaseUrl(std::string url);
private:
    std::string baseUrl;
    std::string key;
    std::string name;
    CustomProviderApiType apiType;
};

#endif // SOS_CUSTOM_PROVIDER_HPP
