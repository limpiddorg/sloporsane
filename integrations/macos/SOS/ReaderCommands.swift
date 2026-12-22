import SwiftUI

enum ReaderCommand: String, CaseIterable, Identifiable {
    var id: String { rawValue }
    case palette = "Show Commands…"
    case tab = "New Tab"
    case newChat = "New Chat"
    case temporary = "New Temporary Chat"
    case flows = "Flows and Jobs…"
    case folder = "Open Folder…"
    case workspace = "Folders and Worktrees…"
    case worktrees = "Manage Worktrees…"
    case connections = "Connections…"
    case environment = "Environment Settings…"
    case disconnect = "Disconnect"
    case refresh = "Refresh Conversations"
    case resume = "Browse Conversations"
    case inspector = "Toggle Inspector"
    case older = "Older Messages"
    case newer = "Newer Messages"
    case latest = "Jump to Latest"
    case close = "Close Conversation"
}

struct ReaderActions {
    let available: Set<ReaderCommand>
    let run: @MainActor (ReaderCommand) -> Void

    @MainActor func perform(_ action: ReaderCommand) {
        if available.contains(action) { run(action) }
    }
}

extension FocusedValues {
    @Entry var readerActions: ReaderActions?
}

struct ReaderCommands: Commands {
    @Environment(\.openWindow) private var openWindow
    @FocusedValue(\.readerActions) private var actions

    var body: some Commands {
        CommandGroup(replacing: .newItem) {
            Button("New Window") { openWindow(id: "workspace") }.keyboardShortcut("n")
            button(.tab).keyboardShortcut("t")
            button(.newChat).keyboardShortcut("n", modifiers: [.command, .shift])
            button(.temporary)
            Divider()
            button(.folder).keyboardShortcut("o")
            button(.workspace).keyboardShortcut("o", modifiers: [.command, .shift])
            button(.connections).keyboardShortcut("k", modifiers: [.command, .shift])
            button(.environment).keyboardShortcut("e", modifiers: [.command, .shift])
            button(.disconnect)
        }
        CommandMenu("Conversation") {
            button(.palette).keyboardShortcut("k")
            button(.resume).keyboardShortcut("f")
            button(.flows).keyboardShortcut("f", modifiers: [.command, .shift])
            button(.refresh).keyboardShortcut("r")
            button(.inspector).keyboardShortcut("i", modifiers: [.command, .option])
            Divider()
            button(.older).keyboardShortcut("[")
            button(.newer).keyboardShortcut("]")
            button(.latest).keyboardShortcut(.downArrow, modifiers: [.command, .option])
            button(.close)
        }
    }

    private func button(_ action: ReaderCommand) -> some View {
        Button(action.rawValue) { actions?.perform(action) }
            .disabled(actions?.available.contains(action) != true)
    }
}

struct CommandPalette: View {
    let actions: ReaderActions
    @Environment(\.dismiss) private var dismiss
    @State private var query = ""
    @State private var selected: ReaderCommand?
    @FocusState private var searching: Bool

    private var matches: [ReaderCommand] {
        ReaderCommand.allCases.filter { $0 != .palette && actions.available.contains($0) &&
            (query.isEmpty || $0.rawValue.localizedStandardContains(query)) }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            TextField("Find a command", text: $query)
                .focused($searching).textFieldStyle(.roundedBorder).controlSize(.large)
                .onSubmit { if let action = selected ?? matches.first { choose(action) } }
                .onKeyPress(.downArrow) { move(1); return .handled }
                .onKeyPress(.upArrow) { move(-1); return .handled }
            ScrollViewReader { proxy in
                List(matches, id: \.self, selection: $selected) { action in
                    Button { choose(action) } label: {
                        Text(action.rawValue).frame(maxWidth: .infinity, alignment: .leading)
                            .padding(.vertical, 4).contentShape(Rectangle())
                    }.buttonStyle(.plain)
                }.listStyle(.plain)
                    .overlay { if matches.isEmpty { Text("No matching commands").foregroundStyle(.secondary) } }
                    .onChange(of: selected) { _, action in if let action { proxy.scrollTo(action) } }
            }
            HStack {
                Wordmark(width: 48)
                Spacer()
                Button("Cancel", role: .cancel) { dismiss() }.keyboardShortcut(.cancelAction)
            }
        }
        .font(.custom("DM Sans", size: 14)).padding(16).frame(width: 420, height: 350)
        .onAppear { searching = true; selected = matches.first }
        .onChange(of: matches) { _, value in selected = value.first }
    }

    private func move(_ step: Int) {
        guard !matches.isEmpty else { return }
        let index = selected.flatMap { matches.firstIndex(of: $0) } ?? 0
        selected = matches[(index + step + matches.count) % matches.count]
    }

    private func choose(_ action: ReaderCommand) {
        dismiss()
        actions.perform(action)
    }
}
