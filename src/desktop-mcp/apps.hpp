#ifndef SOS_APPS_HPP
#define SOS_APPS_HPP

#include <nlohmann/json.hpp>
#include <memory>
#include <span>
#include <string>
#include <sys/types.h>
#include <vector>

class Screen;
class Apps {
public:
    explicit Apps(const Screen& screen);
    ~Apps();
    nlohmann::json status() const;
    nlohmann::json windows(const nlohmann::json& args);
    nlohmann::json launch(const nlohmann::json& args);
    nlohmann::json record(const nlohmann::json& args);
    static nlohmann::json savePng(const std::string& path, std::span<const unsigned char> png, bool shared);
private:
    const Screen& screen;
    struct Recording;
    std::unique_ptr<Recording> recording;
    std::vector<pid_t> children;
};

#endif // SOS_APPS_HPP
