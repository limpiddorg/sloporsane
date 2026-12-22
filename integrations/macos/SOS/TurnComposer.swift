import SwiftUI

struct TemporaryNotice: View {
    var body: some View {
        Text("This conversation and linked Implement histories are deleted after 30 seconds idle with no clients attached, unread completion or pending input. Leaving does not stop work.")
            .foregroundStyle(.secondary).font(.callout).frame(maxWidth: 480).padding(16)
    }
}

struct TurnComposer: View {
    let reader: SessionReader
    @Bindable var position: ReadingPosition
    let commands: ReaderActions
    let compactHeight: Bool
    @State private var noticeHeight: CGFloat = 0
    @State private var selected = 0
    @State private var hidden = false
    @State private var focus = DraftFocus()
    @State private var available = CGSize.zero
    @State private var repositoryLabel: String?
    @State private var dictation: DictationDraft?
    @State private var confirmingStop = false
    @FocusState private var editingPending: Bool

    private var turn: TurnControls { reader.turn }
    private var catalog: ComposerCommands { reader.composerCommands }
    private var ink: Color { reader.attachedInSlop ? .slop : .sane }
    private var compact: Bool { available.width < 400 }
    private var canDictate: Bool { reader.discussion && !turn.busy && !position.readingFiles }
    private var working: Bool { reader.live.executing || turn.pending?.type == "message.send" || turn.summary != nil }
    private var sendTicks: [Date] {
        let now = Date.now
        return (0...turn.secondsLeft()).map { now.addingTimeInterval(Double($0)) }
    }
    private var choices: [DraftSuggestion] {
        guard focus.active, !focus.composing, !hidden, reader.discussion, available.height >= 72,
              position.draft.contains("/") || position.draft.contains(">") else { return [] }
        return DraftSuggestion.choices(position.draft, selection: position.selection,
            commands: position.composition.literal ? nil : catalog, records: reader.page?.records ?? [])
    }

