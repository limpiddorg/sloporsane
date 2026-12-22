import SwiftUI

struct DecisionID: Hashable {
    let generation: UUID
    let session: String
    let type: String
    let token: String
    let call: String
}

struct LiveDecision: Identifiable {
    let id: DecisionID
    let prompt: WireValue

    init?(_ prompt: WireValue?, session: String, generation: UUID) {
        guard let prompt, prompt.string("sessionId") == session else { return nil }
        let type = prompt.string("type")
        let token = prompt.string(type == "permission.requested" ? "permissionId" : "questionId")
        guard !token.isEmpty else { return nil }
        self.prompt = prompt
        id = DecisionID(generation: generation, session: session, type: type, token: token, call: prompt.string("callId"))
    }

    enum Response {
        case allow, remember, reject, choice(Int), inputs([String: String])
    }

    var fields: [String: Bool] {
        guard case let .object(values) = prompt["fields"], (1...8).contains(values.count) else { return [:] }
        var result: [String: Bool] = [:]
        for (key, value) in values {
            guard key.wholeMatch(of: /[A-Z][A-Z0-9_]{0,31}/) != nil,
                  case .boolean(let hidden) = value else { return [:] }
            result[key] = hidden
        }
        return result
    }

    static func validInput(_ value: String) -> Bool {
        value.utf8.count <= 4096 && !value.utf8.contains(0)
    }

    // Reveal control characters that could obscure the actual command, scope or path.
    static func preview(_ text: String, multiline: Bool = false) -> String {
        var result = ""
        for scalar in text.unicodeScalars {
            switch scalar.value {
            case 10 where multiline: result.append("\n")
            case 0...31, 127...159, 0x2028...0x202e, 0x2066...0x2069:
                result += String(format: "\\u%04x", scalar.value)
            default: result.unicodeScalars.append(scalar)
            }
        }
        return result
    }

    static func fileLabel(_ path: String, directory: String?) -> String {
        guard let directory, directory.hasPrefix("/"), path.hasPrefix(directory + "/") else { return preview(path) }
        let relative = path.dropFirst(directory.count + 1)
        guard !relative.isEmpty, !relative.hasPrefix("/"), !relative.split(separator: "/").contains("..") else { return preview(path) }
        return preview(String(relative))
    }

    var scopes: [String] {
        guard let raw = prompt["always"] else { return [] }
        let scopes = raw.strings
        guard scopes.count == raw.items.count, scopes.allSatisfy({ !$0.isEmpty }) else { return [] }
        return scopes
    }

    // Protocol 7 marks recommendations in the label. Never change the wire index.
    static func choice(_ label: String) -> (title: String, recommended: Bool) {
        let trimmed = label.trimmingCharacters(in: .whitespacesAndNewlines)
        let marker = "(recommended)"
        if trimmed.lowercased().hasSuffix(marker) {
            let title = trimmed.dropLast(marker.count).trimmingCharacters(in: .whitespacesAndNewlines)
            if !title.isEmpty { return (title, true) }
        }
        return (label, false)
    }

    func payload(_ response: Response) -> (String, [String: WireValue])? {
        let token = WireValue.string(id.token)
        switch (id.type, response) {
        case ("permission.requested", _):
            let decision: String
            switch response {
            case .allow: decision = "yes"
            case .remember where !scopes.isEmpty: decision = "always"
            case .reject: decision = "no"
            default: return nil
            }
            return ("permission.reply", ["permissionId": token, "decision": .string(decision)])
        case ("question.requested", .choice(let index)):
            guard let options = prompt["options"]?.items, options.indices.contains(index), options[index].text != nil else { return nil }
            return ("question.reply", ["questionId": token, "choice": .integer(Int64(index))])
        case ("question.requested", .reject): return ("question.reject", ["questionId": token])
        case ("bash_prompt.requested", .reject): return ("bash_prompt.reject", ["questionId": token])
        case ("bash_prompt.requested", .inputs(let values)):
            guard !fields.isEmpty, Set(fields.keys) == Set(values.keys),
                  values.values.allSatisfy(Self.validInput) else { return nil }
            return ("bash_prompt.reply", ["questionId": token, "values": .object(values.mapValues(WireValue.string))])
        default: return nil
        }
    }
}

