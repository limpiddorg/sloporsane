#ifndef SOS_TURN_FILES_HPP
#define SOS_TURN_FILES_HPP

#include "git_snapshot.hpp"
#include "turn_snapshot.hpp"
#include <functional>
#include <memory>

// Owned by a session, used on one worker at a time. No runtime dependency on this type.
class TurnFiles {
public:
    enum class Policy { HistoryOnly, ExplicitFiles, GitSnapshot };
    explicit TurnFiles(std::filesystem::path directory, Policy policy = Policy::GitSnapshot);
    TurnSnapshot prepare(const std::filesystem::path& workspace, const std::filesystem::path& authorizedRoot);
    std::int64_t begin(TurnSnapshot snapshot);
    void resumeDiscussion(TurnSnapshot snapshot);
    void mutate(const std::vector<std::filesystem::path>& paths, const std::function<void()>& action,
        const std::function<void(const TurnSnapshot&)>& captured = {});
    void finish();
    std::string explanationId(const std::string& session, const std::string& userId) const;
    void switchWorkspace(const std::filesystem::path& workspace, const std::filesystem::path& root);
    TurnSnapshot boundary() const;
    std::vector<ImplementationDiff> diffs(const TurnSnapshot& snapshot) const;
    std::vector<ImplementationDiff> inspect(const std::optional<TurnSnapshot>& baseline = {}) const;
    void recordFlow(FlowChange change, const std::function<void()>& commit);
    using NavigateFlows = std::function<void(std::vector<FlowChange>, bool redo, bool resume)>;
    static Message navigate(const std::filesystem::path& directory, bool redo, const NavigateFlows& navigateFlows = {});
    void restoreImplementation(const TurnSnapshot& snapshot, bool forward = false) const;
    TurnSnapshot prepareContribution(const TurnSnapshot& original, const std::vector<ImplementationDiff>& diffs) const;
private:
    void checkpoint();
    std::string saveBlob(const std::string& bytes) const;
    std::string readBlob(const std::string& id) const;
    SnapshotFileState captureFile(const std::filesystem::path& path) const;
    std::string fileBytes(const SnapshotFileState& state) const;
    void restoreFile(const std::filesystem::path& path, const SnapshotFileState& state) const;
    std::filesystem::path directory, blobs;
    Policy policy;
    TurnSnapshot turn;
    std::unique_ptr<GitSnapshot> git;
};

#endif // SOS_TURN_FILES_HPP
