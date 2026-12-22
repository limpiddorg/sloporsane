#ifndef SOS_PROVIDER_SELECTION_HPP
#define SOS_PROVIDER_SELECTION_HPP

#include "../config.hpp"
#include <string>
#include <optional>
#include <cstdint>
#include <stdexcept>

inline void validateModelId(const std::string& model) {
    if (model.empty() || model.size() > 256 || model.find_first_of(" \t\r\n") != std::string::npos)
        throw std::invalid_argument("Invalid model ID");
}

struct ProviderSelection {
    std::string provider = "openrouter";
    std::string model = daemon_config::DEFAULT_MODEL;
    std::string reasoning;
    std::optional<std::uint64_t> contextLimit;
    bool operator==(const ProviderSelection&) const = default;
};

#endif // SOS_PROVIDER_SELECTION_HPP