extension SessionReader {
    var decision: LiveDecision? {
        guard ready, live.executing, let session = page?.session.id else { return nil }
        return LiveDecision(live.permission ?? live.question, session: session, generation: generation)
    }

    func answer(_ id: DecisionID, _ response: LiveDecision.Response) {
        guard let peer = controlPeer, let current = decision, current.id == id,
              answering != id, turn.cancelling == nil, let (command, fields) = current.payload(response) else { return }
        answering = id
        Task {
            guard decision?.id == id, answering == id else { return }
            do {
                let result = try await peer.control(command, fields)
                guard decision?.id == id else { return }
                if command == "permission.reply" {
                    guard result.string("type") == "permission.reply_accepted", result.string("permissionId") == id.token
                    else { throw ConnectionIssue.invalidFrame }
                    // The permission is still pending until resolved or dismissed by the worker.
                    return
                }
                let expected = command.hasPrefix("bash_prompt.") ? "bash_prompt.answered" : "question.answered"
                guard result.string("type") == expected, result.string("questionId") == id.token else { throw ConnectionIssue.invalidFrame }
                live.apply(result)
                answering = nil
            } catch {
                guard decision?.id == id else { return }
                // No replay or echo of form values on an uncertain or rejected decision.
                interruptTurn()
            }
        }
    }
}

struct DecisionCard: View {
    let reader: SessionReader
    let item: LiveDecision
    private var prompt: WireValue { item.prompt }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            switch item.id.type {
            case "permission.requested": PermissionRequestCard(reader: reader, item: item)
            case "question.requested": question
            case "bash_prompt.requested": BashPromptCard(reader: reader, item: item)
            default: Text("Unsupported question. Stop execution or use a compatible client.")
            }
        }
        .frame(maxWidth: 800, alignment: .leading).padding(.horizontal, 24).padding(.vertical, 16)
        .frame(maxWidth: .infinity).background(.bar)
        .layoutPriority(1)
        .disabled(reader.answering == item.id || reader.turn.cancelling != nil)
    }

    @ViewBuilder private var question: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 12) {
                Text(verbatim: prompt.string("question")).font(.custom("DM Sans", size: 16).bold())
                    .accessibilityAddTraits(.isHeader).textSelection(.enabled)
                let options = prompt["options"]?.items ?? []
                ForEach(options.indices, id: \.self) { index in
                    if let label = options[index].text {
                        let option = LiveDecision.choice(label)
                        Button { reader.answer(item.id, .choice(index)) } label: {
                            VStack(alignment: .leading, spacing: 4) {
                                Text(verbatim: option.title).fixedSize(horizontal: false, vertical: true)
                                if option.recommended { Text("Recommended").font(.caption).foregroundStyle(Color.sane) }
                            }.frame(maxWidth: .infinity, alignment: .leading).padding(.vertical, 4)
                        }.buttonStyle(.bordered)
                    }
                }
            }.padding(4).frame(maxWidth: .infinity, alignment: .leading)
        }.frame(maxHeight: 200)
        Button("Cancel Question") { reader.answer(item.id, .reject) }
    }
}

private struct PermissionRequestCard: View {
    let reader: SessionReader
    let item: LiveDecision
    @State private var confirming = false
    @State private var showDetails = false
    private var prompt: WireValue { item.prompt }
    private var details: WireValue? { prompt["details"] }
    private var args: WireValue? { prompt["arguments"] ?? details?["arguments"] }
    private var kind: String { prompt.string("permission") }
    private var tool: String { LiveDecision.preview(prompt.string("tool")) }
    private var allEdits: Bool { kind == "edit" && item.scopes.contains("*") }
    private var title: String {
        switch kind {
        case "external_directory": return "Allow access outside the workspace?"
        case "edit": return tool == "write" && details?["exists"]?.flag == false ? "Create file?" : "Allow file changes?"
        default: return "Allow \(tool)?"
        }
    }

