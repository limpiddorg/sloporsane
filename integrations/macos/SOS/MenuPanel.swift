import SwiftUI

struct MenuPanel: View {
    let model: WorkspaceModel
    let perform: (MenuAction) -> Void
    let close: () -> Void
    @State private var selected: String?
    @FocusState private var focused: Bool

    private var commands: [(title: String, icon: String, action: MenuAction)] {
        var rows: [(String, String, MenuAction)] = []
        if model.current != nil && model.catalog.ready {
            rows.append(("New Chat", "square.and.pencil", .newChat))
            if model.catalog.capabilities.contains("agent_flows") {
                rows.append(("Flows and Jobs…", "point.3.connected.trianglepath.dotted", .flows))
            }
        }
        rows += [("Open Folder…", "folder", .folder), ("Connections…", "network", .connections),
                 ("Settings…", "gearshape", .settings), ("Show SOS", "macwindow", .show)]
        return rows
    }

    var body: some View {
        let activity = MenuActivity(model)
        let ids = (activity.attention + activity.running).filter { $0.action != nil }.map(\.id) + commands.map(\.title)
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 12) {
                Wordmark(width: 59)
                if let active = model.current {
                    VStack(alignment: .leading, spacing: 4) {
                        Text(active.target.label).font(.custom("DM Sans", size: 14).bold()).lineLimit(1).truncationMode(.middle)
                        Text(active.workspace.path).lineLimit(1).truncationMode(.middle).foregroundStyle(.secondary).font(.caption)
                    }.help("\(active.target.label)\n\(active.workspace.path)")
                } else {
                    Text(model.progress ?? "Not connected").font(.custom("DM Sans", size: 14).bold())
                }
            }
            List(selection: $selected) {
                if model.current == nil {
                    if model.progress == nil {
                        Text("Open a folder or connect to a daemon to see activity.").foregroundStyle(.secondary)
                    }
                } else {
                    if let failure = model.catalog.failure ?? model.flows.failure {
                        HStack(spacing: 8) {
                            Text(verbatim: failure).foregroundStyle(Color.slop).lineLimit(3).help(failure)
                            Spacer(minLength: 0)
                            Button("Refresh") {
                                model.catalog.refresh()
                                model.flows.refresh()
                            }.buttonStyle(.bordered).controlSize(.small).disabled(model.flows.busy)
                        }
                    }
                    if model.catalog.ready {
                        section("Needs Attention", activity.attention, empty: "Nothing needs attention.")
                        section("Running", activity.running, empty: "No work in progress.")
                    } else if model.catalog.failure == nil {
                        ProgressView("Loading activity…").controlSize(.small)
                    }
                }
                Section("Quick Actions") {
                    ForEach(commands, id: \.title) { command in
                        Button { choose(command.title) } label: {
                            HStack(spacing: 8) {
                                Label(command.title, systemImage: command.icon)
                                Spacer(minLength: 0)
                                if command.action == .flows, model.flows.jobs.contains(where: \.unread) {
                                    Signal(.unread).foregroundStyle(Color.seaGlass)
                                        .accessibilityElement().accessibilityLabel("Unread results")
                                }
                            }.frame(minHeight: 24).contentShape(Rectangle())
                        }.buttonStyle(.plain).tag(command.title)
                    }
                }
                UsageView(store: model.quota)
            }
            .listStyle(.sidebar).focused($focused)
            .onAppear { focused = true }
            .onChange(of: ids, initial: true) { _, choices in
                if selected.map(choices.contains) != true { selected = choices.first }
            }
            .onKeyPress(.return) {
                guard let selected else { return .ignored }
                choose(selected)
                return .handled
            }
            HStack {
                Text("↑ ↓ Select · Return Open").font(.caption).foregroundStyle(.secondary)
                    .accessibilityLabel("Use up and down arrows to select, then Return to open.")
                Spacer()
                Button("Quit SOS") { NSApp.terminate(nil) }.keyboardShortcut("q")
            }
        }
        .padding(12).frame(width: 350, height: 490)
        .background(alignment: .bottom) { ASCIIWater().frame(height: 54).opacity(0.16) }
        .onExitCommand(perform: close)
    }

    private func section(_ title: String, _ events: [MenuEvent], empty: String) -> some View {
        Section(title) {
            if events.isEmpty {
                Text(empty).foregroundStyle(.secondary)
            }
            ForEach(events) { event in
                Button { choose(event.id) } label: {
                    HStack(spacing: 8) {
                        VStack(alignment: .leading, spacing: 4) {
                            Text(verbatim: event.title).font(.custom("DM Sans", size: 14).weight(.medium)).lineLimit(1)
                            HStack(spacing: 8) {
                                Text(event.status)
                                if event.agents > 0 { Text("\(event.agents) \(event.agents == 1 ? "agent" : "agents")") }
                                if let start = event.started { Text(start, style: .timer).monospacedDigit() }
                            }.font(.caption)
                            if !event.workspace.isEmpty {
                                Text(event.workspace).lineLimit(1).truncationMode(.middle).foregroundStyle(.secondary).font(.caption)
                            }
                        }
                        Spacer(minLength: 0)
                        if event.action != nil {
                            Image(systemName: "chevron.right").font(.caption).foregroundStyle(.secondary).accessibilityHidden(true)
                        }
                    }.padding(.vertical, 4).contentShape(Rectangle())
                }.buttonStyle(.plain).tag(event.id).disabled(event.action == nil).selectionDisabled(event.action == nil)
                    .help(event.action == nil ? "Waiting for up-to-date Flow results." : "Open \(event.title)\n\(event.workspace)")
            }
        }
    }

    private func choose(_ id: String) {
        if let command = commands.first(where: { $0.title == id }) { perform(command.action); return }
        let activity = MenuActivity(model)
        if let action = (activity.attention + activity.running).first(where: { $0.id == id })?.action {
            perform(action)
        }
    }
}
