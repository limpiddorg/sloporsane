#ifndef SOS_MEMORY_MODE_HPP
#define SOS_MEMORY_MODE_HPP

#include <stdexcept>
#include <string_view>

enum class MemoryMode { OFF, READ_ONLY, READ_WRITE };

inline const char* memoryModeName(MemoryMode mode) {
    if (mode == MemoryMode::READ_ONLY) return "read_only";
    if (mode == MemoryMode::READ_WRITE) return "read_write";
    return "off";
}

inline MemoryMode parseMemoryMode(std::string_view value) {
    for (const auto mode : {MemoryMode::OFF, MemoryMode::READ_ONLY, MemoryMode::READ_WRITE})
        if (value == memoryModeName(mode)) return mode;
    throw std::invalid_argument("Expected off, read_only or read_write memory mode");
}

#endif // SOS_MEMORY_MODE_HPP
