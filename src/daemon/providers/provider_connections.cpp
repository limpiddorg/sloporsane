#include "provider_connections.hpp"
#include "../permissions/permission_verifier.hpp"
#include "../mcp/json_file.hpp"
#include <agent-runtime/providers/openai_provider.hpp>
#include <agent-runtime/providers/openrouter_provider.hpp>
#include <agent-runtime/providers/openai_oauth.hpp>
#include <agent-runtime/providers/provider_http.hpp>
#include <cmath>
#include <openssl/rand.h>

const char* customProviderApiTypeName(CustomProviderApiType type) {
    return type == CustomProviderApiType::RESPONSES ? "responses" : "chat_completions";
}

std::optional<CustomProviderApiType> readCustomProviderApiType(const nlohmann::json& definition) {
    const auto type = definition.find("api_type");
    if (type == definition.end()) return CustomProviderApiType::CHAT_COMPLETIONS;
    for (const auto api : {CustomProviderApiType::CHAT_COMPLETIONS, CustomProviderApiType::RESPONSES})
        if (*type == customProviderApiTypeName(api)) return api;
    return std::nullopt;
}

void to_json(nlohmann::json& json, const ProviderDescriptor& provider) {
    json = {{"id", provider.id}, {"connected", provider.connected}, {"model", provider.model}};
    json["name"] = provider.name.empty() ? provider.id : provider.name;
    json["custom"] = provider.custom;
    if (provider.custom) {
        json["base_url"] = provider.baseUrl;
        json["api_type"] = customProviderApiTypeName(provider.apiType);
    }
    json["auth_method"] = provider.method ? nlohmann::json(authMethodName(*provider.method)) : nlohmann::json(nullptr);
}

void to_json(nlohmann::json& json, const ModelDescriptor& model) {
    json = {{"provider", model.provider}, {"model", model.model}, {"auth_method", authMethodName(model.method)}};
    json["max_context"] = model.maxContext ? nlohmann::json(*model.maxContext) : nlohmann::json(nullptr);
    json["image_input"] = imageSupportName(model.imageInput);
    if (!model.providerName.empty()) json["provider_name"] = model.providerName;
}

void to_json(nlohmann::json& json, const ModelCatalogError& error) {
    json = {{"provider", error.provider}, {"error", error.error}};
}

ProviderConnections::ProviderConnections(std::shared_ptr<AuthStore> auth, std::filesystem::path config,
    OAuthStarter oauthStarter, ModelCatalog catalog, ApiKeyValidator keyValidator, CodexUsageLoader codexUsage)
    : auth(std::move(auth)), config(std::move(config)), oauthStarter(std::move(oauthStarter)),
      catalog(std::move(catalog)), keyValidator(std::move(keyValidator)), codexUsage(std::move(codexUsage)) {
    if (this->config != PathResolution::configFile()) {
        modelCache = this->config.parent_path() / "models";
        return;
    }
    modelCache = PathResolution::modelCacheDirectory();
    reasoningCache = PathResolution::reasoningCacheFile();
    try { reasoningLevels = mcp::JsonFile(reasoningCache).read().get<decltype(reasoningLevels)>(); }
    catch (const std::exception&) { /* A missing or unreadable cache does not prevent startup. */ }
}