    private var localCommand: (name: String, input: String)? {
        guard !position.composition.literal, position.draft.drop(while: \.isWhitespace).first == "/",
              case .local(let name, let input) = try? catalog.parse(position.draft) else { return nil }
        return (name, input)
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            // Pending, recovery and BTW can coexist. Keep the editor and Send reachable.
            ScrollView {
                VStack(alignment: .leading, spacing: 8) { notices }
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { noticeHeight = $0 }
            }.scrollBounceBehavior(.basedOnSize)
                .frame(minHeight: min(noticeHeight, 48), maxHeight: min(noticeHeight, compactHeight ? 112 : 240))
                .padding(.bottom, noticeHeight > 0 ? 8 : 0)
            input.padding(.bottom, 8)
            footer
        }
        .font(.custom("DM Sans", size: 13))
        .frame(minWidth: 0, maxWidth: 800).padding(.horizontal, 24).padding(.vertical, 16)
        .frame(maxWidth: .infinity)
        .background(alignment: .bottom) {
            ASCIIWater().frame(height: 128).opacity(0.24)
                .mask(LinearGradient(stops: [.init(color: .black, location: 0.6), .init(color: .black.opacity(0.25), location: 0.82)], startPoint: .top, endPoint: .bottom))
        }
        .sheet(item: $dictation, onDismiss: focus.focus) { VoiceSheet(draft: $0) }
        .sheet(item: $position.inspecting, onDismiss: focus.focus) { FileInspector(item: $0, position: position) }
        .alert("Stop the current execution?", isPresented: $confirmingStop) {
            Button("Keep Working", role: .cancel) {}
            Button("Stop", role: .destructive) { reader.cancelExecution() }
        } message: { Text("Changes already made may remain.") }
        .onChange(of: reader.live.turn) { confirmingStop = false }
        .onChange(of: working) { if !working { confirmingStop = false } }
    }

    private var input: some View {
        let options = choices
        let shape = RoundedRectangle(cornerRadius: 16, style: .continuous)
        return VStack(alignment: .leading, spacing: 12) {
            if !position.composition.files.isEmpty { DraftFiles(position: position) }
            DraftEditor(position: position, focus: focus, maxHeight: compactHeight ? 80 : 144,
                        commands: position.composition.literal ? nil : catalog, onKey: handleKey)
                .id(ObjectIdentifier(position)).fixedSize(horizontal: false, vertical: true)
                .task { if reader.idle && reader.branches.reading == nil { focus.focus() } }
                .onChange(of: position.draft) { selected = 0; hidden = false }
                .onChange(of: position.selection) { selected = 0; hidden = false }
            if position.draft.drop(while: \.isWhitespace).first == "/" {
                HStack(spacing: 12) {
                    Toggle("Literal text", isOn: $position.composition.literal)
                        .help("Send this text as written, without running a command or invoking a skill.")
                    if focus.active, !position.composition.literal, position.selection.location == position.draft.utf16.count,
                       case .message(let skills) = try? catalog.parse(position.draft), let last = skills.last, last.input.isEmpty,
                       let item = catalog.skills.first(where: { $0.name == last.name }) {
                        Text(verbatim: item.hint).foregroundStyle(.secondary).lineLimit(2)
                    }
                }
            }
            TimelineView(.explicit(sendTicks)) { _ in
                toolbar
            }
        }
        .frame(minWidth: 0, maxWidth: .infinity).padding(16)
        .background(Color(nsColor: .textBackgroundColor).opacity(0.96), in: shape)
        .overlay { shape.strokeBorder(focus.active ? Color.seaGlass.opacity(0.65) : Color.primary.opacity(0.15)).allowsHitTesting(false) }
        .onGeometryChange(for: CGSize.self) { geometry in
            CGSize(width: geometry.size.width, height: min(264, max(0, geometry.frame(in: .global).minY - 24)))
        } action: { available = $0 }
        .overlay(alignment: .top) {
            if !options.isEmpty {
                SuggestionMenu(options: options, selected: $selected, available: available, diagnostics: catalog.diagnostics,
                               choose: choose)
                    .alignmentGuide(.top) { $0.height + 8 }
            }
        }.zIndex(1)
    }

    private var toolbar: some View {
        let command = localCommand
        let aside = command?.name == "btw" && command?.input.isEmpty == false
        let title = aside ? "Send BTW" : command != nil ? "Open" : reader.live.executing ? "Queue" : "Send"
        return HStack(spacing: 8) {
            addMenu
            Button { reader.setSlop(!reader.attachedInSlop) } label: {
                Text(reader.attachedInSlop ? "Slop" : "Sane").bold().foregroundStyle(ink)
                    .frame(width: 60, height: 28).background(ink.opacity(0.12), in: Capsule())
            }
            .buttonStyle(.plain).disabled(!reader.idle)
            .help(reader.attachedInSlop ? "Switch to Sane (Tab)" : "Switch to Slop (Tab)")
            if available.width >= 300 {
                Button { dictation = DictationDraft(reader) } label: {
                    Image(systemName: "mic").font(.system(size: 16)).frame(width: 28, height: 28).contentShape(Rectangle())
                }.buttonStyle(.plain).accessibilityLabel("Local Dictation").help("Local dictation (F8)").disabled(!canDictate)
            }
            Spacer(minLength: 0)
            if available.width >= (working ? 340 : 260) { modelButton }
            if working {
                Button { confirmingStop = true } label: {
                    if turn.cancelling == nil { Image(systemName: "stop.fill").frame(width: 16, height: 20) }
                    else { ProgressView().controlSize(.small).frame(width: 16, height: 20) }
                }
                .buttonStyle(.bordered).tint(Color.slop).disabled(!reader.ready || turn.cancelling != nil)
                .accessibilityLabel(turn.cancelling == nil ? "Stop" : "Stopping")
                .help("Stop the current execution (Esc)")
            }
            Button { submit() } label: {
                HStack(spacing: 8) {
                    Image(systemName: command != nil && !aside ? "return" : "arrow.up")
                    if !compact { Text(title).lineLimit(1) }
                }.fontWeight(.semibold).frame(minWidth: 16, minHeight: 20).fixedSize()
            }
            .accessibilityLabel(title).buttonStyle(.borderedProminent).tint(ink)
            .keyboardShortcut(focus.active ? KeyboardShortcut(.return, modifiers: .command) : nil)
            .help("\(title) (Return or ⌘Return) · New line (⇧Return)")
            .disabled((!reader.canSubmit && command == nil) || (aside && !reader.canSendAside) ||
                      position.composition.empty || position.readingFiles || focus.composing)
        }
    }

    private var addMenu: some View {
        Menu {
            Button("Add Files…", systemImage: "paperclip") { position.chooseFiles() }.disabled(position.readingFiles)
            if available.width < 300 {
                Button("Local Dictation…", systemImage: "mic") { dictation = DictationDraft(reader) }.disabled(!canDictate)
            }
            Button("MCP Servers…", systemImage: "server.rack") { perform("mcps", input: "") }
                .disabled(!commands.available.contains(.environment))
            if available.width < (working ? 340 : 260) {
                Button("Model and Reasoning…") { perform("model", input: "") }.disabled(!commands.available.contains(.environment))
            }
            if reader.page != nil {
                Divider()
                Button("New BTW", systemImage: "bubble.left") { reader.branches.composing = true }.disabled(!reader.discussion)
                Button("Conversation Recap") { reader.recap() }.disabled(!reader.canChangeHistory)
                Button("Compact Context") { reader.compact() }.disabled(!reader.canChangeHistory)
                Divider()
                Button("Undo Last Turn and Files…") { reader.review(.undo, anchor: reader.lastTurn) }
                    .disabled(!reader.canChangeHistory || reader.lastTurn == nil)
                Button("Redo Turn and Files…") { reader.review(.redo) }
                    .disabled(!reader.canChangeHistory || !turn.info.bool("can_redo"))
            }
        } label: {
            Image(systemName: "plus").font(.system(size: 16, weight: .medium)).frame(width: 28, height: 28)
        }.menuStyle(.borderlessButton).menuIndicator(.hidden).fixedSize()
            .accessibilityLabel("Add to conversation").help("Add files, manage MCP servers and open conversation actions")
    }

    private var modelButton: some View {
        let model = turn.info["model"]?.text ?? reader.page?.session.model ?? ""
        let reasoning = turn.info.string("reasoning")
        let level = reasoning == "none" ? "No reasoning" : reasoning.capitalized
        let title = model.isEmpty ? "Connect provider" : [model, level].filter { !$0.isEmpty }.joined(separator: " · ")
        return Button { perform(model.isEmpty ? "connect" : "model", input: "") } label: {
            HStack(spacing: 8) {
                if compact { Image(systemName: "slider.horizontal.3").frame(width: 28, height: 28) }
                else {
                    if available.width >= 520, turn.info.string("provider") == "openai", let remaining = turn.info["codex_remaining_percent"]?.integer,
                       (0...100).contains(remaining) {
                        Text("\(remaining)%").foregroundStyle(.secondary).help("Codex quota remaining")
                    }
                    VStack(alignment: .trailing, spacing: 0) {
                        Text(verbatim: model.isEmpty ? title : model).lineLimit(1).truncationMode(.middle)
                        if !level.isEmpty && !model.isEmpty { Text(level).font(.caption).foregroundStyle(.secondary).lineLimit(1) }
                    }
                    Image(systemName: "chevron.down").font(.caption).foregroundStyle(.secondary)
                }
            }.frame(minHeight: 28).contentShape(Rectangle())
        }.buttonStyle(.plain).accessibilityLabel(title).help("\(title) · Open model settings")
            .disabled(!commands.available.contains(.environment))
    }

    private var footer: some View {
        let workspace = reader.page?.session.workspace ?? reader.draftWorkspace ?? "Workspace"
        let used = turn.info["last_turn_used_context"]?.integer.flatMap { $0 >= 0 ? $0 : nil }
        let total = turn.info["total_context"]?.integer.flatMap { $0 > 0 ? $0 : nil }
        let counts = "\(used?.formatted() ?? "-") / \(total?.formatted() ?? "-")"
        return HStack(spacing: 12) {
            Button { commands.perform(.workspace) } label: {
                Label { Text(verbatim: workspace).lineLimit(1).truncationMode(.middle) } icon: { Image(systemName: "folder") }
            }.help("\(workspace) · Choose a folder (⇧⌘O)")
                .disabled(!commands.available.contains(.workspace))
            Spacer(minLength: 0)
            if let repositoryLabel {
                Button { commands.perform(.worktrees) } label: {
                    Label { Text(verbatim: repositoryLabel).lineLimit(1).truncationMode(.middle) } icon: { Image(systemName: "arrow.triangle.branch") }
                }.help("\(repositoryLabel) · Manage worktrees")
                    .accessibilityLabel("Open worktrees: \(repositoryLabel)")
                    .disabled(!commands.available.contains(.worktrees))
            }
            if used != nil || total != nil {
                Button { perform("model", input: "") } label: {
                    HStack(spacing: 8) {
                        if !compact || used == nil || total == nil { Text(verbatim: counts) }
                        if let used, let total {
                            Text((Double(used) / Double(total)).formatted(.percent.precision(.fractionLength(0)))).bold()
                        }
                    }.monospacedDigit()
                }.help("Context: \(counts) tokens. Latest provider measurement, excluding unsent input. Open model settings to adjust the limit.")
                    .disabled(!commands.available.contains(.environment))
            } else if repositoryLabel == nil && available.width >= 500 {
                Text("/ Commands   ·   > Quote   ·   ⇧Return New line").fixedSize()
            }
        }.buttonStyle(.plain).foregroundStyle(.secondary).font(.custom("DM Sans", size: 12)).lineLimit(1)
            .frame(minWidth: 0, maxWidth: .infinity)
            .onChange(of: workspace) { repositoryLabel = nil }
            .task(id: reader.idle ? workspace : nil) {
                guard reader.idle, let peer = reader.controlPeer else { return }
                let info = try? await peer.control("workspace.info")
                guard !Task.isCancelled else { return }
                repositoryLabel = try? info.flatMap { try WorkspaceControls.repositoryLabel($0, workspace: workspace) }
            }
    }

    @ViewBuilder private var notices: some View {
        if let message = turn.failure ?? position.warning ?? turn.notice {
            HStack(spacing: 12) {
                Text(verbatim: message).textSelection(.enabled).lineLimit(4)
                Spacer(minLength: 0)
                Button("Dismiss") {
                    if turn.failure != nil { turn.failure = nil }
                    else if position.warning != nil { position.warning = nil }
                    else { turn.notice = nil }
                }
            }.foregroundStyle(turn.failure == nil ? Color.secondary : .slop)
        }
        if let draft = position.unconfirmed {
            recovery("Unconfirmed input", text: draft.text, files: draft.files.count, insert: {
                position.composition.prepend(draft)
            }) { position.unconfirmed = nil }
        }
        if let draft = position.recovered {
            recovery("Undelivered Pending", text: draft.string("text"), files: draft["images"]?.items.count ?? 0,
                     insert: { position.restorePending(draft) }) { position.recovered = nil }
        }
        if let retry = turn.retry { Text(retry).bold().foregroundStyle(Color.slop) }
        if let status = turn.summary { HStack(spacing: 8) { ProgressView().controlSize(.small); Text(status) } }
        if let queued = reader.live.queued { pending(queued) }
        if reader.branches.composing { AsideInput(reader: reader, branch: "") }
        if let revision = position.editRevision, revision != reader.live.queued?["requestId"]?.text {
            recovery("Pending changed elsewhere", text: position.editText) { clearEdit() }
        }
        if let sending = turn.pending?.text {
            Text(verbatim: "Sending: \(sending)").foregroundStyle(.secondary).lineLimit(2)
        }
        if turn.checking != nil {
            HStack(spacing: 12) {
                ProgressView("Checking model image support…").controlSize(.small)
                Button("Cancel Check") { turn.checking?.cancel(); turn.checking = nil }
            }
        } else if position.readingFiles { ProgressView("Reading files…").controlSize(.small) }
        if let undo = turn.withdrawal, undo.deadline > .now {
            Button("Undo Send", systemImage: "arrow.uturn.backward") { reader.withdraw() }
                .disabled(!reader.discussion || turn.busy)
                .help("Withdraw this turn, not file changes. The provider may already have received the message.")
        }
        if turn.secondsLeft() > 0 {
            TimelineView(.explicit(sendTicks)) { _ in
                if turn.secondsLeft() > 0 { Text("Send in \(turn.secondsLeft())s").monospacedDigit().foregroundStyle(.secondary) }
            }
        }
    }

    @ViewBuilder private func pending(_ queued: WireValue) -> some View {
        let revision = queued.string("requestId")
        let editing = position.editRevision == revision
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 12) {
                Text("Pending").bold()
                Spacer()
                if editing {
                    Button("Cancel") { clearEdit() }
                    TimelineView(.explicit(sendTicks)) { _ in
                        Button("Update") { reader.changePending(revision: revision, replacement: position.editText) }
                            .disabled(turn.secondsLeft() > 0 || position.editText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    }
                } else {
                    if queued["images"]?.items.isEmpty == false { Image(systemName: "photo").help("Includes images") }
                    else if !queued.bool("interpretCommands") && position.editRevision == nil {
                        Button("Edit") {
                            position.editText = queued.string("text"); position.editRevision = revision; editingPending = true
                        }
                    }
                    Button("Recall") { reader.changePending(revision: revision) }.help("Return Pending and its attachments to your draft")
                }
            }
            if editing {
                TextField("Edit Pending", text: $position.editText, axis: .vertical).lineLimit(1...4)
                    .focused($editingPending).onExitCommand { clearEdit() }
                    .onSubmit { reader.changePending(revision: revision, replacement: position.editText) }
            } else if !queued.string("text").isEmpty {
                Text(verbatim: queued.string("text")).textSelection(.enabled).frame(maxWidth: .infinity, alignment: .leading)
            }
        }.padding(12).background(Color.seaGlass.opacity(0.075), in: RoundedRectangle(cornerRadius: 12))
            .disabled(!reader.discussion || turn.busy)
    }

    private func clearEdit() {
        position.editRevision = nil
        position.editText = ""
        focus.focus()
    }

    private func recovery(_ label: String, text: String, files: Int = 0, insert: (() -> Void)? = nil, clear: @escaping () -> Void) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(label).bold()
            if !text.isEmpty { Text(verbatim: text).textSelection(.enabled).lineLimit(2) }
            HStack(spacing: 12) {
                if files > 0 { Text("\(files) files") }
                Spacer()
                Button("Insert") {
                    clear()
                    if let insert { insert() } else { position.restore(text) }
                    focus.focus()
                }
                Button("Discard", role: .destructive, action: clear)
            }
        }.padding(12).background(Color.primary.opacity(0.05), in: RoundedRectangle(cornerRadius: 12))
    }

    private func submit() {
        guard !focus.composing, reader.canSubmit || localCommand != nil else { return }
        if let command = localCommand, command.name == "btw", !command.input.isEmpty {
            reader.sendAsideCommand(command.input)
            return
        }
        reader.sendDraft(local: perform)
    }

    private func perform(_ command: String, input: String) {
        switch command {
        case "connect", "model", "mcps", "permissions", "subsessions":
            reader.environmentSection = ["model": .models, "mcps": .mcps, "permissions": .permissions, "subsessions": .agents][command] ?? .providers
            commands.perform(.environment)
        case "daemon": commands.perform(.connections)
        case "voice": dictation = DictationDraft(reader)
        case "walkthrough": reader.walkthroughs.presented = true
        case "worktree": commands.perform(.worktrees)
        case "resume": commands.perform(.resume)
        case "new": commands.perform(.newChat)
        case "btw": reader.branches.composing = true
        case "recap": reader.recap()
        case "compact": reader.compact()
        case "undo": reader.review(.undo, anchor: reader.lastTurn)
        case "redo": reader.review(.redo)
        default: break
        }
    }

    private func choose(_ suggestion: DraftSuggestion) {
        focus.choose(suggestion, in: position.draft)
    }

    private func handleKey(_ key: DraftKey) -> Bool {
        guard reader.branches.reading == nil else { return false }
        let options = choices
        if !options.isEmpty {
            switch key {
            case .escape: hidden = true
            case .enter: choose(options[selected % options.count])
            case .tab, .down: selected = (selected + 1) % options.count
            case .backtab, .up: selected = (selected + options.count - 1) % options.count
            default: return false
            }
            return true
        }
        switch key {
        case .enter: submit()
        case .tab where reader.idle: reader.setSlop(!reader.attachedInSlop)
        case .escape where working && reader.decision == nil && turn.cancelling == nil: confirmingStop = true
        case .dictate where canDictate: dictation = DictationDraft(reader)
        default: return false
        }
        return true
    }
}

