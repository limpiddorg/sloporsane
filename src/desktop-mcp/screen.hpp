#ifndef SOS_SCREEN_HPP
#define SOS_SCREEN_HPP

#include <xcb/xcb.h>
#include <nlohmann/json_fwd.hpp>
#include <memory>
#include <string>
#include <thread>
#include <utility>
#include <vector>

// Operates only on the local X display assigned at process launch.
class Screen {
public:
    Screen();
    void refresh();
    int width() const { return screenWidth; }
    int height() const { return screenHeight; }
    std::string screenshot(int x, int y, int width, int height, int zoom, std::pair<int, int>* cursor) const;
    uint64_t digest() const;
    std::pair<int, int> pointer() const;
    nlohmann::json windows(bool activeOnly = false) const;
    void move(int x, int y);
    void click(int x, int y, int button, int count);
    void drag(int x, int y, int destX, int destY);
    void key(const std::string& chord);
    void type(const std::string& text);
    void clipboard(const std::string& action, const std::string& text);
private:
    struct Event { uint8_t type, detail; int16_t x = 0, y = 0; };
    void send(const std::vector<Event>& events);
    std::unique_ptr<xcb_connection_t, decltype(&xcb_disconnect)> connection;
    xcb_screen_t* root;
    int screenWidth, screenHeight;
    std::jthread clipboardOwner;
};

#endif // SOS_SCREEN_HPP