namespace {
constexpr std::int64_t WEEK_SECONDS = 7 * 24 * 60 * 60;

std::optional<std::int64_t> positiveSeconds(const nlohmann::json& object, const char* field) {
    const auto value = object.find(field);
    if (value == object.end() || !value->is_number_integer() || *value <= 0 || *value > 253402300799LL) return {};
    return value->get<std::int64_t>();
}

std::optional<CodexWindow> codexWindow(const nlohmann::json& limits, const char* field) {
    const auto window = limits.find(field);
    if (window == limits.end()) return {};
    const auto percent = window->find("used_percent");
    if (percent == window->end() || !percent->is_number()) return {};
    const double used = percent->get<double>();
    if (!std::isfinite(used) || used < 0 || used > 100) return {};
    return CodexWindow{static_cast<int>(std::round(100 - used)), positiveSeconds(*window, "reset_at"),
        positiveSeconds(*window, "limit_window_seconds")};
}

// WHAM represents both balances and spend as decimal strings. Don't forward
// arbitrary provider text or round fractional amounts to zero.
std::optional<std::string> decimalAmount(const nlohmann::json& object, const char* field) {
    const auto value = object.find(field);
    if (value == object.end() || !value->is_string()) return {};
    const auto& text = value->get_ref<const std::string&>();
    if (text.empty() || text.size() > 32 || text.front() == '.' || text.back() == '.' ||
        text.find_first_not_of("0123456789.") != std::string::npos || text.find('.') != text.rfind('.')) return {};
    return text;
}

std::shared_ptr<const CodexReading> loadCodexQuota(std::shared_ptr<AuthStore> store,
    ProviderConnections::CodexUsageLoader load, std::string account) {
    try {
        const auto authorization = OpenAIProviderAuth(store).authorize();
        if (!authorization.codex) return {};
        const auto usage = load ? load(authorization) :
            getProviderJson("https://chatgpt.com/backend-api/wham/usage", authorization, {}, "Codex usage");
        auto reading = std::make_shared<CodexReading>();
        reading->account = std::move(account);
        reading->measuredAt = oauthNow() / 1000;
        if (const auto limits = usage.find("rate_limit"); limits != usage.end()) {
            reading->primary = codexWindow(*limits, "primary_window");
            reading->secondary = codexWindow(*limits, "secondary_window");
            if (reading->secondary && reading->secondary->seconds != WEEK_SECONDS) reading->secondary.reset();
        }
        if (const auto credits = usage.find("credits"); credits != usage.end() &&
            credits->contains("unlimited") && credits->at("unlimited") == false)
            reading->credits = decimalAmount(*credits, "balance");
        if (const auto spend = usage.find("spend_control"); spend != usage.end()) {
            const auto limit = spend->find("individual_limit");
            if (limit != spend->end() && limit->contains("unit") && limit->at("unit") == "usd") {
                reading->spentUsd = decimalAmount(*limit, "used");
                reading->spendResetAt = positiveSeconds(*limit, "reset_at");
            }
        }
        if (reading->primary || reading->secondary || reading->spentUsd || reading->credits) return reading;
    } catch (const std::exception&) { /* Usage is optional, even when generation succeeds. */ }
    return {};
}
}

void to_json(nlohmann::json& json, const CodexReading& reading) {
    json = {{"provider", "codex"}, {"account", reading.account}, {"measured_at", reading.measuredAt}};
    for (const auto& window : {reading.secondary, reading.primary}) {
        if (!window) continue;
        auto& row = json[window->seconds == WEEK_SECONDS ? "weekly" : "current"];
        row = {{"remaining_percent", window->remaining}};
        if (window->seconds) row["seconds"] = *window->seconds;
        if (window->resetAt) row["reset_at"] = *window->resetAt;
    }
    if (reading.credits) json["credits"] = *reading.credits;
    if (reading.spentUsd) {
        json["spend"] = {{"amount", *reading.spentUsd}, {"currency", "USD"}};
        if (reading.spendResetAt) json["spend"]["reset_at"] = *reading.spendResetAt;
    }
}

CodexQuota ProviderConnections::codexQuota(const ProviderSelection& selection, bool afterTurn, bool includeAccount) {
    const bool selected = selection.provider == "openai" && !selection.model.empty();
    if (!selected && !includeAccount) return {};
    std::lock_guard lock(modelMutex);
    try {
        const auto credential = auth->get("openai");
        if (credential.kind != AuthKind::OAUTH) return {};
        // All conversations share one account and one outstanding request. Never
        // wait for the provider on the daemon thread or persist usage in history.
        if (quotaAccount != credential.accountId) {
            quotaRequested.reset();
            quotaAccount = credential.accountId;
        }
        if (!quotaRequested) quotaReading.reset();
        if (quotaPending.valid() && quotaPending.wait_for(std::chrono::seconds(0)) == std::future_status::ready) {
            if (quotaRequested) quotaReading = quotaPending.get();
            quotaPending = {};
        }
        const auto now = std::chrono::steady_clock::now();
        constexpr auto REFRESH_INTERVAL = std::chrono::minutes(1);
        if (!quotaPending.valid() && (!quotaRequested || afterTurn || now - *quotaRequested >= REFRESH_INTERVAL)) {
            if (!quotaRequested) {
                // Identify a connection to an account without exposing or hashing a credential or account ID.
                std::uint64_t tag;
                if (RAND_bytes(reinterpret_cast<unsigned char*>(&tag), sizeof(tag)) != 1) return {};
                quotaTag = std::to_string(tag);
            }
            quotaPending = std::async(std::launch::async, loadCodexQuota, auth, codexUsage, quotaTag).share();
            quotaRequested = now;
        }
        const auto remaining = selected && quotaReading && quotaReading->primary ?
            std::optional{quotaReading->primary->remaining} : std::nullopt;
        return {remaining, quotaReading, quotaPending};
    } catch (const std::exception&) { return {}; }
}

