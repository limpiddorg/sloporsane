#include "apps.hpp"
#include "screen.hpp"
#include <algorithm>
#include <cerrno>
#include <cctype>
#include <chrono>
#include <csignal>
#include <cstdlib>
#include <filesystem>
#include <fcntl.h>
#include <spawn.h>
#include <sstream>
#include <stdexcept>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <thread>
#include <unistd.h>
#include <utility>
#include <vector>

namespace {
using Json = nlohmann::json;
using Command = std::vector<std::string>;
using namespace std::chrono_literals;
namespace fs = std::filesystem;

struct Fd {
    int value;
    explicit Fd(int fd) : value(fd) {
        if (fd < 0) throw std::runtime_error("Cannot open desktop file or channel");
    }
    Fd(const Fd&) = delete;
    ~Fd() { close(value); }
};

std::string runtime() {
    const auto* path = std::getenv("XDG_RUNTIME_DIR");
    if (!path || *path != '/') throw std::runtime_error("No private desktop directory");
    return path;
}

// Keep every child in the desktop's process group, but never let it inherit
// the controller's MCP channel, X connection or private recording descriptors.
pid_t spawn(Command command, int output = -1, int input = -1) {
    std::vector<char*> argv;
    for (auto& arg : command) argv.push_back(arg.data());
    argv.push_back(nullptr);
    posix_spawn_file_actions_t actions;
    if (posix_spawn_file_actions_init(&actions)) throw std::runtime_error("Cannot prepare desktop command");
    const auto redirect = [&](int fd, int dest) {
        return fd < 0 ? posix_spawn_file_actions_addopen(&actions, dest, "/dev/null", O_RDWR, 0)
                      : posix_spawn_file_actions_adddup2(&actions, fd, dest);
    };
    pid_t pid;
    const bool failed = redirect(input, STDIN_FILENO) || redirect(output, STDOUT_FILENO) ||
        redirect(-1, STDERR_FILENO) || posix_spawn_file_actions_addclosefrom_np(&actions, 3) ||
        posix_spawnp(&pid, argv.front(), &actions, nullptr, argv.data(), environ);
    posix_spawn_file_actions_destroy(&actions);
    if (failed) throw std::runtime_error("Cannot start " + command.front());
    return pid;
}

void terminate(pid_t pid) {
    kill(pid, SIGKILL);
    while (waitpid(pid, nullptr, 0) < 0 && errno == EINTR) {}
}

bool succeeded(pid_t pid) {
    const auto deadline = std::chrono::steady_clock::now() + 3s;
    do {
        int status;
        const auto result = waitpid(pid, &status, WNOHANG);
        if (result == pid) return WIFEXITED(status) && WEXITSTATUS(status) == 0;
        if (result < 0 && errno != EINTR) return false;
        std::this_thread::sleep_for(10ms);
    } while (std::chrono::steady_clock::now() < deadline);
    terminate(pid);
    return false;
}

void run(Command command) {
    if (!succeeded(spawn(command)))
        throw std::runtime_error(command.front() + " failed; check the current desktop windows");
}

struct Application { const char* name; const char* command; };
constexpr Application APPLICATIONS[] = {
    {"browser", "firefox"}, {"files", "thunar"}, {"editor", "mousepad"},
    {"images", "ristretto"}, {"pdf", "atril"}, {"terminal", "xfce4-terminal"}
};

bool available(const char* command) {
    const auto* path = std::getenv("PATH");
    std::istringstream paths(path ? path : "");
    for (std::string dir; std::getline(paths, dir, ':');)
        if (access((fs::path(dir) / command).c_str(), X_OK) == 0) return true;
    return false;
}

const char* executable(const Application& app) {
    if (std::string_view(app.name) == "pdf" && !available(app.command)) return "evince";
    return app.command;
}

// Pin each directory while opening its child. A symlink swap between validation
// and creation must never turn a workspace export into an external write.
class Capture {
public:
    Capture(const std::string& path, const std::string& format) : path(path), directory(open(".", DIR_FLAGS)) {
        const fs::path file(path);
        if (file.is_absolute() || file.extension() != "." + format || path.contains('\0') ||
            path.find_first_of("\r\n") != std::string::npos)
            throw std::invalid_argument("Specify a relative workspace path ending in ." + format);
        for (const auto& part : file.parent_path()) {
            if (part == "..") throw std::invalid_argument("Cannot traverse outside the workspace");
            Fd next(openat(directory.value, part.c_str(), DIR_FLAGS));
            std::swap(directory.value, next.value);
        }
        name = file.filename();
        output = openat(directory.value, name.c_str(), O_WRONLY | O_CLOEXEC | O_NOFOLLOW | O_CREAT | O_EXCL, 0600);
        if (output < 0) throw std::runtime_error("Cannot create capture; use a new file in an existing workspace directory");
    }
    ~Capture() {
        if (output >= 0) {
            close(output);
            unlinkat(directory.value, name.c_str(), 0);
        }
    }
    void append(std::span<const unsigned char> bytes) {
        while (!bytes.empty()) {
            const auto count = write(output, bytes.data(), bytes.size());
            if (count < 0 && errno == EINTR) continue;
            if (count <= 0) throw std::runtime_error("Cannot write desktop capture");
            bytes = bytes.subspan(count);
        }
    }
    Json finish(bool includeLink = true) {
        if (close(std::exchange(output, -1))) throw std::runtime_error("Cannot finish desktop capture");
        if (!includeLink) return {{"savePath", path}};
        std::string link;
        constexpr char HEX[] = "0123456789ABCDEF";
        for (unsigned char ch : path) {
            if (std::isalnum(ch) || std::string_view("/_.-").contains(ch)) link += ch;
            else { link += '%'; link += HEX[ch >> 4]; link += HEX[ch & 15]; }
        }
        return {{"savePath", path}, {"link", "[Desktop capture](" + link + ")"}};
    }
private:
    static constexpr int DIR_FLAGS = O_DIRECTORY | O_PATH | O_NOFOLLOW | O_CLOEXEC;
    std::string path, name;
    Fd directory;
    int output = -1;
};
}

