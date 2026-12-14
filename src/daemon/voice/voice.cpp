#include "voice.hpp"
#include <asio/post.hpp>
#include <cpr/cpr.h>
#include <openssl/evp.h>
#include <whisper.h>
#include <array>
#include <fstream>
#include <unistd.h>

namespace voice {
namespace {
// Sizes and SHA-256 come from the LFS objects at this exact revision. Clients
// choose an ID, never a URL, destination path or digest.
constexpr auto SOURCE = "https://huggingface.co/ggerganov/whisper.cpp/resolve/5359861c739e955e79d9a303bcbc70fb988958b1/";
const Model MODELS[] = {
    {"base", "Whisper Base", 147951465, "60ed5bc3dd14eea856493d334349b405782ddcaf0028d4b5df4088345fba2efe", {}, {}},
    {"large-v3-turbo-q5_0", "Whisper Turbo Q5", 574041195, "394221709cd5ad1f40c46e6031ca61bce88931e6e088c188294c6d5a55ffa7e2", {}, {}},
    {"openrouter", "OpenRouter · Whisper Turbo", 0, {}, "openrouter", "openai/whisper-large-v3-turbo"},
    {"openai", "OpenAI · GPT Transcribe", 0, {}, "openai", "gpt-transcribe"},
};

const Model& lookup(const std::string& id) {
    for (const auto& model : MODELS) if (model.id == id) return model;
    throw std::invalid_argument("Unknown voice model");
}

bool installed(const Model& model) {
    std::error_code error;
    const auto path = model.path();
    return std::filesystem::is_regular_file(std::filesystem::symlink_status(path, error)) &&
        std::filesystem::file_size(path, error) == model.bytes;
}

bool validLanguage(const std::string& language) {
    return language == "auto" || (language.size() >= 2 && language.size() <= 3 &&
        language.find_first_not_of("abcdefghijklmnopqrstuvwxyz") == std::string::npos && whisper_lang_id(language.c_str()) >= 0);
}

void fetch(const Model& model, std::stop_token stop, std::atomic_size_t& received) {
    const auto target = model.path();
    std::filesystem::create_directories(target.parent_path());
    if (std::filesystem::space(target.parent_path()).available < model.bytes)
        throw std::runtime_error("Not enough space on the daemon for this model");
    std::string temporary = target.string() + ".XXXXXX";
    const int fd = ::mkstemp(temporary.data());
    if (fd < 0) throw std::runtime_error("Cannot create voice model on the daemon");
    struct Cleanup {
        int fd;
        const std::string& name;
        ~Cleanup() { ::close(fd); ::unlink(name.c_str()); }
    } cleanup{fd, temporary};
    cpr::Session client;
    client.SetUrl(cpr::Url{SOURCE + target.filename().string()});
    client.SetRedirect(cpr::Redirect{5L});
    client.SetConnectTimeout(cpr::ConnectTimeout{15000});
    client.SetTimeout(cpr::Timeout{1800000});
    client.SetProgressCallback(cpr::ProgressCallback{[&](auto, auto, auto, auto, intptr_t) { return !stop.stop_requested(); }});
    client.SetWriteCallback(cpr::WriteCallback{[&](std::string_view bytes, intptr_t) {
        if (stop.stop_requested() || bytes.size() > model.bytes - received.load()) return false;
        while (!bytes.empty()) {
            const auto count = ::write(fd, bytes.data(), bytes.size());
            if (count < 0 && errno == EINTR) continue;
            if (count <= 0) return false;
            bytes.remove_prefix(count);
            received += count;
        }
        return true;
    }});
    const auto response = client.Get();
    if (stop.stop_requested()) return;
    if (response.error.code != cpr::ErrorCode::OK || response.status_code != 200 || ::fsync(fd) != 0)
        throw std::runtime_error("Voice model download failed. Check daemon network access and free space.");
    model.verify(temporary, stop);
    if (!stop.stop_requested()) std::filesystem::rename(temporary, target);
}
}

std::filesystem::path Model::path() const {
    return PathResolution::voiceModelsDirectory() / ("ggml-" + id + ".bin");
}

void Model::verify(const std::filesystem::path& file, std::stop_token stop) const {
    constexpr auto ERROR = "Voice model verification failed. Delete and download the model again.";
    std::error_code error;
    if (!std::filesystem::is_regular_file(std::filesystem::symlink_status(file, error)) ||
        std::filesystem::file_size(file, error) != bytes) throw std::runtime_error(ERROR);
    std::ifstream input(file, std::ios::binary);
    std::unique_ptr<EVP_MD_CTX, decltype(&EVP_MD_CTX_free)> hash(EVP_MD_CTX_new(), EVP_MD_CTX_free);
    if (!hash || !EVP_DigestInit_ex(hash.get(), EVP_sha256(), nullptr)) throw std::runtime_error(ERROR);
    std::array<char, 65536> buffer;
    while (input && !stop.stop_requested()) {
        input.read(buffer.data(), buffer.size());
        if (!EVP_DigestUpdate(hash.get(), buffer.data(), input.gcount())) throw std::runtime_error(ERROR);
    }
    if (stop.stop_requested()) return;
    std::array<unsigned char, 32> digest;
    if (!input.eof() || !EVP_DigestFinal_ex(hash.get(), digest.data(), nullptr)) throw std::runtime_error(ERROR);
    constexpr char HEX[] = "0123456789abcdef";
    std::string actual;
    for (auto byte : digest) { actual += HEX[byte >> 4]; actual += HEX[byte & 15]; }
    if (actual != sha256) throw std::runtime_error(ERROR);
}

void from_json(const nlohmann::json& json, Request& request) {
    if (json.at("type") != "voice.get" && json.at("type") != "voice.abort") json.at("model").get_to(request.model);
    request.language = json.value("language", "auto");
    if (json.at("type") == "voice.transcribe") json.at("pcm").get_to(request.pcm);
    if (request.model.size() > 64 || request.language.size() > 4 || request.pcm.size() > 2560000)
        throw std::invalid_argument("Invalid voice request");
}

Service::Service(asio::io_context& io, std::shared_ptr<AuthStore> auth) : io(io), idle(io), auth(std::move(auth)) {
    // Keep inference diagnostics (including detected language) out of daemon logs.
    whisper_log_set([](ggml_log_level, const char*, void*) {}, nullptr);
    try {
        const auto config = readPrivateJson(PathResolution::voiceConfigFile());
        const auto id = config.value("model", "");
        const auto lang = config.value("language", "auto");
        if (validLanguage(lang)) language = lang;
        if (!id.empty()) selected = &lookup(id);
    } catch (const std::exception&) { /* A broken voice preference must not prevent daemon startup. */ }
}

nlohmann::json Service::info() const {
    return {{"version", 1}, {"model", selected ? selected->id : ""}, {"name", selected ? selected->name : ""},
        {"cloud", selected && !selected->local()}, {"language", language}};
}

std::string Service::apiKey(const Model& model) const {
    const auto credential = auth->get(model.provider);
    if (credential.kind != AuthKind::API)
        throw std::runtime_error("Connect an API key for " + model.provider + " first. OAuth cannot be used for dictation.");
    return credential.key;
}

nlohmann::json Service::settings(const std::string& command, const Request& request) {
    if (command == "voice.select") {
        if (busy) throw std::runtime_error("Wait for dictation to finish");
        if (!validLanguage(request.language)) throw std::invalid_argument("Unknown voice language");
        const auto* model = request.model.empty() ? nullptr : &lookup(request.model);
        if (model && model->local() && !installed(*model)) throw std::runtime_error("Download the voice model first");
        if (model && !model->local()) apiKey(*model);
        writePrivateJson(PathResolution::voiceConfigFile(), {{"model", request.model}, {"language", request.language}});
        if (model != selected) engine.reset();
        selected = model;
        language = request.language;
    } else if (command != "voice.get") {
        const auto& model = lookup(request.model);
        if (!model.local()) throw std::invalid_argument("Only local models can be managed on the daemon");
        if (command == "voice.download") {
            if (downloading()) throw std::runtime_error("A voice model is already downloading");
            if (installed(model)) throw std::runtime_error("Voice model already installed");
            download(model);
        } else if (command == "voice.cancel" && downloadId == model.id) {
            downloader.request_stop();
        } else if (command == "voice.delete") {
            if (&model == selected || model.id == downloadId) throw std::runtime_error("Disable or cancel this model first");
            std::filesystem::remove(model.path());
        } else throw std::invalid_argument("Invalid voice action");
    }
    auto models = nlohmann::json::array();
    for (const auto& model : MODELS) models.push_back({{"id", model.id}, {"name", model.name}, {"bytes", model.bytes},
        {"cloud", !model.local()}, {"installed", model.local() && installed(model)}});
    return {{"type", "voice.state"}, {"models", models}, {"downloading", downloadId},
        {"received", received.load()}, {"downloadError", downloadError}};
}

void Service::download(const Model& model) {
    received = 0;
    downloadError.clear();
    downloader = std::jthread([this, &model](std::stop_token stop) {
        std::string error;
        try { fetch(model, stop, received); }
        catch (const std::exception& e) { if (!stop.stop_requested()) error = e.what(); }
        asio::post(io, [this, error = std::move(error)] {
            downloadId.clear();
            downloadError = error;
            if (downloadFinished) downloadFinished();
        });
    });
    downloadId = model.id;
}

void Service::stop() {
    stopping = true;
    idle.cancel();
    downloader.request_stop();
    inference.request_stop();
}
}
