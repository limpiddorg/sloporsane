import SwiftUI

struct EnvironmentSheet: View {
    let model: WorkspaceModel
    let active: ActiveWorkspace
    let pane: ReadingPane
    @Environment(\.dismiss) private var dismiss
    @State private var controls: EnvironmentControls?
    @State private var failure: String?

    private var local: Bool { if case .local = active.target { return true }; return false }

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            HStack(spacing: 12) {
                PanelTitle("Environment Settings")
                Spacer()
                Text(active.target.label).foregroundStyle(.secondary).lineLimit(1).truncationMode(.middle).help(active.target.label)
            }
            if let controls {
                settings(controls)
            } else if let failure { PanelMessage(message: failure, color: .slop) }
            else { ProgressView("Connecting…") }
            if controls == nil { Spacer(minLength: 0) }
            HStack(spacing: 12) {
                if let controls, controls.busy {
                    ProgressView().controlSize(.small)
                    if controls.cancellation != nil {
                        Button("Cancel", action: controls.cancel).keyboardShortcut(.cancelAction)
                    }
                }
                Spacer()
                if controls?.cancellation == nil {
                    Button("Done") { dismiss() }.keyboardShortcut(.cancelAction).disabled(controls?.busy == true)
                }
            }
        }
        .settingsPanel()
        .interactiveDismissDisabled(controls?.busy == true)
        .sheet(isPresented: Binding(get: { controls?.authorization != nil }, set: { showing in
            if !showing, controls?.authorization != nil { controls?.cancel() }
        })) {
            if let controls, let page = controls.authorization {
                AuthorizationSheet(page: page, controls: controls)
            }
        }
        .task { await connect() }
        .onDisappear { controls?.close() }
        .onChange(of: pane.reader.ready) { _, ready in if !ready && pane.selected != nil { dismiss() } }
        .onChange(of: pane.reader.settingsRevision) { _, _ in
            if let controls, controls.challenge == nil { controls.refresh() }
        }
        .onReceive(NotificationCenter.default.publisher(for: NSApplication.didBecomeActiveNotification)) { _ in
            if let controls, !controls.busy, controls.challenge == nil { controls.refresh() }
        }
    }

    @ViewBuilder private func settings(_ controls: EnvironmentControls) -> some View {
        @Bindable var controls = controls
        let sections = Picker("Section", selection: $controls.section) {
            ForEach(EnvironmentSection.allCases, id: \.self) { Text($0.rawValue).tag($0) }
        }
        ViewThatFits(in: .horizontal) {
            sections.pickerStyle(.segmented).labelsHidden()
            sections.pickerStyle(.menu)
        }
        .disabled(controls.busy)
        .onChange(of: controls.section) { _, _ in controls.refresh() }
        if let message = controls.error { PanelMessage(message: message, color: .slop) }
        else if let notice = controls.notice { PanelMessage(message: notice) }
        Group {
            switch controls.section {
            case .providers:
                ProviderSettings(controls: controls) {
                    guard model.current?.id == active.id, pane.selected == controls.sessionID else { return }
                    pane.newChat(model, temporary: pane.reader.temporary)
                    dismiss()
                }
            case .models: ModelSettings(controls: controls)
            case .permissions: PermissionSettings(controls: controls)
            case .agents: SubsessionSettings(controls: controls)
            case .mcps: MCPSettings(controls: controls)
            }
        }.disabled(controls.busy).frame(maxWidth: .infinity, maxHeight: .infinity)
    }

    private func configure(_ peer: DaemonConnection, sessionID: String?) {
        guard !Task.isCancelled, active.id == model.current?.id else { return }
        let source = EnvironmentControls(peer: peer, local: local, sessionID: sessionID, reader: pane.reader)
        source.section = pane.reader.environmentSection
        pane.reader.environmentSection = .providers
        controls = source
        source.refresh()
    }

    private func connect() async {
        do {
            if let peer = try pane.controlsPeer() {
                configure(peer, sessionID: pane.selected)
                return
            }
            // Never attach or reconfigure the shared catalog watcher.
            let peer = try await model.readerConnection(for: active)
            let folder: URL? = if case .local(let url) = active.target { url } else { nil }
            try await peer.run(folder: folder) { workspace in
                guard workspace.path == active.workspace.path else { throw ConnectionIssue.invalidFrame }
                await configure(peer, sessionID: nil)
            }
        } catch {
            controls?.close()
            controls = nil
            failure = error.localizedDescription
        }
    }
}