struct Apps::Recording {
    std::string format;
    Fd file{open(runtime().c_str(), O_TMPFILE | O_RDWR | O_CLOEXEC, 0600)};
    int control = -1;
    pid_t pid = -1;

    ~Recording() {
        if (pid > 0) terminate(pid);
        if (control >= 0) close(control);
    }
    void start(const std::string& requested) {
        format = requested;
        const auto* display = std::getenv("DISPLAY");
        if (!display || *display != ':') throw std::runtime_error("No local desktop to record");
        Command command{"ffmpeg", "-y", "-loglevel", "error", "-f", "x11grab", "-framerate", "10",
                        "-probesize", "32", "-i", display, "-threads", "2", "-flush_packets", "1"};
        if (format == "mp4") command.insert(command.end(), {"-c:v", "libx264", "-preset", "ultrafast", "-tune",
            "zerolatency", "-vf", "pad=ceil(iw/2)*2:ceil(ih/2)*2", "-pix_fmt", "yuv420p"});
        // FFmpeg needs a seekable output for MP4. Only the inherited descriptor
        // names this private runtime file, including during abrupt desktop stop.
        command.insert(command.end(), {"-f", format, "/proc/self/fd/1"});
        int pair[2];
        if (socketpair(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, pair)) throw std::runtime_error("Cannot control recorder");
        control = pair[0];
        Fd input(pair[1]);
        pid = spawn(std::move(command), file.value, input.value);
        const auto deadline = std::chrono::steady_clock::now() + 4s;
        do {
            if (!running()) break;
            struct stat info{};
            if (fstat(file.value, &info) == 0 && info.st_size > 64) return;
            std::this_thread::sleep_for(25ms);
        } while (std::chrono::steady_clock::now() < deadline);
        throw std::runtime_error("FFmpeg did not capture the desktop");
    }
    bool running() const {
        siginfo_t info{};
        return waitid(P_PID, pid, &info, WNOHANG | WNOWAIT | WEXITED) == 0 && !info.si_pid;
    }
    Json stop(Capture& output) {
        // Ask FFmpeg to flush and write the trailer, not just terminate it.
        send(control, "q", 1, MSG_NOSIGNAL);
        if (!succeeded(std::exchange(pid, -1))) throw std::runtime_error("FFmpeg could not finish the recording");
        unsigned char buffer[65536];
        for (;;) {
            const auto count = read(file.value, buffer, sizeof(buffer));
            if (count == 0) break;
            if (count < 0 && errno == EINTR) continue;
            if (count < 0) throw std::runtime_error("Cannot read desktop recording");
            output.append({buffer, static_cast<size_t>(count)});
        }
        return output.finish();
    }
};

