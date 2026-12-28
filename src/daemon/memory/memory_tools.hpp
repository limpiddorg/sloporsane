#ifndef SOS_MEMORY_TOOLS_HPP
#define SOS_MEMORY_TOOLS_HPP

#include "memory_mode.hpp"
#include <agent-runtime/agent.hpp>

Agent::MemorySource memoryTools(std::shared_ptr<std::atomic<MemoryMode>> access, std::string sessionId,
    std::filesystem::path workspace, bool implementation, bool allowWrites);

#endif // SOS_MEMORY_TOOLS_HPP
