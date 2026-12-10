#ifndef SOS_PREPARATION_DEADLINE_HPP
#define SOS_PREPARATION_DEADLINE_HPP

#include <algorithm>
#include <chrono>
#include <functional>
#include <stdexcept>
#include <agent-runtime/core/cancellation.hpp>

class PreparationTimedOut : public std::runtime_error {
public:
    PreparationTimedOut() : std::runtime_error("Implement could not start: preparing the workspace took longer than 60 seconds. Try excluding generated files or choosing a smaller workspace.") {}
};

struct PreparationDeadline {
    using Clock = std::chrono::steady_clock;
    Clock::time_point expires = Clock::time_point::max();
    std::function<bool()> stopRequested;

    bool active() const { return expires != Clock::time_point::max() || bool(stopRequested); }
    void check() const {
        if (Clock::now() >= expires) throw PreparationTimedOut{};
        if (stopRequested && stopRequested()) throw core::Cancelled{};
    }
    auto timeout(std::chrono::milliseconds normal) const {
        check();
        if (expires == Clock::time_point::max()) return normal;
        const auto remaining = expires - Clock::now();
        if (remaining <= Clock::duration::zero()) throw PreparationTimedOut{};
        return std::min(normal, std::chrono::ceil<std::chrono::milliseconds>(remaining));
    }
};

#endif // SOS_PREPARATION_DEADLINE_HPP
