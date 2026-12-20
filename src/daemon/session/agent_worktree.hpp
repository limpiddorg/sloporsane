#ifndef SOS_AGENT_WORKTREE_HPP
#define SOS_AGENT_WORKTREE_HPP

#include <agent-runtime/core/process.hpp>
#include <nlohmann/json.hpp>

// User-visible Git workspaces, independent of Implement's disposable checkout.
class AgentWorktree {
public:
    explicit AgentWorktree(const std::filesystem::path& workspace);
    struct Location {
        std::filesystem::path root, primary;
    };
    static Location linkedLocation(const std::filesystem::path& workspace);
    std::filesystem::path primaryForMissing(const std::filesystem::path& workspace) const;
    nlohmann::json list() const;
    nlohmann::json deletionPlan(const std::vector<std::string>& paths) const;
    struct DiskUsage {
        std::uintmax_t bytes;
        bool partial;
    };
    static DiskUsage diskUsage(const std::filesystem::path& path, const std::function<void()>& checkCancelled = {});
    static std::string identity(const std::filesystem::path& path);
    void removeConfirmed(const nlohmann::json& target) const;
    std::filesystem::path create(const std::string& name) const;
    std::filesystem::path select(const std::filesystem::path& path) const;
    void remove(const std::filesystem::path& path, const std::vector<std::filesystem::path>& opened) const;
    static bool containsWorkspace(const std::filesystem::path& worktree, const std::filesystem::path& workspace);
private:
    std::string git(const std::vector<std::string>& arguments) const;
    std::filesystem::path repositoryStorageDirectory(const std::filesystem::path& primary) const;
    std::filesystem::path root;
};

#endif // SOS_AGENT_WORKTREE_HPP
