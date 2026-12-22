#ifndef SOS_OUTPUT_TEXT_HPP
#define SOS_OUTPUT_TEXT_HPP

#include <functional>
#include <string>

struct OutputTextDelta {
    std::size_t outputIndex, contentIndex;
    std::string text;
};

using OutputTextHandler = std::function<void(OutputTextDelta)>;

#endif // SOS_OUTPUT_TEXT_HPP