private struct AuthorizationSheet: View {
    let page: AuthorizationPage
    let controls: EnvironmentControls

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            PanelTitle(controls.section == .mcps ? "MCP authorization" : "OpenAI authorization")
            ScrollView {
                VStack(alignment: .leading, spacing: 12) {
                    Text(verbatim: page.instructions)
                    Text(verbatim: page.url.absoluteString).foregroundStyle(Color.seaGlass)
                }.textSelection(.enabled).frame(maxWidth: .infinity, alignment: .leading)
            }
            ProgressView("Waiting for authorization…").controlSize(.small)
            HStack {
                Button("Cancel Authorization", action: controls.cancel).keyboardShortcut(.cancelAction)
                Spacer()
                Button("Open in Browser", systemImage: "arrow.up.right.square") { NSWorkspace.shared.open(page.url) }
                    .buttonStyle(.borderedProminent)
            }
        }.settingsPanel(width: 520, height: 380)
    }
}

private struct SubsessionSettings: View {
    let controls: EnvironmentControls

    var body: some View {
        @Bindable var controls = controls
        let enabled = controls.info.bool("subsessions_enabled")
        let depth = Int(controls.subsessionDepth)
        let valid = (depth ?? 0) > 0
        VStack(alignment: .leading, spacing: 12) {
            Toggle("Subsessions", isOn: Binding(get: { enabled }, set: { controls.setSubsessions($0) }))
                .toggleStyle(.switch).disabled(controls.savedDepth == nil)
            if enabled {
                HStack(spacing: 12) {
                    Text("Maximum subsessions depth")
                    Spacer(minLength: 0)
                    TextField("Maximum subsessions depth", text: $controls.subsessionDepth)
                        .labelsHidden().textFieldStyle(.roundedBorder).frame(width: 96)
                    Button("Save", action: controls.saveSubsessionDepth)
                        .buttonStyle(.borderedProminent).disabled(!valid || depth == controls.savedDepth)
                }
            }
            ScrollView {
                VStack(alignment: .leading, spacing: 8) {
                    if enabled {
                        Text(valid ? "At 1, only the main agent can delegate." : "Enter a positive whole number.")
                            .foregroundStyle(valid ? Color.secondary : Color.slop)
                    }
                    Text("Each agent can delegate up to eight tasks at once. Changes apply from the next Discussion turn across all conversations.")
                        .foregroundStyle(.secondary)
                }.frame(maxWidth: .infinity, alignment: .leading)
            }
        }
    }
}

private func providerTitle(_ id: String, name: String?) -> String {
    switch id {
    case "openai": "OpenAI"
    case "openrouter": "OpenRouter"
    default: name ?? id
    }
}

private struct ProviderSettings: View {
    let controls: EnvironmentControls
    let onSelected: () -> Void
    @State private var provider = ""
    @State private var key = ""
    @State private var name = ""
    @State private var endpoint = ""
    @State private var apiType = "chat_completions"
    @State private var removing: WireValue?
    @State private var selecting: WireValue?
    private let apiNames = ["chat_completions": "Chat Completions", "responses": "Responses"]

    var body: some View {
        Form {
            if provider == "new" {
                creation
            } else {
                Section {
                    if controls.providers.isEmpty {
                        if controls.busy { Text("Loading providers…") }
                        else { Button("Retry Loading Providers") { controls.refresh() } }
                    } else {
                        ForEach(controls.providers, id: \.selfID) { row in
                            connection(row)
                        }
                        Button("Add Custom Provider…", systemImage: "plus") {
                            name = ""
                            endpoint = ""
                            apiType = controls.apiTypes.first ?? "chat_completions"
                            provider = "new"
                        }
                    }
                } header: { Text("Provider connections") }
                footer: { Text("Provider keys stay on the daemon host, never in chat.") }
            }
        }.formStyle(.grouped)
        .onChange(of: provider) { key = ""; controls.error = nil }
        .onChange(of: endpoint) { key = "" }
        .onDisappear { key = "" }
        .onChange(of: controls.providers.map(\.selfID)) { old, ids in
            if provider == "new", let added = controls.providers.first(where: {
                $0.bool("custom") && !old.contains($0.selfID) && $0.string("name") == name.trimmingCharacters(in: .whitespacesAndNewlines)
            }) { provider = added.selfID }
            else if provider != "new" && !ids.contains(provider) { provider = "" }
        }
        .alert("Start a new conversation?", isPresented: Binding(get: { selecting != nil }, set: { if !$0 { selecting = nil } }), presenting: selecting) { row in
            Button("Cancel", role: .cancel) {}
            Button("Select Provider") {
                controls.selectProvider(row.selfID, onSelected: onSelected)
            }
        } message: { row in
            Text("Use \(providerTitle(row.selfID, name: row["name"]?.text)) and its first compatible model. This cancels any current execution and starts a new conversation in Sane. Unsent drafts are preserved.")
        }
        .alert("Delete provider and its credentials?", isPresented: Binding(get: { removing != nil }, set: { if !$0 { removing = nil } }), presenting: removing) { row in
            Button("Cancel", role: .cancel) {}
            Button("Delete", role: .destructive) {
                controls.run {
                    let result = try await controls.ask("provider.delete", ["provider": .string(row.selfID)])
                    guard result.string("type") == "provider.listed" else { throw ConnectionIssue.invalidFrame }
                    controls.providers = result["providers"]?.items ?? []
                    provider = ""
                }
            }
        } message: { row in Text("Remove \(row.string("name")) from the daemon. Saved conversations will remain.") }
    }

