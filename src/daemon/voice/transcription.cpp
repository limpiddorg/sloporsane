#include "voice.hpp"
#include <asio/post.hpp>
#include <cpr/cpr.h>
#include <openssl/evp.h>
#include <whisper.h>
#include <algorithm>

namespace voice {
namespace {
// Signed little-endian 16-bit mono at 16 kHz, without a container. Only the
// daemon constructs files; neither clients nor providers can supply paths.
std::string decodePcm(const std::string& encoded) {
    constexpr auto ERROR = "Expected up to 60 seconds of base64 PCM16 audio";
    if (encoded.empty() || encoded.size() > 2560000 || encoded.size() % 4) throw std::invalid_argument(ERROR);
    std::string pcm(encoded.size() / 4 * 3, '\0');
    const int count = EVP_DecodeBlock(reinterpret_cast<unsigned char*>(pcm.data()),
        reinterpret_cast<const unsigned char*>(encoded.data()), encoded.size());
    const int size = count - (encoded.ends_with("==") ? 2 : encoded.ends_with('=') ? 1 : 0);
    if (size <= 0 || size % 2) throw std::invalid_argument(ERROR);
    pcm.resize(size);
    std::string canonical(4 * ((size + 2) / 3), '\0');
    EVP_EncodeBlock(reinterpret_cast<unsigned char*>(canonical.data()),
        reinterpret_cast<const unsigned char*>(pcm.data()), size);
    if (canonical != encoded) throw std::invalid_argument(ERROR);
    if (std::ranges::all_of(pcm, [](char c) { return !c; })) throw std::runtime_error("No speech detected");
    return pcm;
}

std::string wavFile(const std::string& pcm) {
    std::string wav = "RIFF";
    const auto write = [&](unsigned value, int bytes) {
        for (int i = 0; i < bytes; ++i) wav += static_cast<char>(value >> (8 * i));
    };
    write(36 + pcm.size(), 4);
    wav += "WAVEfmt ";
    write(16, 4); write(1, 2); write(1, 2);
    write(16000, 4); write(32000, 4); write(2, 2); write(16, 2);
    wav += "data";
    write(pcm.size(), 4);
    return wav.append(pcm);
}

std::string cloud(const Model& model, const std::string& language, const std::string& key,
                  const std::string& pcm, std::stop_token stop) {
    const auto wav = wavFile(pcm);
    cpr::Session client;
    const bool openai = model.provider == "openai";
    client.SetUrl(cpr::Url{openai ? "https://api.openai.com/v1/audio/transcriptions" :
        "https://openrouter.ai/api/v1/audio/transcriptions"});
    client.SetHeader(cpr::Header{{"Authorization", "Bearer " + key}});
    client.SetRedirect(cpr::Redirect{false});
    client.SetConnectTimeout(cpr::ConnectTimeout{15000});
    client.SetTimeout(cpr::Timeout{90000});
    cpr::Multipart parts{{"model", model.apiModel}, {"file", cpr::Buffer{wav.begin(), wav.end(), "voice.wav"}, "audio/wav"}};
    if (language != "auto") parts.parts.emplace_back(openai ? "languages[]" : "language", language);
    client.SetMultipart(parts);
    client.SetProgressCallback(cpr::ProgressCallback{[&](auto, auto, auto, auto, intptr_t) { return !stop.stop_requested(); }});
    std::string body;
    client.SetWriteCallback(cpr::WriteCallback{[&](std::string_view bytes, intptr_t) {
        if (body.size() + bytes.size() > 1024 * 1024) return false;
        body.append(bytes);
        return true;
    }});
    const auto response = client.Post();
    if (response.error.code != cpr::ErrorCode::OK || response.status_code != 200)
        throw std::runtime_error("Voice provider request failed (HTTP " + std::to_string(response.status_code) + ")");
    const auto json = nlohmann::json::parse(body, nullptr, false);
    if (!json.contains("text") || !json["text"].is_string()) throw std::runtime_error("Invalid transcription response");
    return json.at("text").get<std::string>();
}
}

struct Service::Engine {
    std::unique_ptr<whisper_context, decltype(&whisper_free)> context{nullptr, whisper_free};