Apps::Apps(const Screen& screen) : screen(screen) {}
Apps::~Apps() = default;

Json Apps::status() const {
    Json apps = Json::array();
    for (const auto& app : APPLICATIONS) if (available(executable(app))) apps.push_back(app.name);
    return {{"activeWindow", screen.windows(true)}, {"applications", apps}, {"recording", recording && recording->running()}};
}

Json Apps::windows(const Json& args) {
    const auto action = args.at("action").get<std::string>();
    if (action == "list" && args.size() == 1) return {{"windows", screen.windows()}};
    const auto id = std::to_string(args.at("id").get<unsigned>());
    if (std::ranges::none_of(screen.windows(), [&](const Json& w) { return w.at("id") == args.at("id"); }))
        throw std::invalid_argument("No such desktop window; list windows again");
    if (action == "focus" && args.size() == 2) run({"wmctrl", "-i", "-a", id});
    else if ((action == "move" || action == "resize") && args.size() == 4) {
        const auto pair = [&](const char* first, const char* second) {
            return std::to_string(args.at(first).get<int>()) + "," + std::to_string(args.at(second).get<int>());
        };
        const auto geometry = action == "move" ? pair("x", "y") + ",-1,-1" : "-1,-1," + pair("width", "height");
        run({"wmctrl", "-i", "-r", id, "-e", "0," + geometry});
    } else throw std::invalid_argument("Specify list, focus with id, move with id/x/y or resize with id/width/height");
    return {{"action", action}, {"id", args.at("id")}};
}

Json Apps::launch(const Json& args) {
    if (args.size() != 1) throw std::invalid_argument("Specify one application or URL");
    const auto name = args.contains("url") ? "browser" : args.at("app").get<std::string>();
    const auto app = std::ranges::find_if(APPLICATIONS, [&](const Application& item) { return item.name == name; });
    if (app == std::end(APPLICATIONS)) throw std::invalid_argument("Unknown desktop application");
    Command command{executable(*app)};
    if (name == "browser") {
        const auto url = args.value("url", "about:blank");
        if (args.contains("url")) {
            const auto host = url.starts_with("https://") ? 8u : url.starts_with("http://") ? 7u : 0u;
            if (!host || url.size() <= host || url.find_first_of("/?#", host) == host ||
                std::ranges::any_of(url, [](unsigned char ch) { return ch <= 32 || ch == 127 || ch == '\\'; }))
                throw std::invalid_argument("Specify an HTTP or HTTPS URL");
        }
        const auto profile = runtime() + "/firefox";
        fs::create_directory(profile);
        command.insert(command.end(), {"--profile", profile, "--new-window", url});
    } else if (name == "files") command.push_back(".");
    else if (name == "terminal") command.push_back("--disable-server");
    std::erase_if(children, [](pid_t pid) { return waitpid(pid, nullptr, WNOHANG) == pid; });
    children.push_back(spawn(std::move(command)));
    return {{"launched", name}};
}

Json Apps::record(const Json& args) {
    const auto action = args.at("action").get<std::string>();
    if (action == "start" && args.size() == 2) {
        if (recording) throw std::invalid_argument("Stop or cancel the current recording first");
        const auto format = args.at("format").get<std::string>();
        if (format != "gif" && format != "mp4") throw std::invalid_argument("Choose gif or mp4");
        auto next = std::make_unique<Recording>();
        next->start(format);
        recording = std::move(next);
        return {{"recording", true}, {"format", format}};
    }
    if (!recording) throw std::invalid_argument("No recording to stop or cancel");
    if (action == "cancel" && args.size() == 1) {
        recording.reset();
        return {{"recording", false}, {"cancelled", true}};
    }
    if (action != "stop" || args.size() != 2) throw std::invalid_argument("Specify start with format, stop with savePath or cancel");
    Capture output(args.at("savePath"), recording->format);
    auto finished = std::move(recording);
    auto result = finished->stop(output);
    result["recording"] = false;
    return result;
}

Json Apps::savePng(const std::string& path, std::span<const unsigned char> png, bool shared) {
    Capture output(path, "png");
    output.append(png);
    return output.finish(!shared);
}