    private var scopeDescription: String {
        if allEdits {
            return "Allow further file edits, not just this file. Shell commands and access outside the workspace require separate permissions."
        }
        let label = switch kind {
        case "bash": "shell commands"
        case "external_directory": "directories and their descendants"
        case "mcp": "MCP tools"
        default: "scopes"
        }
        return "Remember approval for these \(label):\n" + item.scopes.map { LiveDecision.preview($0) }.joined(separator: "\n")
    }

    private let lifetime = "Only for the requesting connection. Changing workspace, implementation phase or permission policy resets approval. Read-only restrictions still apply."

    private var technicalDetails: String {
        let encoder = JSONEncoder()
        encoder.outputFormatting = [.prettyPrinted, .sortedKeys, .withoutEscapingSlashes]
        guard let data = try? encoder.encode(prompt) else { return "Request details unavailable." }
        return LiveDecision.preview(String(decoding: data, as: UTF8.self), multiline: true)
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 8) {
                Image(systemName: "hand.raised").foregroundStyle(Color.seaGlass).accessibilityHidden(true)
                Text(verbatim: title).font(.custom("DM Sans", size: 16).bold()).accessibilityAddTraits(.isHeader)
                if kind == "edit" || kind == "external_directory" { Text(verbatim: tool).foregroundStyle(.secondary) }
            }
            ScrollView {
                VStack(alignment: .leading, spacing: 12) {
                    preview
                    DisclosureGroup("Technical details", isExpanded: $showDetails) {
                        if showDetails { code(technicalDetails) }
                    }
                    if !item.scopes.isEmpty {
                        Text(verbatim: scopeDescription).textSelection(.enabled)
                        Text(verbatim: lifetime).foregroundStyle(.secondary)
                    }
                }.frame(maxWidth: .infinity, alignment: .leading).padding(.trailing, 8)
            }.frame(minHeight: 76, maxHeight: 208)
                .scrollIndicators(.visible)
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 8) { deny; remember; allow }.fixedSize()
                VStack(alignment: .trailing, spacing: 8) {
                    remember
                    HStack(spacing: 8) { deny; allow }
                }
            }.frame(maxWidth: .infinity, alignment: .trailing)
        }
        .confirmationDialog("Remember this approval?", isPresented: $confirming, titleVisibility: .visible) {
            Button("Remember Approval") { reader.answer(item.id, .remember) }
            Button("Cancel", role: .cancel) {}
        } message: { Text(verbatim: scopeDescription + "\n\n" + lifetime) }
    }

    private var deny: some View {
        Button("Deny and Stop", role: .destructive) { reader.answer(item.id, .reject) }
            .help("Deny this request and cancel the turn")
    }

    @ViewBuilder private var remember: some View {
        if !item.scopes.isEmpty {
            Button(allEdits ? "Allow Further File Edits…" : "Remember Approval…") { confirming = true }
        }
    }

    private var allow: some View {
        Button("Allow Once") { reader.answer(item.id, .allow) }.buttonStyle(.borderedProminent).tint(Color.sane)
    }

    @ViewBuilder private var preview: some View {
        let command = details?["command"]?.text ?? args?["command"]?.text
        let directory = details?["working_directory"]?.text ?? details?["workdir"]?.text ?? args?["workdir"]?.text
        let workingDirectory = directory ?? prompt["working_directory"]?.text ?? reader.page?.session.workspace
        if let file = details?["filepath"]?.text ?? args?["filePath"]?.text {
            code(LiveDecision.fileLabel(file, directory: workingDirectory)).help(LiveDecision.preview(file))
        } else if command == nil, let patterns = prompt["patterns"]?.strings, !patterns.isEmpty {
            code(patterns.map { LiveDecision.preview($0) }.joined(separator: "\n"))
        }
        if let explanation = args?["explanation"]?.text { Text(verbatim: LiveDecision.preview(explanation, multiline: true)) }
        if let path = workingDirectory {
            Text(verbatim: "Working directory: " + LiveDecision.preview(path)).foregroundStyle(.secondary).textSelection(.enabled)
        }
        if let command {
            Text("Command").font(.headline)
            code(LiveDecision.preview(command, multiline: true))
        }
        if kind == "flow", let task = args?["request"]?.text { code(LiveDecision.preview(task, multiline: true)) }
        if let diff = details?["diff"]?.text, !diff.isEmpty {
            Text("Proposed changes").font(.headline)
            code(LiveDecision.preview(diff, multiline: true))
        }
    }

    private func code(_ text: String) -> some View {
        Text(verbatim: text).font(.body.monospaced()).textSelection(.enabled)
            .frame(maxWidth: .infinity, alignment: .leading).padding(12)
            .background(Color.readingSurface, in: RoundedRectangle(cornerRadius: 8))
    }
}

