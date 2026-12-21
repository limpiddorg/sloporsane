#ifndef SOS_SCREEN_HPP
#define SOS_SCREEN_HPP

#include <xcb/xcb.h>
#include <memory>
#include <string>
#include <vector>

// Operates only on the local X display assigned at process launch.
class Screen {
public:
    Screen();
    int width() const { return root->width_in_pixels; }
    int height() const { return root->height_in_pixels; }
    std::string screenshot() const;
    void move(int x, int y);
    void click(int x, int y, int button, int count);
    void drag(int x, int y, int destX, int destY);
    void key(const std::string& chord);
    void type(const std::string& text);
private:
    struct Event { uint8_t type, detail; int16_t x = 0, y = 0; };
    void send(const std::vector<Event>& events);
    std::unique_ptr<xcb_connection_t, decltype(&xcb_disconnect)> connection;
    xcb_screen_t* root;
};

#endif // SOS_SCREEN_HPP