static std::string reasoningCacheKey(const ProviderSelection& selection, std::optional<AuthMethod> method) {
    return nlohmann::json::array({selection.provider, selection.model, method ? authMethodName(*method) : ""}).dump();
}

std::optional<std::vector<std::string>> ProviderConnections::cachedReasoningLevels(const ProviderSelection& selection) const {
    const auto key = reasoningCacheKey(selection, activeAuthMethod(selection.provider));
    std::lock_guard lock(reasoningMutex);
    const auto entry = reasoningLevels.find(key);
    if (entry == reasoningLevels.end()) return std::nullopt;
    return entry->second;
}

std::vector<std::string> ProviderConnections::loadReasoningLevels(const ProviderSelection& selection) {
    const auto key = reasoningCacheKey(selection, activeAuthMethod(selection.provider));
    {
        std::lock_guard lock(reasoningMutex);
        if (const auto entry = reasoningLevels.find(key); entry != reasoningLevels.end()) return entry->second;
    }
    auto levels = create(selection.provider)->getReasoningEfforts(selection.model);
    {
        std::lock_guard lock(reasoningMutex);
        reasoningLevels[key] = levels;
    }
    if (!reasoningCache.empty()) {
        try { mcp::JsonFile(reasoningCache).update([&](auto& data) { data[key] = levels; }); }
        catch (const std::exception&) { /* The in-memory cache remains usable. */ }
    }
    return levels;
}

ProviderSelection ProviderConnections::selection() const {
    const auto data = readPrivateJson(config);
    ProviderSelection result;
    if (data.contains("provider")) {
        result.provider = data.at("provider").get<std::string>();
        validateProviderId(result.provider);
        result.model = data.value("model", result.provider == "openai" ? "gpt-5.4" : daemon_config::DEFAULT_MODEL);
    }
    result.reasoning = data.value("reasoning", defaultReasoning(result));
    if (data.contains("context_limit") && !data["context_limit"].is_null()) {
        if (!data["context_limit"].is_number_unsigned() || data["context_limit"].get<std::uint64_t>() < 32768)
            throw std::runtime_error("Configured context limit must be at least 32768 tokens");
        result.contextLimit = data["context_limit"].get<std::uint64_t>();
    }
    if (result.reasoning.empty()) throw std::runtime_error("Configured reasoning effort must not be empty");
    return result;
}

SubsessionSettings ProviderConnections::subsessionSettings() const {
    const auto data = readPrivateJson(config);
    const auto depth = data.value("max_subsession_depth", nlohmann::json(1));
    if (!depth.is_number_integer() || depth < 1)
        throw std::invalid_argument("Maximum subsession depth must be a positive integer");
    return {data.value("subsessions_enabled", true), depth.get<std::uint64_t>()};
}

void ProviderConnections::saveSubsessionSettings(std::optional<bool> enabled, std::optional<std::uint64_t> maxDepth) {
    if (maxDepth == 0) throw std::invalid_argument("Maximum subsession depth must be a positive integer");
    auto data = readPrivateJson(config);
    if (enabled) data["subsessions_enabled"] = *enabled;
    if (maxDepth) data["max_subsession_depth"] = *maxDepth;
    writePrivateJson(config, data);
}

PermissionMode ProviderConnections::permissionMode() const {
    return parsePermissionMode(readPrivateJson(config).value("permission_mode", "ask"));
}

int ProviderConnections::permissionConfidence() const {
    const auto data = readPrivateJson(config);
    const auto value = data.value("permission_confidence", nlohmann::json(80));
    if (!value.is_number_integer() || value < 0 || value > 100)
        throw std::runtime_error("Configured confidence must be an integer between 0 and 100");
    return value.get<int>();
}

void ProviderConnections::setPermissionMode(PermissionMode mode, std::optional<int> confidence) {
    savePermissionSettings(mode, confidence);
}