private struct SuggestionMenu: View {
    let options: [DraftSuggestion]
    @Binding var selected: Int
    let available: CGSize
    let diagnostics: [String]
    let choose: (DraftSuggestion) -> Void

    var body: some View {
        let current = selected % options.count
        let command = options[current].command
        let narrow = available.width < 500
        let layout = narrow ? AnyLayout(VStackLayout(spacing: 8)) : AnyLayout(HStackLayout(spacing: 12))
        let shape = RoundedRectangle(cornerRadius: 12)
        VStack(alignment: .leading, spacing: 8) {
            layout {
                ScrollViewReader { proxy in
                    ScrollView {
                        VStack(spacing: 0) {
                            ForEach(options.indices, id: \.self) { index in
                                let option = options[index]
                                if index > 0, option.command?.skill == nil, options[index - 1].command?.skill != nil {
                                    Divider().padding(8)
                                }
                                Button { choose(option) } label: {
                                    row(option).padding(.horizontal, 8).frame(height: 32).contentShape(Rectangle())
                                        .background(index == current ? Color.primary.opacity(0.08) : .clear,
                                                    in: RoundedRectangle(cornerRadius: 8))
                                }.id(index).buttonStyle(.plain).focusable(false)
                                    .accessibilityAddTraits(index == current ? .isSelected : [])
                                    .onHover { if $0 { selected = index } }
                            }
                        }
                    }.onChange(of: current) { proxy.scrollTo(current) }
                }
                if let command, !narrow || available.height >= 160 {
                    Divider()
                    details(command).id(command.id)
                }
            }
            if available.height >= 120 {
                Text("Tab / ↑↓ Select   ·   Return Insert   ·   Esc Dismiss")
                    .font(.caption).foregroundStyle(.secondary).lineLimit(1)
            }
        }.padding(8)
        .frame(height: min(available.height, command == nil ? CGFloat(options.count * 32 + 44) : 252))
        .background(Color(nsColor: .controlBackgroundColor), in: shape)
        .overlay { shape.strokeBorder(Color.primary.opacity(0.12)).allowsHitTesting(false) }
        .shadow(color: .black.opacity(0.12), radius: 12, y: 4)
        .accessibilityLabel(command == nil ? "Quotes" : "Commands")
    }

