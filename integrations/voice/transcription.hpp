#ifndef SOS_TRANSCRIPTION_HPP
#define SOS_TRANSCRIPTION_HPP

#include <whisper.h>
#include <algorithm>
#include <cstdint>
#include <string>
#include <thread>
#include <vector>

constexpr int MAX_RECORDING_SECONDS = 300;
constexpr int MAX_SAMPLES = WHISPER_SAMPLE_RATE * MAX_RECORDING_SECONDS;

inline std::string transcribe(whisper_context* context, const char* language,
                              const std::vector<int16_t>& pcm, bool preview) {
    if (pcm.empty() || pcm.size() > MAX_SAMPLES || std::all_of(pcm.begin(), pcm.end(), [](auto n) { return !n; }))
        return {};
    // Long digital silences can make Whisper skip speech near the end of a
    // window. Keep a second of each pause and every non-zero sample.
    std::vector<float> samples;
    samples.reserve(pcm.size());
    int silence = 0;
    for (auto sample : pcm) {
        silence = sample ? 0 : silence + 1;
        if (silence <= WHISPER_SAMPLE_RATE) samples.push_back(sample / 32768.f);
    }
    auto params = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    params.n_threads = std::clamp(std::thread::hardware_concurrency(), 1u, 4u);
    params.language = language;
    params.no_context = true;
    params.print_progress = params.print_realtime = params.print_timestamps = params.print_special = false;
    if (preview) {
        // Avoid encoding 30 seconds for a short rolling preview. Each encoder
        // position covers two mel frames. Leave padding for the latest word.
        params.audio_ctx = std::min(whisper_n_audio_ctx(context),
            static_cast<int>(samples.size()) / (2 * WHISPER_HOP_LENGTH) + 50);
        params.single_segment = true;
        params.temperature_inc = 0;
        params.greedy.best_of = 1;
    }
    if (whisper_full(context, params, samples.data(), samples.size()) != 0) return {};
    std::string result;
    for (int i = 0; i < whisper_full_n_segments(context); ++i)
        result += whisper_full_get_segment_text(context, i);
    return result;
}
#endif