PermissionVerifierConfig ProviderConnections::permissionModel() const {
    std::lock_guard lock(permissionMutex);
    const auto data = readPrivateJson(config);
    return data.contains("permission_model") ? data.at("permission_model").get<PermissionVerifierConfig>()
                                             : PermissionVerifierConfig{};
}

nlohmann::json ProviderConnections::permissionModelInfo() const {
    std::lock_guard lock(permissionMutex);
    nlohmann::json result = permissionModel();
    result["has_key"] = hasPermissionKey();
    return result;
}

bool ProviderConnections::hasPermissionKey() const {
    std::lock_guard lock(permissionMutex);
    const auto data = readPrivateJson(config);
    const auto model = permissionModel();
    return !auth->permissionKey(decisionProtocolName(model.protocol), model.endpoint,
        data.value("permission_credential", "")).empty();
}

void ProviderConnections::savePermissionKey(const std::string& key) {
    savePermissionSettings(permissionMode(), {}, {}, key);
}

void ProviderConnections::savePermissionSettings(PermissionMode mode, std::optional<int> threshold,
    std::optional<PermissionVerifierConfig> model, const std::string& key) {
    std::lock_guard lock(permissionMutex);
    auto data = readPrivateJson(config);
    const auto selected = model.value_or(permissionModel());
    selected.validate();
    const int percentage = threshold.value_or(permissionConfidence());
    if (percentage < 0 || percentage > 100) throw std::invalid_argument("Probability must be between 0 and 100");
    // Validate the mode before staging any credential.
    const auto modeName = permissionModeName(mode);
    const auto previous = permissionModel();
    std::string revision = data.value("permission_credential", "");
    if (selected.protocol != previous.protocol || selected.endpoint != previous.endpoint) revision.clear();
    if (!key.empty()) validateApiKeyFormat(key);
    const auto existing = auth->permissionKey(decisionProtocolName(selected.protocol), selected.endpoint, revision);
    if (mode == PermissionMode::AUTO && percentage != 0 && key.empty() && existing.empty())
        throw std::invalid_argument("Enter an API key for the selected AI Check endpoint first");
    if (!key.empty()) revision = auth->stagePermissionKey(decisionProtocolName(selected.protocol), selected.endpoint, key);
    // Staged revisions are immutable. A failed settings write leaves the old configuration and key active.
    data["permission_mode"] = modeName;
    data["permission_confidence"] = percentage;
    data["permission_model"] = selected;
    data["permission_credential"] = revision;
    writePrivateJson(config, data);
}

PermissionManager::Verifier ProviderConnections::permissionVerifier(const std::string& workspace,
    const std::string& context) const {
    std::lock_guard lock(permissionMutex);
    const auto model = permissionModel();
    const auto key = auth->permissionKey(decisionProtocolName(model.protocol), model.endpoint,
        readPrivateJson(config).value("permission_credential", ""));
    // Only the current user's request, not tool output, reasoning or stored credentials.
    std::string excerpt = context;
    if (excerpt.size() > 2000) {
        std::size_t end = 2000;
        while (end && (static_cast<unsigned char>(excerpt[end]) & 0xc0) == 0x80) --end;
        excerpt.resize(end);
        excerpt += " [truncated]";
    }
    return [model, key, workspace, excerpt](const ToolPermissionRequest& request, const std::function<void()>& check) {
        return PermissionVerifier(key, model).verify(request, workspace, excerpt, [check] {
            try { check(); return false; }
            catch (...) { return true; }
        });
    };
}

void ProviderConnections::select(const ProviderSelection& selection) {
    validateProviderId(selection.provider);
    if (selection.model.empty() || selection.model.size() > 256 || selection.model.find_first_of(" \t\r\n") != std::string::npos)
        throw std::invalid_argument("Invalid model ID");
    requireAuth(selection.provider);
    if (selection.contextLimit && *selection.contextLimit < 32768)
        throw std::invalid_argument("Context limit must be at least 32768 tokens");
    auto data = readPrivateJson(config);
    const auto reasoning = selection.reasoning.empty()
        ? data.value("reasoning", data.contains("provider") ? this->selection().reasoning : defaultReasoning(selection))
        : selection.reasoning;
    data["provider"] = selection.provider;
    data["model"] = selection.model;
    data["reasoning"] = reasoning;
    data["context_limit"] = selection.contextLimit ? nlohmann::json(*selection.contextLimit) : nlohmann::json(nullptr);
    writePrivateJson(config, data);
}