    private func connection(_ row: WireValue) -> some View {
        let current = row.selfID == controls.info.string("provider")
        let connected = row.bool("connected")
        let custom = row.bool("custom")
        let details = custom ? apiNames[row.string("api_type")] ?? "OpenAI-compatible" :
            (row.selfID == "openai" ? "OpenAI API and ChatGPT" : "OpenRouter API")
        return DisclosureGroup(isExpanded: Binding(get: { provider == row.selfID }, set: { provider = $0 ? row.selfID : "" })) {
            if custom { Text(row.string("base_url")).textSelection(.enabled) }
            if connected {
                HStack(spacing: 12) {
                    Button("Select Provider…") { selecting = row }
                    Button("Browse All Models…") { controls.section = .models }
                }.buttonStyle(.bordered)
            }
            if custom {
                if current { Text("Select another provider before deleting this one.").foregroundStyle(.secondary) }
                Button("Delete Provider…", role: .destructive) { removing = row }.disabled(current)
            } else {
                if let method = row["auth_method"]?.text {
                    let methods = ["api": "API key", "browser": "Browser sign-in", "device": "Device code"]
                    Text("Authentication: \(methods[method] ?? method). Reconnecting replaces the saved credential.")
                        .foregroundStyle(.secondary)
                }
                if row.selfID == "openai" {
                    HStack(spacing: 12) {
                        if controls.local { Button("Connect in Browser") { authenticate("browser") } }
                        Button("Use Device Code") { authenticate("device") }
                    }.buttonStyle(.bordered)
                }
                SecureField("API key", text: $key)
                Button("Verify and Save Key") { authenticate("api") }.disabled(key.isEmpty)
            }
        } label: {
            HStack(spacing: 12) {
                VStack(alignment: .leading, spacing: 8) {
                    Text(providerTitle(row.selfID, name: row["name"]?.text)).bold()
                    Text(details).foregroundStyle(.secondary)
                }
                Spacer()
                if current { Text("Current").bold() }
                Text(connected ? "Connected" : "Not connected").foregroundStyle(connected ? Color.sane : Color.secondary)
            }.padding(.vertical, 8)
        }
    }

    private var creation: some View {
        let title = name.trimmingCharacters(in: .whitespacesAndNewlines)
        let url = endpoint.trimmingCharacters(in: .whitespacesAndNewlines)
        return Section("Add a custom provider") {
            TextField("Name", text: $name)
            Picker("API type", selection: $apiType) {
                ForEach(controls.apiTypes, id: \.self) { Text(apiNames[$0] ?? $0).tag($0) }
            }
            TextField("API base URL", text: $endpoint, prompt: Text("http://localhost:8001/v1"))
            Text("Include the API prefix, not the generation endpoint. SOS checks the model catalog before saving.")
                .foregroundStyle(.secondary)
            SecureField("API key (optional)", text: $key)
            HStack {
                Button("Back") { provider = "" }
                Spacer()
                Button("Create Provider") {
                    controls.createProvider(name: title, address: url, apiType: apiType, key: key)
                    key = ""
                }.buttonStyle(.borderedProminent).disabled(title.isEmpty || url.isEmpty || !controls.apiTypes.contains(apiType))
            }
        }
    }

    private func authenticate(_ method: String) {
        controls.authenticate(provider: provider, method: method, key: method == "api" ? key : "")
        key = ""
    }
}

extension WireValue {
    var selfID: String { string("id") }
}

extension ModelChoice {
    var sourceLabel: String {
        let name = providerTitle(id.provider, name: providerName)
        if id.provider.hasPrefix("custom-") { return "\(name) · Custom" }
        switch method {
        case "api": return "\(name) · API key"
        case "browser", "device": return "\(name) · Codex"
        default: return name
        }
    }

    func matches(_ terms: [Substring]) -> Bool {
        let text = "\(sourceLabel) \(id.model)"
        return terms.allSatisfy { text.localizedStandardContains(String($0)) }
    }
}

private struct ModelSettings: View {
    let controls: EnvironmentControls
    @State private var search = ""
    @State private var choice: ModelChoice?
    @State private var context = ""

    private func current(_ row: ModelChoice) -> Bool {
        row.id.provider == controls.info.string("provider") && row.id.model == controls.info.string("model")
    }