    private func row(_ option: DraftSuggestion) -> some View {
        HStack(spacing: 8) {
            if let command = option.command {
                Text(verbatim: option.title).bold().foregroundStyle(command.skill == nil ? Color.seaGlass : .teal)
                if !command.hint.isEmpty { Text(verbatim: command.hint).foregroundStyle(.secondary) }
                Spacer(minLength: 0)
                if command.skill != nil { Text("Skill").bold().foregroundStyle(.teal) }
            } else {
                Image(systemName: "text.quote").foregroundStyle(.secondary)
                Text(verbatim: String(option.title.prefix(180))).frame(maxWidth: .infinity, alignment: .leading)
            }
        }.lineLimit(1)
    }

    private func details(_ command: ComposerCommand) -> some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 8) {
                HStack(spacing: 8) {
                    Text(verbatim: command.name).bold().foregroundStyle(command.skill == nil ? Color.seaGlass : .teal)
                    Spacer(minLength: 0)
                    Text(command.skill?["source"]?.text?.capitalized ?? "Command").foregroundStyle(.secondary)
                }
                Text(verbatim: command.help)
                if let skill = command.skill {
                    if let license = skill["license"]?.text { Text(verbatim: license).foregroundStyle(.secondary) }
                    if let compatibility = skill["compatibility"]?.text { Text(verbatim: compatibility).foregroundStyle(.secondary) }
                    if !command.arguments.isEmpty { Text(verbatim: command.arguments.joined(separator: "\n")) }
                    let example = skill["metadata"]?["example"]?.text ?? command.hint
                    if !example.isEmpty { Text(verbatim: "/\(command.name) \(example)").monospaced() }
                    resources(skill)
                }
                if !diagnostics.isEmpty { Text(verbatim: diagnostics.joined(separator: "\n")).foregroundStyle(.secondary) }
            }.frame(maxWidth: .infinity, alignment: .leading).padding(8)
        }
    }

    @ViewBuilder private func resources(_ skill: WireValue) -> some View {
        ForEach(["scripts", "references", "assets"], id: \.self) { category in
            let value = skill[category + "_error"]?.text ?? skill[category]?.strings.joined(separator: "\n") ?? ""
            if !value.isEmpty {
                DisclosureGroup(category.capitalized) { Text(verbatim: value).monospaced().frame(maxWidth: .infinity, alignment: .leading) }
            }
        }
        if case .object(let metadata) = skill["metadata"], !metadata.isEmpty {
            DisclosureGroup("Metadata") {
                ForEach(metadata.keys.sorted(), id: \.self) { key in
                    Text(verbatim: "\(key): \(metadata[key]?.text ?? "")").frame(maxWidth: .infinity, alignment: .leading)
                }
            }
        }
    }
}
