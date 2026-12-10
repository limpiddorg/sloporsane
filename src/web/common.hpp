#ifndef SOS_WEB_COMMON_HPP
#define SOS_WEB_COMMON_HPP

#include <boost/asio.hpp>
#include <boost/asio/ssl.hpp>
#include <boost/beast.hpp>
#include <boost/beast/ssl.hpp>
#include <nlohmann/json.hpp>
#include <filesystem>
#include <fstream>
#include <iostream>
#include <memory>

namespace sos::web {
namespace net = boost::asio;
namespace ssl = net::ssl;
namespace beast = boost::beast;
namespace http = beast::http;
namespace ws = beast::websocket;
using Tcp = net::ip::tcp;
using Unix = net::local::stream_protocol;
using Tls = beast::ssl_stream<beast::tcp_stream>;
using Json = nlohmann::json;
using namespace std::chrono_literals;
constexpr std::size_t MAX_FRAME_BYTES = 16 * 1024 * 1024;
constexpr std::size_t MAX_QUEUE_BYTES = 32 * 1024 * 1024;
constexpr std::size_t MAX_BROWSER_QUEUE_FRAMES = 1024;
constexpr std::size_t MAX_INTEGRATIONS = 32;
constexpr auto IO_TIMEOUT = 5s;
constexpr std::string_view LAUNCH_HEADER = "X-SOS-Web-Launch";
constexpr int MAX_JSON_DEPTH = 128;

inline void close(Tls& stream) {
    boost::system::error_code ignored;
    beast::get_lowest_layer(stream).socket().close(ignored);
}
inline Json readConfig(const std::filesystem::path& path) {
    std::ifstream input(path);
    if (!input) throw std::runtime_error("Cannot read web configuration");
    return Json::parse(input);
}
inline Json parseMessage(std::string_view text) {
    return Json::parse(text, [](int depth, Json::parse_event_t, Json&) {
        if (depth > MAX_JSON_DEPTH) throw std::invalid_argument("JSON nesting limit exceeded");
        return true;
    });
}
}
#endif
