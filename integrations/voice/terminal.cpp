#include "transcription.hpp"
#include <iostream>
#include <memory>
#include <string_view>

int main(int argc, char** argv) {
    const bool live = argc == 4 && std::string_view(argv[3]) == "--live";
    if (!live && argc != 3) return 1;
    whisper_log_set([](ggml_log_level, const char*, void*) {}, nullptr);
    const std::unique_ptr<whisper_context, decltype(&whisper_free)> context(
        whisper_init_from_file_with_params(argv[1], whisper_context_default_params()), whisper_free);
    if (!context) return 1;

    // Preview requests and replies are prefixed with a native uint32 byte count.
    // A zero length switches back to the original full recording through EOF.
    std::vector<int16_t> pcm;
    while (live) {
        uint32_t bytes;
        if (!std::cin.read(reinterpret_cast<char*>(&bytes), sizeof(bytes))) return 1;
        if (!bytes) break;
        if (bytes % sizeof(int16_t) || bytes > MAX_SAMPLES * sizeof(int16_t)) return 1;
        pcm.resize(bytes / sizeof(int16_t));
        if (!std::cin.read(reinterpret_cast<char*>(pcm.data()), bytes)) return 1;
        const auto text = transcribe(context.get(), argv[2], pcm, true);
        const uint32_t size = text.size();
        std::cout.write(reinterpret_cast<const char*>(&size), sizeof(size));
        std::cout << text << std::flush;
    }
    pcm.resize(MAX_SAMPLES + 1);
    std::cin.read(reinterpret_cast<char*>(pcm.data()), pcm.size() * sizeof(int16_t));
    if (std::cin.gcount() % sizeof(int16_t) || !std::cin.eof()) return 1;
    pcm.resize(std::cin.gcount() / sizeof(int16_t));
    std::cout << transcribe(context.get(), argv[2], pcm, false);
}