private struct BashPromptCard: View {
    let reader: SessionReader
    let item: LiveDecision
    @State private var values: [String: String] = [:]
    @State private var value = ""
    @FocusState private var focused: Bool

    var body: some View {
        let fields = item.fields
        let name = fields.keys.sorted().first { values[$0] == nil }
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 8) {
                Image(systemName: "terminal").foregroundStyle(Color.seaGlass).accessibilityHidden(true)
                Text("Bash prompt").font(.custom("DM Sans", size: 16).bold()).accessibilityAddTraits(.isHeader)
                Spacer()
                if fields.count > 1 { Text("Input \(values.count + 1) of \(fields.count)").foregroundStyle(.secondary) }
            }
            VStack(alignment: .leading, spacing: 8) {
                let command = Text(verbatim: LiveDecision.preview(item.prompt.string("command"), multiline: true))
                    .font(.body.monospaced()).textSelection(.enabled).frame(maxWidth: .infinity, alignment: .leading)
                ViewThatFits(in: .vertical) {
                    command.fixedSize(horizontal: false, vertical: true)
                    ScrollView { command }
                }.frame(maxHeight: 85).padding(12).background(Color.readingSurface, in: RoundedRectangle(cornerRadius: 8))
                Label(LiveDecision.preview(item.prompt.string("workdir")), systemImage: "folder")
                    .font(.callout.monospaced()).lineLimit(1).truncationMode(.middle).foregroundStyle(.secondary)
                    .help(LiveDecision.preview(item.prompt.string("workdir")))
            }
            if let name {
                let secret = fields[name] == true
                HStack(spacing: 8) {
                    Text(verbatim: name).font(.body.monospaced())
                    if secret { Text("(secret)").foregroundStyle(Color.slop) }
                }
                Group {
                    if secret { SecureField(name, text: $value) }
                    else { TextField(name, text: $value) }
                }
                .textFieldStyle(.roundedBorder).font(.body.monospaced()).autocorrectionDisabled()
                .focused($focused).onAppear { focused = true }.id(name)
                .onSubmit {
                    if NSApp.currentEvent?.type == .keyDown && NSApp.currentEvent?.isARepeat == true { return }
                    submit(name)
                }
                if secret { Text("If the command prints this value, the model can see it and it may be saved in history.").foregroundStyle(.secondary) }
                if !LiveDecision.validInput(value) { Text("Use at most 4 KiB and no null bytes.").foregroundStyle(Color.slop) }
            } else { Text("Invalid Bash input request.").foregroundStyle(Color.slop) }
            HStack(spacing: 8) {
                Spacer()
                Button("Cancel", role: .cancel) { clear(); reader.answer(item.id, .reject) }
                    .keyboardShortcut(.cancelAction).help("Cancel the turn without sending inputs (Esc)")
                if let name {
                    Button(values.count + 1 == fields.count ? "Run Command" : "Continue") { submit(name) }
                        .buttonStyle(.borderedProminent).tint(Color.sane).disabled(!LiveDecision.validInput(value))
                }
            }
        }.onDisappear(perform: clear)
    }

    private func submit(_ name: String) {
        guard reader.answering != item.id, reader.turn.cancelling == nil, values[name] == nil,
              LiveDecision.validInput(value) else { return }
        values[name] = value
        value = ""
        if values.count == item.fields.count {
            reader.answer(item.id, .inputs(values))
            clear()
        }
    }

    private func clear() {
        value = ""
        values.removeAll()
    }
}
