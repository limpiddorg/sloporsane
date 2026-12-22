#include "sse_decoder.hpp"

void SseDecoder::feed(std::string_view bytes) {
    while (!bytes.empty()) {
        if (std::exchange(skipLF, false) && bytes.front() == '\n') bytes.remove_prefix(1);
        const auto end = bytes.find_first_of("\r\n");
        line.append(bytes.substr(0, end));
        if (end == std::string_view::npos) return;
        skipLF = bytes[end] == '\r';
        bytes.remove_prefix(end + 1);
        readLine();
    }
}

void SseDecoder::readLine() {
    std::string_view value = line;
    if (std::exchange(first, false) && value.starts_with("\xEF\xBB\xBF")) value.remove_prefix(3);
    if (value.empty()) flush();
    else if (value == "data" || value.starts_with("data:")) {
        value.remove_prefix(value == "data" ? 4 : 5);
        if (value.starts_with(' ')) value.remove_prefix(1);
        data.append(value);
        data += '\n';
    }
    line.clear();
}

void SseDecoder::flush() {
    if (data.empty()) return;
    data.pop_back(); // SSE removes the final field's newline.
    consume(data);
    data.clear();
}

void SseDecoder::finish() {
    if (!line.empty()) readLine();
    flush(); // Preserve support for a final frame without an extra blank line.
}

void forEachSseData(std::string_view stream, const std::function<void(std::string_view)>& consume) {
    SseDecoder decoder(consume);
    decoder.feed(stream);
    decoder.finish();
}
