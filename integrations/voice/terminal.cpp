#include "transcription.hpp"
#include <iostream>

int main(int argc, char** argv) {
    if (argc != 3) return 1;
    std::vector<int16_t> pcm(MAX_SAMPLES + 1);
    std::cin.read(reinterpret_cast<char*>(pcm.data()), pcm.size() * sizeof(int16_t));
    if (std::cin.gcount() % sizeof(int16_t)) return 1;
    pcm.resize(std::cin.gcount() / sizeof(int16_t));
    std::cout << transcribe(argv[1], argv[2], pcm);
}