    var body: some View {
        let terms = search.split(whereSeparator: \.isWhitespace)
        let filtered = terms.isEmpty ? controls.models : controls.models.filter { $0.matches(terms) }
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 12) {
                TextField("Search models or providers", text: $search).textFieldStyle(.roundedBorder)
                    .onSubmit { choice = filtered.first }
                Button("Refresh", systemImage: "arrow.clockwise") { controls.refresh(force: true) }
                    .help("Refresh all provider catalogs")
            }
            catalog(filtered)
            if let choice, filtered.contains(choice) { contextSettings(choice) }
            else { currentSettings }
        }
        .onChange(of: search) { if let choice, !filtered.contains(choice) { self.choice = nil } }
        .onChange(of: controls.models) { if let choice, !controls.models.contains(choice) { self.choice = nil } }
        .onChange(of: choice) { _, selected in
            guard let selected else { return }
            let limit = current(selected) ? controls.info["context_limit"]?.integer : nil
            context = (limit ?? selected.maximum).map(String.init) ?? ""
        }
    }

    private func catalog(_ filtered: [ModelChoice]) -> some View {
        List(selection: $choice) {
            if !controls.catalogErrors.isEmpty {
                Text(controls.catalogErrors.joined(separator: "\n")).foregroundStyle(Color.slop)
                    .textSelection(.enabled).selectionDisabled()
            }
            HStack {
                Text(controls.busy ? "Loading models…" : "\(filtered.count) \(filtered.count == 1 ? "model" : "models")")
                Spacer()
                Text("Max context")
            }.foregroundStyle(.secondary).selectionDisabled()
            if filtered.isEmpty && !controls.busy {
                Text(controls.models.isEmpty ? "Connect a provider or refresh the catalogs." : "No matching models. Try another search.")
                    .foregroundStyle(.secondary).selectionDisabled()
            }
            ForEach(filtered) { row in
                HStack(spacing: 12) {
                    VStack(alignment: .leading, spacing: 8) {
                        Text(row.id.model).bold().lineLimit(1).truncationMode(.middle).help(row.id.model)
                        Text(row.sourceLabel).foregroundStyle(.secondary).lineLimit(1).help(row.sourceLabel)
                    }
                    Spacer()
                    if current(row) { Text("Current").bold() }
                    Text(row.maximum?.formatted() ?? "Unknown").monospacedDigit()
                }.padding(.vertical, 8).tag(row)
            }
        }.accessibilityLabel("Model catalog").frame(minHeight: 80)
    }

    private var currentSettings: some View {
        let info = controls.info
        let source = controls.models.first(where: current)?.sourceLabel ?? providerTitle(info.string("provider"), name: nil)
        let context = info["context_limit"]?.integer?.formatted() ?? "Automatic"
        let identity = "\(source) · \(info.string("model")) · Context: \(context)"
        let level = info.string("reasoning")
        return VStack(alignment: .leading, spacing: 8) {
            Text(controls.sessionID == nil ? "Defaults for new conversations" : "Changes apply to this conversation and new conversations.")
                .foregroundStyle(.secondary)
            if !info.string("model").isEmpty {
                Text(identity).bold().lineLimit(1).truncationMode(.middle).help(identity).textSelection(.enabled)
                if !controls.levels.isEmpty {
                    Picker("Reasoning", selection: Binding(get: { level }, set: { controls.setReasoning($0) })) {
                        if !controls.levels.contains(level) { Text(level.isEmpty ? "Automatic" : level).tag(level).disabled(true) }
                        ForEach(controls.levels, id: \.self) { Text($0 == "none" ? "No reasoning" : $0.capitalized).tag($0) }
                    }
                } else if !level.isEmpty {
                    Text(level == "none" ? "No reasoning" : "Reasoning: \(level)").foregroundStyle(.secondary)
                }
            }
        }
    }

    private func contextSettings(_ selected: ModelChoice) -> some View {
        let valid = selected.valid(context)
        let identity = "\(selected.sourceLabel) · \(selected.id.model)"
        return VStack(alignment: .leading, spacing: 8) {
            Text(identity).bold().lineLimit(1).truncationMode(.middle).help(identity).textSelection(.enabled)
            HStack(spacing: 12) {
                Button("Back") { choice = nil }
                Text("Context limit")
                TextField("Provider default", text: $context).accessibilityLabel("Context limit in tokens")
                Button("Use Model") {
                    controls.run {
                        try await controls.select(selected, context: context)
                        choice = nil
                    }
                }.buttonStyle(.borderedProminent).disabled(!valid)
            }
            Text("Minimum: 32,768 tokens · Maximum: \(selected.maximum?.formatted() ?? "Unknown") · Leave blank for the provider default.")
                .font(.callout).foregroundStyle(valid ? Color.secondary : Color.slop)
        }
    }
}
