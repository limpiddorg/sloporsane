#ifndef SOS_INTEGRATION_PEER_HPP
#define SOS_INTEGRATION_PEER_HPP

#include "../config.hpp"
#include "../permissions/execution_mode.hpp"
#include "../transport/message_channel.hpp"
#include <asio/steady_timer.hpp>
#include <filesystem>
#include <functional>
#include <map>
#include <memory>
#include <stdexcept>

struct IntegrationHealthSettings {
    std::chrono::milliseconds interval = daemon_config::INTEGRATION_PING_INTERVAL;
    std::chrono::milliseconds timeout = daemon_config::INTEGRATION_PONG_TIMEOUT;
};

class Integration;
struct CodexReading;
struct WorktreeSizeScan;

// Transport lifetime is independent of the session worker and its mailbox.
class IntegrationPeer : public std::enable_shared_from_this<IntegrationPeer> {
public:
    IntegrationPeer(asio::any_io_executor executor, std::unique_ptr<MessageChannel> channel, IntegrationHealthSettings health)
        : channel(std::move(channel)), health(health), timer(executor) {
        if (health.interval.count() <= 0 || health.timeout.count() <= 0)
            throw std::invalid_argument("Integration health durations must be positive");
    }

    bool isRemote() const { return channel->isRemote(); }
    bool newSessionsUseLaunchWorkspace() const { return isRemote() || kind == "web"; }
    std::filesystem::path launchWorkspace; // Follows this connection across session handoffs.
    bool implementationSummaries = false; // Wire preference follows this peer across session handoffs.
    bool textDeltas = false;
    std::string kind = "unknown";
    std::string terminalSessionId;
    nlohmann::json worktreePreview;
    using Cleanup = std::map<std::string, std::string>; // Offered paths and their creation identities.
    std::map<std::string, Cleanup> worktreeCleanups;
    std::uint64_t cleanupSequence = 0;
    const Cleanup& cleanup(const std::string& token) const {
        const auto group = worktreeCleanups.find(token);
        if (group == worktreeCleanups.end()) throw std::logic_error("Worktree cleanup expired. Reopen worktrees.");
        return group->second;
    }
    std::uint64_t previewSequence = 0;
    std::shared_ptr<WorktreeSizeScan> sizeScan;
    std::uint64_t sizeSequence = 0;
    unsigned sizeRequests = 0;
    bool readingWorktrees = false;
    ExecutionMode mode = ExecutionMode::SANE;
    bool joining = false;
    bool watchSessions = false;
    bool watchAttention = false;
    bool wantsSessionUpdates() const { return kind == "web" || watchSessions; }
    bool providerQuota = false;
    bool wantsCodexQuota() const { return providerQuota || kind == "web" || isRemote(); }
    std::optional<int> lastCodexRemaining;
    std::shared_ptr<const CodexReading> lastQuota;
    bool quotaChanged(std::optional<int> remaining, const std::shared_ptr<const CodexReading>& reading) const {
        return remaining != lastCodexRemaining || (providerQuota && reading != lastQuota);
    }
    bool pingDue() const { return due; }
    std::weak_ptr<Integration> owner;
    std::shared_ptr<void> desktopViewer;
    asio::awaitable<std::optional<nlohmann::json>> receive() { return channel->receive(); }
    asio::awaitable<void> send(nlohmann::json message) {
        // WebSocket writes already have a deadline. An unread Unix socket must
        // not block the shared mailbox indefinitely, including before a ping.
        if (isRemote()) co_return co_await channel->send(std::move(message));
        asio::steady_timer deadline(timer.get_executor(), health.timeout);
        deadline.async_wait([weak = weak_from_this()](const asio::error_code& error) {
            if (!error) if (auto self = weak.lock()) self->close();
        });
        co_await channel->send(std::move(message));
    }

    void close() {
        if (closed) return;
        closed = true;
        timer.cancel();
        channel->close();
    }

    void start(std::function<void()> ping, std::function<void()> expired) {
        onPing = std::move(ping);
        onExpired = std::move(expired);
        schedule();
    }

    void acknowledge(const std::string& id) {
        if (expected.empty() || id != expected) return;
        expected.clear();
        schedule();
    }

    nlohmann::json makePing() {
        due = false;
        expected = std::to_string(++sequence);
        timer.expires_after(health.timeout);
        timer.async_wait([self = shared_from_this()](const asio::error_code& error) {
            if (!error && !self->closed && !self->expected.empty()) self->onExpired();
        });
        return {{"type", "integration.ping"}, {"pingId", expected}};
    }

private:
    void schedule() {
        if (closed) return;
        timer.expires_after(health.interval);
        timer.async_wait([self = shared_from_this()](const asio::error_code& error) {
            if (!error && !self->closed) {
                self->due = true;
                self->onPing();
            }
        });
    }

    std::unique_ptr<MessageChannel> channel;
    IntegrationHealthSettings health;
    asio::steady_timer timer;
    std::function<void()> onPing, onExpired;
    std::uint64_t sequence = 0;
    std::string expected;
    bool due = false, closed = false;
};

#endif // SOS_INTEGRATION_PEER_HPP
