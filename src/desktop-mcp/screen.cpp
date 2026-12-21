#include "screen.hpp"
#include <xcb/xtest.h>
#include <xkbcommon/xkbcommon.h>
#include <openssl/evp.h>
#include <png.h>
#include <cstdlib>
#include <sstream>
#include <stdexcept>

namespace {
template<class T> auto reply(T* value) {
    if (!value) throw std::runtime_error("X server request failed");
    return std::unique_ptr<T, decltype(&std::free)>(value, std::free);
}

struct Key { uint8_t code; bool shift; };

// Resolve the complete input against the current X keyboard before emitting any
// events. Never silently replace characters or leave a partially typed string.
class Keyboard {
public:
    explicit Keyboard(xcb_connection_t* connection) {
        const auto* setup = xcb_get_setup(connection);
        first = setup->min_keycode;
        auto request = xcb_get_keyboard_mapping(connection, first, setup->max_keycode - first + 1);
        mapping.reset(xcb_get_keyboard_mapping_reply(connection, request, nullptr));
        if (!mapping || mapping->keysyms_per_keycode < 2) throw std::runtime_error("No keyboard mapping");
    }
    Key lookup(xkb_keysym_t symbol) const {
        const auto* keys = xcb_get_keyboard_mapping_keysyms(mapping.get());
        const auto size = xcb_get_keyboard_mapping_keysyms_length(mapping.get());
        const int stride = mapping->keysyms_per_keycode;
        for (int i = 0; symbol && i + 1 < size; i += stride) {
            for (int shift : {0, 1}) if (keys[i + shift] == symbol)
                return {static_cast<uint8_t>(first + i / stride), shift != 0};
        }
        throw std::invalid_argument("Key is not available on the desktop keyboard");
    }
private:
    uint8_t first;
    std::unique_ptr<xcb_get_keyboard_mapping_reply_t, decltype(&std::free)> mapping{nullptr, std::free};
};
}

Screen::Screen() : connection(xcb_connect(nullptr, nullptr), xcb_disconnect) {
    if (xcb_connection_has_error(connection.get())) throw std::runtime_error("Cannot connect to desktop");
    const auto* setup = xcb_get_setup(connection.get());
    root = xcb_setup_roots_iterator(setup).data;
    if (!root || root->root_depth != 24 || setup->image_byte_order != XCB_IMAGE_ORDER_LSB_FIRST ||
        width() * static_cast<long>(height()) > 1000000)
        throw std::runtime_error("Expected a 24-bit desktop up to one megapixel");
    const auto* extension = xcb_get_extension_data(connection.get(), &xcb_test_id);
    if (!extension || !extension->present) throw std::runtime_error("XTEST extension unavailable");
}

std::string Screen::screenshot() const {
    auto* x = connection.get();
    auto frame = reply(xcb_get_image_reply(x, xcb_get_image(x, XCB_IMAGE_FORMAT_Z_PIXMAP, root->root,
        0, 0, width(), height(), ~0u), nullptr));
    const int pixels = width() * height();
    if (xcb_get_image_data_length(frame.get()) != pixels * 4) throw std::runtime_error("Unexpected desktop pixel format");
    // Xvnc stores depth-24 pixels as BGRX. Drop the padding, not the colors.
    auto* bytes = xcb_get_image_data(frame.get());
    for (int i = 0; i < pixels; ++i)
        for (int j = 0; j < 3; ++j) bytes[3*i+j] = bytes[4*i+j];
    png_image image{};
    image.version = PNG_IMAGE_VERSION;
    image.width = width();
    image.height = height();
    image.format = PNG_FORMAT_BGR;
    image.flags = PNG_IMAGE_FLAG_FAST;
    png_alloc_size_t size = PNG_IMAGE_PNG_SIZE_MAX(image);
    std::vector<unsigned char> png(size);
    if (!png_image_write_to_memory(&image, png.data(), &size, 0, bytes, 0, nullptr))
        throw std::runtime_error("Cannot encode desktop screenshot");
    std::string encoded(4 * ((size + 2) / 3), '\0');
    EVP_EncodeBlock(reinterpret_cast<unsigned char*>(encoded.data()), png.data(), size);
    return encoded;
}