void ProviderConnections::setReasoning(const std::string& reasoning) {
    if (reasoning.empty()) throw std::invalid_argument("Reasoning effort must not be empty");
    const auto current = selection();
    auto data = readPrivateJson(config);
    data["provider"] = current.provider;
    data["model"] = current.model;
    data["reasoning"] = reasoning;
    writePrivateJson(config, data);
}

std::string ProviderConnections::defaultReasoning(const ProviderSelection& selection) const {
    if (selection.provider == "openai") {
        const auto effort = OpenAIProvider::defaultReasoningEffort(selection.model);
        if (!effort.empty()) return effort;
    }
    return daemon_config::DEFAULT_REASONING_EFFORT;
}

std::unique_ptr<Provider> ProviderConnections::create(const std::string& provider) const {
    validateProviderId(provider);
    if (provider.starts_with("custom-")) {
        const auto definition = customDefinition(provider);
        return std::make_unique<CustomProvider>(definition.baseUrl, customKey(provider), definition.name, definition.apiType);
    }
    if (provider == "openai") return std::make_unique<OpenAIProvider>(std::make_shared<OpenAIProviderAuth>(auth));
    return std::make_unique<OpenRouterProvider>(std::make_shared<OpenRouterProviderAuth>(auth));
}

bool ProviderConnections::hasAuth(const std::string& provider) const {
    return activeAuthMethod(provider).has_value();
}

std::optional<AuthMethod> ProviderConnections::activeAuthMethod(const std::string& provider) const {
    try {
        if (provider.starts_with("custom-")) { customDefinition(provider); return AuthMethod::API_KEY; }
        return auth->get(provider).method;
    }
    catch (const std::exception&) { return std::nullopt; }
}

void ProviderConnections::requireAuth(const std::string& provider) const {
    if (provider.starts_with("custom-")) { customDefinition(provider); customKey(provider); }
    else auth->get(provider);
}

std::string ProviderConnections::firstCompatibleModel(const std::string& provider, core::CancellationCheck cancelled) const {
    core::checkCancellation(cancelled);
    requireAuth(provider);
    ProviderDescriptor source{provider, true, {}, activeAuthMethod(provider)};
    if (provider.starts_with("custom-")) {
        const auto definition = customDefinition(provider);
        source.custom = true;
        source.name = definition.name;
        source.baseUrl = definition.baseUrl;
    }
    const auto models = providerModels(source, cancelled, false, nullptr);
    if (models.empty()) throw std::runtime_error("No compatible conversation model with tools found");
    return models.front().model;
}

ProviderAuthorization ProviderConnections::authorize(const std::string& provider, core::CancellationCheck cancelled) const {
    validateProviderId(provider);
    if (provider != "openai" && provider != "openrouter")
        throw std::invalid_argument("Custom providers use their own endpoint and credentials");
    return provider == "openai" ? OpenAIProviderAuth(auth).authorize(cancelled) :
        OpenRouterProviderAuth(auth).authorize(cancelled);
}

static std::vector<ModelDescriptor> describeModels(const std::string& id, AuthMethod method,
    const std::string& name, const std::vector<ModelInfo>& models) {
    std::vector<ModelDescriptor> result;
    for (const auto& model : models)
        result.push_back({id, model.id, method, model.maxContextLimit ? model.maxContextLimit : model.contextLimit,
            model.imageInput, name});
    return result;
}

void ProviderConnections::storeModels(const std::string& id, const std::vector<ModelDescriptor>& models) const {
    try { writePrivateJson(modelCache / (id + ".json"), {{"models", models}}); }
    catch (const std::exception&) { /* Cache storage must not block a working provider. */ }
}

void ProviderConnections::invalidateModels(const std::string& id) {
    ++modelRevisions[id];
    std::error_code ignored;
    std::filesystem::remove(modelCache / (id + ".json"), ignored);
}

