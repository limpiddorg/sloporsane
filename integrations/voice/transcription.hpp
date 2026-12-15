#ifndef SOS_TRANSCRIPTION_HPP
#define SOS_TRANSCRIPTION_HPP

#include <whisper.h>
#include <algorithm>
#include <cstdint>
#include <memory>
#include <string>
#include <thread>
#include <vector>

constexpr int MAX_SAMPLES = 16000 * 60;

// Both clients supply mono PCM16, not paths to recordings. No transcript logging.
inline std::string transcribe(const char* model, const char* language, const std::vector<int16_t>& pcm,
                              ggml_abort_callback abort = nullptr, void* data = nullptr) {
    if (pcm.empty() || pcm.size() > MAX_SAMPLES || std::all_of(pcm.begin(), pcm.end(), [](auto n) { return !n; }))
        return {};
    std::vector<float> samples(pcm.size());
    std::transform(pcm.begin(), pcm.end(), samples.begin(), [](auto n) { return n / 32768.f; });
    whisper_log_set([](ggml_log_level, const char*, void*) {}, nullptr);
    const std::unique_ptr<whisper_context, decltype(&whisper_free)> context(
        whisper_init_from_file_with_params(model, whisper_context_default_params()), whisper_free);
    if (!context) return {};
    auto params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    params.n_threads = std::clamp(std::thread::hardware_concurrency(), 1u, 4u);
    params.language = language;
    params.no_context = true;
    params.print_progress = params.print_realtime = params.print_timestamps = params.print_special = false;
    params.abort_callback = abort;
    params.abort_callback_user_data = data;
    if (whisper_full(context.get(), params, samples.data(), samples.size()) != 0) return {};
    std::string result;
    for (int i = 0; i < whisper_full_n_segments(context.get()); ++i)
        result += whisper_full_get_segment_text(context.get(), i);
    return result;
}
#endif
