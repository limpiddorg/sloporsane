#ifndef SOS_QUESTION_STATE_HPP
#define SOS_QUESTION_STATE_HPP

#include <agent-runtime/core/cancellation.hpp>
#include <agent-runtime/tools/tool.hpp>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <functional>
#include <mutex>
#include <optional>
#include <stdexcept>
#include <string>
#include <variant>
#include <vector>

struct QuestionEvent {
    std::string id, question;
    std::vector<std::string> options;
    std::filesystem::path workdir;
    BashPromptFields fields;
};

// The worker waits without blocking Asio. A reply is correlated to this
// context's one pending question, even when the transport moves between contexts.
class QuestionState {
    using Answer = std::variant<std::size_t, BashPromptValues>;
public:
    std::string ask(const std::string& question, const std::vector<std::string>& options,
        const std::function<void()>& check, const std::function<void(QuestionEvent)>& notify) {
        return options.at(std::get<std::size_t>(wait({{}, question, options, {}, {}}, check, notify)));
    }
    BashPromptValues askBash(const std::string& command, const std::filesystem::path& cwd, const BashPromptFields& fields,
        const std::function<void()>& check, const std::function<void(QuestionEvent)>& notify) {
        return std::get<BashPromptValues>(wait({{}, command, {}, cwd, fields}, check, notify));
    }
    void reply(const std::string& id, std::optional<std::size_t> choice) {
        std::lock_guard lock(mutex);
        if (!pending || pending->id != id || answer || !pending->fields.empty() || (choice && *choice >= pending->options.size()))
            throw std::invalid_argument("Question is no longer pending or choice is invalid");
        replyLocked(choice ? std::optional<Answer>(*choice) : std::nullopt);
    }
    void replyBash(const std::string& id, const std::optional<BashPromptValues>& values, const std::function<void()>& cancel) {
        std::lock_guard lock(mutex);
        if (!pending || pending->id != id || answer || pending->fields.empty())
            throw std::invalid_argument("Bash prompt is no longer pending");
        if (values) {
            if (values->size() != pending->fields.size()) throw std::invalid_argument("Bash prompt reply does not match the requested fields");
            for (const auto& [name, value] : *values)
                if (!pending->fields.contains(name) || value.size() > 4096 || value.find('\0') != std::string::npos)
                    throw std::invalid_argument("Invalid Bash prompt reply");
        } else cancel();
        replyLocked(values ? std::optional<Answer>(*values) : std::nullopt);
    }
    void close() {
        std::lock_guard lock(mutex);
        closed = true;
        changed.notify_all();
    }
private:
    void replyLocked(std::optional<Answer> value) {
        answer.emplace(std::move(value));
        changed.notify_all();
    }
    Answer wait(QuestionEvent event, const std::function<void()>& check, const std::function<void(QuestionEvent)>& notify) {
        std::unique_lock lock(mutex);
        if (closed) throw core::Cancelled();
        if (pending) throw std::logic_error("A question is already pending");
        event.id = std::to_string(++sequence);
        pending = event;
        answer.reset();
        try {
            lock.unlock();
            notify(std::move(event));
            lock.lock();
            while (!answer && !closed) {
                lock.unlock();
                if (check) check();
                lock.lock();
                changed.wait_for(lock, std::chrono::milliseconds(20), [&] { return answer.has_value() || closed; });
            }
            if (closed || !*answer) throw core::Cancelled();
            auto result = std::move(**answer);
            pending.reset();
            answer.reset();
            return result;
        } catch (...) {
            if (!lock.owns_lock()) lock.lock();
            pending.reset();
            answer.reset();
            throw;
        }
    }
    std::mutex mutex;
    std::condition_variable changed;
    std::optional<QuestionEvent> pending;
    std::optional<std::optional<Answer>> answer;
    inline static std::atomic<std::uint64_t> sequence{0};
    bool closed = false;
};

#endif // SOS_QUESTION_STATE_HPP
