#include "screen.hpp"
#include <xcb/xfixes.h>
#include <xcb/xtest.h>
#include <xkbcommon/xkbcommon.h>
#include <openssl/evp.h>
#include <png.h>
#include <nlohmann/json.hpp>
#include <poll.h>
#include <algorithm>
#include <cerrno>
#include <chrono>
#include <cstdlib>
#include <cstring>
#include <functional>
#include <optional>
#include <sstream>
#include <stdexcept>
#include <string_view>

namespace {
template<class T> auto reply(T* value) {
    if (!value) throw std::runtime_error("X server request failed");
    return std::unique_ptr<T, decltype(&std::free)>(value, std::free);
}

auto capture(xcb_connection_t* x, xcb_window_t root, int left, int top, int width, int height) {
    auto frame = reply(xcb_get_image_reply(x, xcb_get_image(x, XCB_IMAGE_FORMAT_Z_PIXMAP, root,
        left, top, width, height, ~0u), nullptr));
    if (xcb_get_image_data_length(frame.get()) != width * height * 4)
        throw std::runtime_error("Unexpected desktop pixel format");
    return frame;
}

std::pair<int, int> drawCursor(xcb_connection_t* x, uint8_t* pixels, int left, int top, int width, int height) {
    auto cursor = reply(xcb_xfixes_get_cursor_image_reply(x, xcb_xfixes_get_cursor_image(x), nullptr));
    const auto* image = xcb_xfixes_get_cursor_image_cursor_image(cursor.get());
    const int dx = cursor->x - cursor->xhot - left, dy = cursor->y - cursor->yhot - top;
    // XFixes returns premultiplied ARGB; Xvnc stores depth-24 pixels as BGRX.
    for (int row = std::max(0, -dy); row < std::min<int>(cursor->height, height - dy); ++row) {
        for (int col = std::max(0, -dx); col < std::min<int>(cursor->width, width - dx); ++col) {
            const auto argb = image[row * cursor->width + col];
            auto* pixel = pixels + 4 * ((row + dy) * width + col + dx);
            for (int i = 0; i < 3; ++i)
                pixel[i] = ((argb >> (8 * i)) & 255) + pixel[i] * (255 - (argb >> 24)) / 255;
        }
    }
    return {cursor->x, cursor->y};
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

bool terminalFocused(xcb_connection_t* x, xcb_window_t root) {
    auto window = reply(xcb_get_input_focus_reply(x, xcb_get_input_focus(x), nullptr))->focus;
    // The focused widget may be a child of the window with WM_CLASS.
    for (int i = 0; i < 16 && window > XCB_INPUT_FOCUS_POINTER_ROOT && window != root; ++i) {
        auto property = reply(xcb_get_property_reply(x, xcb_get_property(x, false, window,
            XCB_ATOM_WM_CLASS, XCB_ATOM_STRING, 0, 128), nullptr));
        std::string_view names(static_cast<char*>(xcb_get_property_value(property.get())),
                               xcb_get_property_value_length(property.get()));
        if (names.contains("xfce4-terminal") || names.contains("Xfce4-terminal") ||
            names.contains("Gnome-terminal") || names.contains("XTerm") || names.contains("konsole")) return true;
        window = reply(xcb_query_tree_reply(x, xcb_query_tree(x, window), nullptr))->parent;
    }
    return false;
}

// X11 clipboard data lives with its owner. Keep its event stream independent
// of the main connection so applications can paste while MCP waits for input.
class Selection {
    using Clock = std::chrono::steady_clock;
    std::unique_ptr<xcb_connection_t, decltype(&xcb_disconnect)> connection{xcb_connect(nullptr, nullptr), xcb_disconnect};
    xcb_window_t window;
    xcb_atom_t clipboard, targets, utf8;

    xcb_atom_t atom(std::string_view name) const {
        auto* x = connection.get();
        return reply(xcb_intern_atom_reply(x, xcb_intern_atom(x, false, name.size(), name.data()), nullptr))->atom;
    }

    auto next(Clock::time_point deadline, std::stop_token stop = {}) const {
        auto* x = connection.get();
        pollfd fd{xcb_get_file_descriptor(x), POLLIN, 0};
        std::unique_ptr<xcb_generic_event_t, decltype(&std::free)> event{nullptr, std::free};
        while (!stop.stop_requested() && Clock::now() < deadline && !xcb_connection_has_error(x)) {
            event.reset(xcb_poll_for_event(x));
            if (event || (poll(&fd, 1, 50) < 0 && errno != EINTR)) break;
        }
        return event;
    }

public:
    Selection() {
        auto* x = connection.get();
        if (xcb_connection_has_error(x)) throw std::runtime_error("Cannot connect to desktop clipboard");
        window = xcb_generate_id(x);
        xcb_create_window(x, XCB_COPY_FROM_PARENT, window, xcb_setup_roots_iterator(xcb_get_setup(x)).data->root,
                          0, 0, 1, 1, 0, XCB_WINDOW_CLASS_INPUT_OUTPUT, XCB_COPY_FROM_PARENT, 0, nullptr);
        clipboard = atom("CLIPBOARD");
        targets = atom("TARGETS");
        utf8 = atom("UTF8_STRING");
    }

    xcb_window_t owner() const {
        auto* x = connection.get();
        return reply(xcb_get_selection_owner_reply(x, xcb_get_selection_owner(x, clipboard), nullptr))->owner;
    }

    std::optional<std::string> save() const {
        const auto previous = owner();
        if (!previous) return std::nullopt;
        auto* x = connection.get();
        xcb_convert_selection(x, window, clipboard, utf8, clipboard, XCB_CURRENT_TIME);
        xcb_flush(x);
        const auto deadline = Clock::now() + std::chrono::seconds(1);
        while (auto event = next(deadline)) {
            if ((event->response_type & 0x7f) != XCB_SELECTION_NOTIFY) continue;
            // Refuse to replace an unreadable or oversized clipboard rather than truncate it.
            auto data = reply(xcb_get_property_reply(x, xcb_get_property(x, true, window, clipboard,
                utf8, 0, xcb_get_maximum_request_length(x) - 8), nullptr));
            if (data->type != utf8 || data->format != 8 || data->bytes_after || owner() != previous) break;
            return std::string(static_cast<char*>(xcb_get_property_value(data.get())), xcb_get_property_value_length(data.get()));
        }
        throw std::runtime_error("Cannot preserve desktop clipboard; copy plain text or clear it before typing");
    }

    void claim(const std::string& text) const {
        auto* x = connection.get();
        if (text.size() > (xcb_get_maximum_request_length(x) - 8) * 4u)
            throw std::invalid_argument("Text is too large for the desktop clipboard");
        xcb_set_selection_owner(x, window, clipboard, XCB_CURRENT_TIME);
        if (owner() != window) throw std::runtime_error("Cannot own desktop clipboard");
    }

    void clear() const {
        xcb_set_selection_owner(connection.get(), XCB_NONE, clipboard, XCB_CURRENT_TIME);
        if (owner()) throw std::runtime_error("Cannot clear desktop clipboard");
    }

    void serve(const std::string& text, bool temporary, std::stop_token stop = {}) const {
        auto* x = connection.get();
        bool delivered = false;
        auto deadline = temporary ? Clock::now() + std::chrono::seconds(1) : Clock::time_point::max();
        while (auto event = next(deadline, stop)) {
            const auto type = event->response_type & 0x7f;
            if (type == XCB_SELECTION_CLEAR) break;
            if (type != XCB_SELECTION_REQUEST) continue;
            const auto& request = *reinterpret_cast<xcb_selection_request_event_t*>(event.get());
            auto property = request.property ? request.property : request.target;
            if (request.target == targets) {
                const xcb_atom_t formats[]{targets, utf8};
                xcb_change_property(x, XCB_PROP_MODE_REPLACE, request.requestor, property, XCB_ATOM_ATOM, 32, 2, formats);
            } else if (request.target == utf8) {
                delivered = true;
                xcb_change_property(x, XCB_PROP_MODE_REPLACE, request.requestor, property, utf8, 8, text.size(), text.data());
                // Some applications request the data more than once for one paste.
                if (temporary) deadline = std::min(deadline, Clock::now() + std::chrono::milliseconds(80));
            } else property = XCB_NONE;
            // SendEvent reads 32 bytes even though SelectionNotify is shorter.
            char response[32]{};
            const xcb_selection_notify_event_t notify{XCB_SELECTION_NOTIFY, 0, 0, request.time,
                request.requestor, clipboard, request.target, property};
            std::memcpy(response, &notify, sizeof(notify));
            xcb_send_event(x, false, request.requestor, XCB_EVENT_MASK_NO_EVENT, response);
            xcb_flush(x);
        }
        if (temporary && !delivered)
            throw std::runtime_error("Paste shortcut sent, but no application requested the text; inspect focus before continuing");
    }

    void persist(std::jthread& worker, std::string text) {
        worker = std::jthread([selection = std::move(*this), text = std::move(text)](std::stop_token stop) {
            selection.serve(text, false, stop);
        });
    }

    void restore(std::jthread& worker, std::optional<std::string> previous) {
        // Never reclaim ownership from another application. With no previous
        // text, disconnecting this temporary owner clears the selection.
        if (previous && owner() == window) persist(worker, std::move(*previous));
    }
};
}

Screen::Screen() : connection(xcb_connect(nullptr, nullptr), xcb_disconnect) {
    if (xcb_connection_has_error(connection.get())) throw std::runtime_error("Cannot connect to desktop");
    const auto* setup = xcb_get_setup(connection.get());
    root = xcb_setup_roots_iterator(setup).data;
    if (!root || root->root_depth != 24 || setup->image_byte_order != XCB_IMAGE_ORDER_LSB_FIRST)
        throw std::runtime_error("Expected a 24-bit desktop");
    refresh();
    const auto* extension = xcb_get_extension_data(connection.get(), &xcb_test_id);
    if (!extension || !extension->present) throw std::runtime_error("XTEST extension unavailable");
    auto* x = connection.get();
    reply(xcb_xfixes_query_version_reply(x, xcb_xfixes_query_version(x, 2, 0), nullptr));
}

void Screen::refresh() {
    auto* x = connection.get();
    auto geometry = reply(xcb_get_geometry_reply(x, xcb_get_geometry(x, root->root), nullptr));
    if (geometry->width > 1920 || geometry->height > 1200)
        throw std::runtime_error("Expected a desktop up to 1920x1200");
    screenWidth = geometry->width;
    screenHeight = geometry->height;
}

std::pair<int, int> Screen::pointer() const {
    auto* x = connection.get();
    auto position = reply(xcb_query_pointer_reply(x, xcb_query_pointer(x, root->root), nullptr));
    return {position->root_x, position->root_y};
}

nlohmann::json Screen::windows(bool activeOnly) const {
    using Json = nlohmann::json;
    auto* x = connection.get();
    const auto atom = [&](std::string_view name) {
        return reply(xcb_intern_atom_reply(x, xcb_intern_atom(x, false, name.size(), name.data()), nullptr))->atom;
    };
    const auto property = atom(activeOnly ? "_NET_ACTIVE_WINDOW" : "_NET_CLIENT_LIST");
    const auto title = atom("_NET_WM_NAME"), utf8 = atom("UTF8_STRING");
    auto list = reply(xcb_get_property_reply(x, xcb_get_property(x, false, root->root, property,
        XCB_ATOM_WINDOW, 0, activeOnly ? 1 : 1024), nullptr));
    Json result = Json::array();
    const auto* ids = static_cast<const xcb_window_t*>(xcb_get_property_value(list.get()));
    for (int i = 0; i < xcb_get_property_value_length(list.get()) / 4; ++i) {
        const auto id = ids[i];
        if (!id) continue;
        // XFWM reparents clients. Translate once to root coordinates, not relative
        // to the decoration. A just-closed dialog can disappear between requests.
        const auto geometry = xcb_get_geometry(x, id);
        const auto position = xcb_translate_coordinates(x, id, root->root, 0, 0);
        const auto name = xcb_get_property(x, false, id, title, utf8, 0, 256);
        std::unique_ptr<xcb_get_geometry_reply_t, decltype(&std::free)> size(xcb_get_geometry_reply(x, geometry, nullptr), std::free);
        std::unique_ptr<xcb_translate_coordinates_reply_t, decltype(&std::free)> origin(xcb_translate_coordinates_reply(x, position, nullptr), std::free);
        std::unique_ptr<xcb_get_property_reply_t, decltype(&std::free)> text(xcb_get_property_reply(x, name, nullptr), std::free);
        if (!size || !origin || !text) continue;
        std::string label(static_cast<char*>(xcb_get_property_value(text.get())), xcb_get_property_value_length(text.get()));
        Json window{{"id", id}, {"title", label}, {"x", origin->dst_x}, {"y", origin->dst_y},
                    {"width", size->width}, {"height", size->height}};
        if (activeOnly) return window;
        result.push_back(std::move(window));
    }
    return activeOnly ? Json(nullptr) : result;
}

uint64_t Screen::digest() const {
    auto frame = capture(connection.get(), root->root, 0, 0, width(), height());
    const auto* data = reinterpret_cast<const char*>(xcb_get_image_data(frame.get()));
    return std::hash<std::string_view>{}(std::string_view(data, width() * height() * 4)) ^ width();
}

std::string Screen::screenshot(int left, int top, int w, int h, int zoom, std::pair<int, int>* cursor) const {
    if (left < 0 || top < 0 || w < 1 || h < 1 || w > width() - left || h > height() - top ||
        zoom < 1 || zoom > 4)
        throw std::invalid_argument("Invalid screenshot region or zoom");
    auto frame = capture(connection.get(), root->root, left, top, w, h);
    auto* pixels = xcb_get_image_data(frame.get());
    if (cursor) *cursor = drawCursor(connection.get(), pixels, left, top, w, h);
    png_image image{};
    image.version = PNG_IMAGE_VERSION;
    image.width = w * zoom;
    image.height = h * zoom;
    image.format = PNG_FORMAT_BGR;
    image.flags = PNG_IMAGE_FLAG_FAST;
    std::vector<uint8_t> bytes(PNG_IMAGE_SIZE(image));
    auto* out = bytes.data();
    for (unsigned row = 0; row < image.height; ++row)
        for (unsigned col = 0; col < image.width; ++col)
            out = std::copy_n(pixels + 4 * (row / zoom * w + col / zoom), 3, out);
    png_alloc_size_t size = PNG_IMAGE_PNG_SIZE_MAX(image);
    std::vector<unsigned char> png(size);
    if (!png_image_write_to_memory(&image, png.data(), &size, 0, bytes.data(), 0, nullptr))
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
    if (text.size() > 128 || !std::ranges::all_of(text, [](unsigned char ch) { return ch >= 32 && ch <= 126; })) {
        Selection selection;
        auto previous = selection.save();
        selection.claim(text);
        try {
            clipboard("paste", {});
            selection.serve(text, true);
        } catch (...) {
            selection.restore(clipboardOwner, std::move(previous));
            throw;
        }
        selection.restore(clipboardOwner, std::move(previous));
        return;
    }
    Keyboard keyboard(connection.get());
    const auto shift = keyboard.lookup(XKB_KEY_Shift_L).code;
    std::vector<Event> events;
    for (const unsigned char ch : text) {
        const auto key = keyboard.lookup(ch);
        if (key.shift) events.push_back({XCB_KEY_PRESS, shift});
        events.push_back({XCB_KEY_PRESS, key.code});
        events.push_back({XCB_KEY_RELEASE, key.code});
        if (key.shift) events.push_back({XCB_KEY_RELEASE, shift});
    }
    send(events);
}

void Screen::clipboard(const std::string& action, const std::string& text) {
    if (action == "set") {
        Selection selection;
        selection.claim(text);
        selection.persist(clipboardOwner, text);
    } else if (action == "clear") Selection().clear();
    else if (action == "paste" || action == "copy") {
        const bool terminal = terminalFocused(connection.get(), root->root);
        if (action == "paste") key(terminal ? "Ctrl+Shift+v" : "Ctrl+v");
        else key(terminal ? "Ctrl+Shift+c" : "Ctrl+c");
    } else throw std::invalid_argument("Invalid clipboard action");
}