    std::string run(const Model& model, const std::string& language, const std::string& pcm, std::stop_token stop) {
        if (!context) {
            model.verify(model.path(), stop);
            if (stop.stop_requested()) return {};
            context.reset(whisper_init_from_file_with_params(model.path().c_str(), whisper_context_default_params()));
            if (!context) throw std::runtime_error("Could not load the voice model on this daemon");
        }
        if (stop.stop_requested()) return {};
        std::vector<float> samples(pcm.size() / 2);
        for (std::size_t i = 0; i < samples.size(); ++i) {
            const auto value = static_cast<unsigned char>(pcm[2*i]) | (static_cast<unsigned char>(pcm[2*i+1]) << 8);
            samples[i] = static_cast<std::int16_t>(value) / 32768.f;
        }
        auto params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
        params.n_threads = std::clamp(std::thread::hardware_concurrency(), 1u, 4u);
        // Avoid encoding 30 seconds of mostly padding for short dictations.
        // Each encoder frame spans 20 ms; leave at least one second of silence.
        const int frames = static_cast<int>(samples.size()) / 320 + 51;
        params.audio_ctx = std::min(whisper_n_audio_ctx(context.get()), (frames + 255) / 256 * 256);
        params.language = language.c_str();
        params.no_context = true;
        params.print_progress = params.print_realtime = params.print_timestamps = params.print_special = false;
        params.abort_callback = [](void* data) { return static_cast<std::stop_token*>(data)->stop_requested(); };
        params.abort_callback_user_data = &stop;
        if (whisper_full(context.get(), params, samples.data(), samples.size()) != 0)
            throw std::runtime_error("Local transcription failed");
        std::string text;
        for (int i = 0; i < whisper_full_n_segments(context.get()); ++i)
            text += whisper_full_get_segment_text(context.get(), i);
        return text;
    }
};

std::stop_source Service::transcribe(const Request& request, Completion done) {
    // Another integration may have switched from local to cloud while recording.
    if (!selected || request.model != selected->id) throw std::runtime_error("Voice model changed. Check Voice settings.");
    if (busy) throw std::runtime_error("The daemon is already transcribing another recording");
    auto key = selected->local() ? std::string{} : apiKey(*selected);
    idle.cancel();
    if (selected->local() && !engine) engine = std::make_shared<Engine>();
    inference = std::jthread([this, key = std::move(key), data = request.pcm, done = std::move(done)](std::stop_token stop) {
        std::string text, error;
        try {
            const auto pcm = decodePcm(data);
            if (!stop.stop_requested()) text = selected->local() ? engine->run(*selected, language, pcm, stop) :
                cloud(*selected, language, key, pcm, stop);
            if (text.find_first_not_of(" \t\r\n") == std::string::npos) throw std::runtime_error("No speech detected");
            text.erase(0, text.find_first_not_of(" \t\r\n"));
            text.resize(text.find_last_not_of(" \t\r\n") + 1);
            if (text.size() > 100000 || text.find('\0') != std::string::npos) throw std::runtime_error("Invalid transcription");
            nlohmann::json(text).dump(); // Reject invalid UTF-8 before writing to a peer.
        } catch (const std::exception& e) { error = e.what(); }
        asio::post(io, [this, stop, done, text = std::move(text), error = std::move(error)] {
            busy = false;
            if (stopping) return;
            if (engine) {
                idle.expires_after(std::chrono::minutes(2));
                idle.async_wait([this](const asio::error_code& e) { if (!e && !busy) engine.reset(); });
            }
            done(text, stop.stop_requested() ? "Dictation cancelled" : error);
        });
    });
    busy = true;
    return inference.get_stop_source();
}
}
