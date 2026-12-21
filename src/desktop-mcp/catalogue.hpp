#ifndef SOS_DESKTOP_CATALOGUE_HPP
#define SOS_DESKTOP_CATALOGUE_HPP

#include <nlohmann/json.hpp>
class Screen;
nlohmann::json catalogue(const Screen& screen);
void validate(const nlohmann::json& tools, const std::string& name, const nlohmann::json& args);

#endif
