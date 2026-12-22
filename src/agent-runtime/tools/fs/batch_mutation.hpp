#ifndef SOS_BATCH_MUTATION_HPP
#define SOS_BATCH_MUTATION_HPP

#include <filesystem>
#include <optional>
#include <stdexcept>
#include <string>
#include <vector>

struct ToolContext;

namespace fs_tools {
class IncompleteMutation : public std::runtime_error {
public:
    using std::runtime_error::runtime_error;
};

struct BatchChange {
    std::filesystem::path path;
    std::optional<std::filesystem::path> moveTo;
    std::optional<std::string> before; // Absent for additions.
    std::optional<std::string> after;  // Absent for deletions.
};

// Capture paths and identities before asking for edit permission. Under the
// mutation mutex, revalidate before opening the journal and apply inside it.
class BatchMutation {
public:
    ~BatchMutation();
    BatchMutation(const BatchMutation&) = delete;
    BatchMutation& operator=(const BatchMutation&) = delete;
    void revalidate(const ToolContext& context) const;
    void apply(const ToolContext& context) const;

private:
    struct Entry;
    explicit BatchMutation(std::vector<Entry> entries);
    std::vector<Entry> entries;
    friend BatchMutation prepareBatch(std::vector<BatchChange>, const ToolContext&);
};

BatchMutation prepareBatch(std::vector<BatchChange> changes, const ToolContext& context);
}

#endif // SOS_BATCH_MUTATION_HPP