static std::optional<std::vector<ModelDescriptor>> readModels(const std::filesystem::path& path,
    const ProviderDescriptor& provider) {
    try {
        const auto data = readPrivateJson(path);
        if (!data.contains("models") || !data.at("models").is_array()) return {};
        std::vector<ModelDescriptor> models;
        const auto method = provider.method.value();
        for (const auto& row : data.at("models")) {
            if (row.at("provider") != provider.id || row.at("auth_method") != authMethodName(method)) return {};
            ModelDescriptor model{provider.id, row.at("model").get<std::string>(), method, {}, ImageSupport::UNKNOWN, provider.name};
            if (model.model.empty()) return {};
            if (!row.at("max_context").is_null()) {
                if (!row.at("max_context").is_number_unsigned()) return {};
                model.maxContext = row.at("max_context").get<std::uint64_t>();
            }
            if (row.at("image_input") == "supported") model.imageInput = ImageSupport::SUPPORTED;
            else if (row.at("image_input") == "unsupported") model.imageInput = ImageSupport::UNSUPPORTED;
            else if (row.at("image_input") != "unknown") return {};
            models.push_back(std::move(model));
        }
        return models;
    } catch (const std::exception&) { return {}; }
}

std::vector<ModelDescriptor> ProviderConnections::providerModels(const ProviderDescriptor& provider,
    core::CancellationCheck cancelled, bool refresh, std::vector<ModelCatalogError>* errors) const {
    const auto& id = provider.id;
    const auto method = provider.method.value();
    std::optional<std::vector<ModelDescriptor>> cached;
    std::uint64_t revision;
    {
        std::lock_guard lock(modelMutex);
        revision = modelRevisions[id];
        cached = readModels(modelCache / (id + ".json"), provider);
        if (!refresh && cached) return std::move(*cached);
    }
    try {
        const auto discovered = provider.custom ? CustomProvider::discoverModels(provider.baseUrl, customKey(id), cancelled)
            : catalog.listModelInfo(id, authorize(id, cancelled), cancelled);
        auto models = describeModels(id, method, provider.name, discovered);
        core::checkCancellation(cancelled);
        std::lock_guard lock(modelMutex);
        // A late response must not repopulate a deleted or reconnected provider.
        if (revision != modelRevisions[id]) return {};
        storeModels(id, models);
        return models;
    } catch (const core::Cancelled&) { throw; }
    catch (const std::exception& error) {
        if (!errors) throw;
        errors->push_back({provider.custom ? provider.name : id, error.what()});
        std::lock_guard lock(modelMutex);
        if (!cached || revision != modelRevisions[id]) return {};
        return std::move(*cached);
    }
}

ConnectedModels ProviderConnections::listModels(core::CancellationCheck cancelled, bool refresh) const {
    ConnectedModels result;
    for (const auto& provider : list(selection())) {
        if (!provider.connected) continue;
        core::checkCancellation(cancelled);
        auto models = providerModels(provider, cancelled, refresh, &result.errors);
        result.models.insert(result.models.end(), models.begin(), models.end());
    }
    core::checkCancellation(cancelled);
    return result;
}

std::vector<ProviderDescriptor> ProviderConnections::list(const ProviderSelection& selection) const {
    std::vector<ProviderDescriptor> result;
    for (const std::string id : {"openai", "openrouter"}) {
        const auto method = activeAuthMethod(id);
        result.push_back({id, method.has_value(), selection.provider == id ? selection.model :
            std::string(id == "openai" ? "gpt-5.4" : daemon_config::DEFAULT_MODEL), method});
    }
    const auto data = readPrivateJson(config);
    const auto definitions = data.value("custom_providers", nlohmann::json::object());
    for (const auto& [id, definition] : definitions.items()) {
        validateProviderId(id);
        if (!id.starts_with("custom-")) throw std::runtime_error("Invalid custom provider ID");
        const auto custom = parseCustomDefinition(definition);
        result.push_back({id, true, selection.provider == id ? selection.model : "", AuthMethod::API_KEY,
            custom.name, true, custom.baseUrl, custom.apiType});
    }
    std::sort(result.begin() + 2, result.end(), [](const auto& a, const auto& b) {
        return a.name < b.name;
    });
    return result;
}

CustomProviderDefinition ProviderConnections::customDefinition(const std::string& id) const {
    validateProviderId(id);
    const auto definitions = readPrivateJson(config).value("custom_providers", nlohmann::json::object());
    if (!id.starts_with("custom-") || !definitions.contains(id))
        throw std::runtime_error("Custom provider no longer exists; select another provider with /connect");
    return parseCustomDefinition(definitions.at(id));
}

