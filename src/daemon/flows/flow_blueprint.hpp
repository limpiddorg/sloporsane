#ifndef SOS_FLOW_BLUEPRINT_HPP
#define SOS_FLOW_BLUEPRINT_HPP

#include <nlohmann/json_fwd.hpp>
#include <string>
#include <string_view>

namespace flow_blueprint {
std::string encode(const nlohmann::json& definition);
nlohmann::json decode(std::string_view text);
}

#endif // SOS_FLOW_BLUEPRINT_HPP
