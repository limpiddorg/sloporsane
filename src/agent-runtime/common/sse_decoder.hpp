#ifndef SOS_SSE_DECODER_HPP
#define SOS_SSE_DECODER_HPP

#include <functional>
#include <string>
#include <string_view>
#include <utility>

// Decode SSE framing only. The consumer handles JSON and protocol-specific events.
// Each data view is valid only for the duration of the callback.
class SseDecoder {
public:
    explicit SseDecoder(std::function<void(std::string_view)> consume) : consume(std::move(consume)) {}
    void feed(std::string_view bytes);
    void finish();
private:
    void readLine();
    void flush();
    std::function<void(std::string_view)> consume;
    std::string line, data;
    bool first = true, skipLF = false;
};

void forEachSseData(std::string_view stream, const std::function<void(std::string_view)>& consume);

#endif // SOS_SSE_DECODER_HPP