CustomProviderDefinition ProviderConnections::parseCustomDefinition(const nlohmann::json& definition) {
    const auto apiType = readCustomProviderApiType(definition);
    if (!apiType) throw std::invalid_argument("Invalid API type in custom provider configuration");
    CustomProviderDefinition result{definition.at("name").get<std::string>(),
        CustomProvider::normalizeBaseUrl(definition.at("base_url").get<std::string>()), *apiType};
    validateCustomName(result.name);
    return result;
}

std::string ProviderConnections::customKey(const std::string& id) const {
    return auth->contains(id) ? auth->get(id).key : "";
}

void ProviderConnections::validateCustomName(const std::string& name) {
    if (name.empty() || name.size() > 80 || name.find_first_not_of(" \t") == std::string::npos ||
        std::any_of(name.begin(), name.end(), [](unsigned char c) { return c < 32 || c == 127; }))
        throw std::invalid_argument("Enter a provider name of at most 80 bytes without control characters");
}

std::string ProviderConnections::addCustom(const std::string& name, const std::string& baseUrl, const std::string& key,
    CustomProviderApiType apiType, const std::vector<ModelInfo>& models) {
    validateCustomName(name);
    const auto url = CustomProvider::normalizeBaseUrl(baseUrl);
    auto data = readPrivateJson(config);
    for (const auto& provider : list(selection()))
        if (provider.name == name || provider.id == name || name == "OpenAI" || name == "OpenRouter")
            throw std::invalid_argument("A provider with this name already exists");
    unsigned char bytes[16];
    if (RAND_bytes(bytes, sizeof(bytes)) != 1) throw std::runtime_error("Cannot generate provider identity");
    std::string id = "custom-";
    constexpr char HEX[] = "0123456789abcdef";
    for (auto byte : bytes) { id += HEX[byte >> 4]; id += HEX[byte & 15]; }
    if (!key.empty()) saveApiKey(id, key);
    data["custom_providers"][id] = {{"name", name}, {"base_url", url}, {"api_type", customProviderApiTypeName(apiType)}};
    try { writePrivateJson(config, data); }
    catch (...) { if (!key.empty()) auth->remove(id); throw; }
    if (!models.empty()) storeModels(id, describeModels(id, AuthMethod::API_KEY, name, models));
    return id;
}

void ProviderConnections::deleteCustom(const std::string& id) {
    customDefinition(id);
    if (selection().provider == id)
        throw std::invalid_argument("Select another provider with /model or /connect before deleting the current provider");
    // Keep all saved conversations and never recycle an instance identity.
    auto data = readPrivateJson(config);
    data["custom_providers"].erase(id);
    const auto previous = auth->contains(id) ? std::optional{auth->get(id)} : std::nullopt;
    auth->remove(id);
    try { writePrivateJson(config, data); }
    catch (...) { if (previous) auth->set(id, *previous); throw; }
    std::lock_guard lock(modelMutex);
    invalidateModels(id);
}

void ProviderConnections::saveCredential(const std::string& provider, const ProviderCredential& credential) {
    std::unique_lock lock(auth->refreshMutex, std::try_to_lock);
    if (!lock.owns_lock()) throw std::runtime_error("Authentication refresh in progress; retry shortly");
    std::lock_guard cacheLock(modelMutex);
    auth->set(provider, credential);
    // Drop even an in-flight reading, without destroying a running async
    // future under the refresh lock needed by OpenAIProviderAuth.
    if (provider == "openai") quotaRequested.reset();
    invalidateModels(provider);
}

void ProviderConnections::saveApiKey(const std::string& provider, const std::string& key) {
    saveCredential(provider, ProviderCredential{.key = key});
}

void ProviderConnections::validateApiKey(const std::string& provider, const std::string& key,
    core::CancellationCheck cancelled) const {
    keyValidator.validate(provider, key, std::move(cancelled));
}

void ProviderConnections::saveOAuth(const std::string& provider, const ProviderCredential& credential) {
    saveCredential(provider, credential);
}

std::unique_ptr<ProviderAuthFlow> ProviderConnections::startOAuth(const std::string& provider,
    const std::string& method, std::shared_ptr<std::atomic<bool>> cancelled) const {
    if (provider != "openai") throw std::invalid_argument("OAuth is only available for OpenAI");
    if (oauthStarter) return oauthStarter(method, std::move(cancelled));
    return startOpenAIOAuth(method, std::move(cancelled));
}
