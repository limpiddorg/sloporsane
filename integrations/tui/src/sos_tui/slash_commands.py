"""Command names shared by completion and local input validation."""

COMMAND_DESCRIPTIONS = {
    "/worktree": "Switch this conversation to a Git worktree, or create one from committed HEAD.",
    "/walkthrough": "Generate, update or open an illustrated explanation of Git changes.",
    "/mcps": "Add and manage MCP servers, trust, connections and credentials.",
    "/memory": "Read, edit and delete shared global and repository memories. Ctrl+R cycles the conversation memory mode.",
    "/btw": "Ask a side question without interrupting the main conversation.",
    "/compact": "Summarize the conversation to free up model context. The visible chat history is kept.",
    "/connect": "Connect an AI provider or replace its credentials. Other connected providers stay available.",
    "/daemon": "Choose the local daemon or add, select, and delete named remote connections.",
    "/flows": "Choose memory for new jobs of individual agents in saved flows.",
    "/model": "Choose the model, reasoning level and context limit. These preferences apply across sessions.",
    "/new": "Start a new conversation. Your current session remains available through /resume.",
    "/permissions": "Review and manage the permissions that control tool actions.",
    "/subsessions": "Enable or disable subsessions and set the maximum delegation depth.",
    "/voice": "Download or select a local dictation model. Press F8 in a draft to record.",
    "/recap": "Request a recap of the conversation to help you pick up where you left off.",
    "/resume": "Browse saved sessions and reopen a previous conversation.",
    "/undo": "Undo the last turn and restore journaled edits, not Bash file changes. The original message returns to the composer.",
    "/redo": "Restore an undone turn and its journaled edits without rerunning tools or restoring Bash file changes. A new message discards redo.",
}

COMMANDS = tuple(sorted(COMMAND_DESCRIPTIONS))


def matching_commands(text: str) -> tuple[str, ...]:
    prefix = text.lstrip()
    if not prefix.startswith("/") or any(character.isspace() for character in prefix):
        return ()
    return tuple(command for command in COMMANDS if command.startswith(prefix))
