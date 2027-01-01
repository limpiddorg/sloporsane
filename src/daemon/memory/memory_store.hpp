#ifndef SOS_MEMORY_STORE_HPP
#define SOS_MEMORY_STORE_HPP

#include <cstddef>
#include <filesystem>
#include <functional>
#include <string>
#include <vector>

struct MemoryEntry {
    std::string id, scope, title, description, content, date, sourceSession;
};

struct MemoryUpdate {
    MemoryEntry before, after;
};

void validateMemoryText(const std::string& value, const std::string& field, std::size_t limit);

// Bound to the active workspace, never to the inherited configuration workspace.
class MemoryStore {
public:
    static constexpr std::size_t MAX_TITLE_BYTES = 120;
    static constexpr std::size_t MAX_DESCRIPTION_BYTES = 400;
    static constexpr std::size_t MAX_CONTENT_BYTES = 16000;

    explicit MemoryStore(const std::filesystem::path& workspace);
    // Newest first. Summaries omit content; read retrieves the full entry.
    std::vector<MemoryEntry> list(const std::string& scope, std::size_t limit = 100) const;
    MemoryEntry read(const std::string& id) const;
    MemoryEntry save(const MemoryEntry& entry);
    MemoryUpdate update(const MemoryEntry& entry, const std::function<void()>& check = {});
    void remove(const std::string& id);

private:
    std::filesystem::path path;
    std::string repository;
    std::string scopeKey(const std::string& scope) const;
};

#endif // SOS_MEMORY_STORE_HPP
