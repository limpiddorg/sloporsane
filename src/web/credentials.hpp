#ifndef SOS_WEB_CREDENTIALS_HPP
#define SOS_WEB_CREDENTIALS_HPP
#include "common.hpp"
namespace sos::web {
void createCredentials(const std::filesystem::path& directory);
void configureTls(ssl::context& context, const std::filesystem::path& directory, bool server);
}
#endif