void Screen::send(const std::vector<Event>& events) {
    auto* x = connection.get();
    std::vector<xcb_void_cookie_t> requests;
    for (const auto& event : events) {
        requests.push_back(xcb_test_fake_input_checked(x, event.type, event.detail, XCB_CURRENT_TIME,
            root->root, event.x, event.y, 0));
    }
    // A single round trip fences the batch, including modifier/button releases.
    reply(xcb_get_input_focus_reply(x, xcb_get_input_focus(x), nullptr));
    for (const auto cookie : requests) {
        if (auto* error = xcb_request_check(x, cookie)) {
            std::free(error);
            throw std::runtime_error("X server rejected input; inspect the desktop before retrying");
        }
    }
}

void Screen::move(int x, int y) {
    send({{XCB_MOTION_NOTIFY, 0, static_cast<int16_t>(x), static_cast<int16_t>(y)}});
}

void Screen::click(int x, int y, int button, int count) {
    const auto code = static_cast<uint8_t>(button);
    std::vector<Event> events{{XCB_MOTION_NOTIFY, 0, static_cast<int16_t>(x), static_cast<int16_t>(y)}};
    for (int i = 0; i < count; ++i) {
        events.push_back({XCB_BUTTON_PRESS, code});
        events.push_back({XCB_BUTTON_RELEASE, code});
    }
    send(events);
}

void Screen::drag(int x, int y, int destX, int destY) {
    std::vector<Event> events{{XCB_MOTION_NOTIFY, 0, static_cast<int16_t>(x), static_cast<int16_t>(y)},
                              {XCB_BUTTON_PRESS, 1}};
    constexpr int STEPS = 12;
    for (int i = 1; i <= STEPS; ++i)
        events.push_back({XCB_MOTION_NOTIFY, 0, static_cast<int16_t>(x + (destX - x) * i / STEPS),
                          static_cast<int16_t>(y + (destY - y) * i / STEPS)});
    events.push_back({XCB_BUTTON_RELEASE, 1});
    send(events);
}

void Screen::key(const std::string& chord) {
    Keyboard keyboard(connection.get());
    std::vector<Event> events;
    std::istringstream input(chord);
    for (std::string name; std::getline(input, name, '+');) {
        if (name == "Ctrl") name = "Control_L";
        if (name == "Shift" || name == "Alt" || name == "Super") name += "_L";
        const auto key = keyboard.lookup(xkb_keysym_from_name(name.c_str(), XKB_KEYSYM_NO_FLAGS));
        if (key.shift) events.push_back({XCB_KEY_PRESS, keyboard.lookup(XKB_KEY_Shift_L).code});
        events.push_back({XCB_KEY_PRESS, key.code});
    }
    if (events.empty() || events.size() > 6 || chord.back() == '+') throw std::invalid_argument("Invalid key chord");
    for (auto i = events.size(); i > 0; --i) events.push_back({XCB_KEY_RELEASE, events[i-1].detail});
    send(events);
}

void Screen::type(const std::string& text) {
    Keyboard keyboard(connection.get());
    const auto shift = keyboard.lookup(XKB_KEY_Shift_L).code;
    std::vector<Event> events;
    for (const unsigned char ch : text) {
        if (ch < 32 || ch > 126) throw std::invalid_argument("Use printable ASCII; send Return and Tab via key");
        const auto key = keyboard.lookup(ch);
        if (key.shift) events.push_back({XCB_KEY_PRESS, shift});
        events.push_back({XCB_KEY_PRESS, key.code});
        events.push_back({XCB_KEY_RELEASE, key.code});
        if (key.shift) events.push_back({XCB_KEY_RELEASE, shift});
    }
    send(events);
}
