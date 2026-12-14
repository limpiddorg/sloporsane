#ifndef SOS_VOICE_SERVICE_HPP
#define SOS_VOICE_SERVICE_HPP

#include <agent-runtime/providers/provider_auth.hpp>
#include <asio/io_context.hpp>
#include <asio/steady_timer.hpp>
#include <atomic>
#include <functional>
#include <string>
#include <thread>

namespace voice {
struct Model {
    std::string id, name;
    std::size_t bytes;
    std::string sha256;
    std::string provider, apiModel;
    bool local() const { return provider.empty(); }
    std::filesystem::path path() const;
    void verify(const std::filesystem::path& file, std::stop_token stop) const;
};

struct Request {
    std::string model, language, pcm;
};
void from_json(const nlohmann::json& json, Request& request);

// One service per daemon, independent of sessions, their workers and their chat models.
// Calls and completions run on the daemon's IO thread; heavy work never does.
class Service {
public:
    using Completion = std::function<void(std::string text, std::string error)>;
    Service(asio::io_context& io, std::shared_ptr<AuthStore> auth);
    nlohmann::json info() const;
    nlohmann::json settings(const std::string& command, const Request& request);
    std::stop_source transcribe(const Request& request, Completion done);
    bool downloading() const { return !downloadId.empty(); }
    std::function<void()> downloadFinished;
    void stop();
private:
    void download(const Model& model);
    std::string apiKey(const Model& model) const;
    asio::io_context& io;
    asio::steady_timer idle;
    std::shared_ptr<AuthStore> auth;
    const Model* selected = nullptr;
    std::string language = "auto";
    std::string downloadId, downloadError;
    std::atomic_size_t received{0};
    bool busy = false, stopping = false;
    struct Engine;
    std::shared_ptr<Engine> engine;
    std::jthread downloader, inference;
};
}
#endif
