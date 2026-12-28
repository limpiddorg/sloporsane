package org.limpidd.sos.mobile

import kotlinx.serialization.json.JsonArray

internal enum class MemoryMode(val wire: String, val label: String, val explanation: String) {
    OFF("off", "Off", "The model cannot read or change memories."),
    READ_ONLY("read_only", "Read only", "The model can read but not change memories."),
    READ_WRITE("read_write", "Read & Write", "The model can read, save, update and delete memories."),
}

internal val MobileState.memoryMode: MemoryMode
    get() = MemoryMode.entries.firstOrNull { it.wire == info.str("memoryMode") } ?: MemoryMode.OFF

internal enum class MemoryScope(val wire: String, val label: String, val reach: String) {
    GLOBAL("global", "Global", "All repositories and workspaces"),
    REPOSITORY("repository", "Repository", "Current repository · All worktrees"),
}

internal data class MemoryDraft(val title: String, val description: String, val content: String) {
    constructor(memory: Record) : this(memory.str("title"), memory.str("description"), memory.str("content"))
}

private fun MobileController.checkMemoryTarget(target: MobileState) {
    val current = state.value
    require(current.sessionReady && current.endpoint == target.endpoint && current.sessionId == target.sessionId &&
        current.info.str("workspace") == target.info.str("workspace")) { "The conversation or workspace changed." }
    // Older daemons close the connection on an unknown request type.
    check("memoryMode" in current.info) { "Update the daemon to use memory." }
}

internal suspend fun MobileController.setMemoryMode(target: MobileState, mode: MemoryMode) {
    checkMemoryTarget(target)
    val reply = ask("memory.set", "memoryMode" to mode.wire)
    check(reply.kind == "memory.updated" && reply.obj("info").str("memoryMode") == mode.wire) {
        "The daemon did not confirm the memory mode."
    }
}

internal suspend fun MobileController.listMemories(target: MobileState, scope: MemoryScope): List<Record> {
    checkMemoryTarget(target)
    val reply = ask("memory.list", "scope" to scope.wire)
    check(reply.kind == "memory.listed" && reply.str("scope") == scope.wire && reply["memories"] is JsonArray) {
        "Could not load memories."
    }
    return reply.items("memories")
}

internal suspend fun MobileController.readMemory(target: MobileState, scope: MemoryScope, id: String): Record {
    checkMemoryTarget(target)
    return ask("memory.read", "id" to id).confirmedMemory("memory.detail", scope, id)
}

internal suspend fun MobileController.updateMemory(target: MobileState, scope: MemoryScope, id: String, draft: MemoryDraft): Record {
    checkMemoryTarget(target)
    return ask("memory.update", "id" to id, "title" to draft.title, "description" to draft.description,
        "content" to draft.content).confirmedMemory("memory.saved", scope, id)
}

private fun Record.confirmedMemory(expected: String, scope: MemoryScope, id: String): Record {
    val memory = obj("memory")
    check(kind == expected && memory.str("id") == id && memory.str("scope") == scope.wire && "content" in memory) {
        "The daemon did not return the requested memory."
    }
    return memory
}

internal suspend fun MobileController.deleteMemory(target: MobileState, id: String) {
    checkMemoryTarget(target)
    val reply = ask("memory.delete", "id" to id)
    check(reply.kind == "memory.deleted" && reply.str("id") == id) { "The daemon did not confirm deletion." }
}
