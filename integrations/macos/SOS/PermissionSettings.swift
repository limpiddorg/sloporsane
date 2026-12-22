import SwiftUI

struct PermissionPolicy: Equatable {
    let mode: String
    let confidence: Int
    let api: String
    let endpoint: String
    let model: String
    let hasKey: Bool
    let supported: Bool

    init(_ event: WireValue) {
        let config = event["model_config"]
        mode = event.string("mode")
        confidence = event["confidence"]?.integer ?? 80
        api = config?.string("protocol") ?? ""
        endpoint = config?.string("endpoint") ?? ""
        model = config?.string("model") ?? ""
        hasKey = config?.bool("has_key") == true
        supported = event["info"]?["permission_check_version"]?.integer == 1
    }
}

struct CheckDraft {
    var api: String
    var endpoint: String
    var model: String
    var key = ""
    var confidence: Int

    init(_ policy: PermissionPolicy) {
        api = policy.api
        endpoint = policy.endpoint
        model = policy.model
        confidence = policy.confidence
    }

    var official: String {
        api == "typesafe" ? "https://api.typesafe.ai/v1/systemone" : "https://api.openai.com/v1/decisions"
    }

    var apiLabel: String { api == "typesafe" ? "TypeSafe" : "OpenAI Decisions" }

    func reusable(_ policy: PermissionPolicy) -> Bool {
        policy.hasKey && policy.api == api && policy.endpoint == endpoint
    }

    func fields(_ policy: PermissionPolicy) -> [String: WireValue]? {
        let model = model.trimmingCharacters(in: .whitespacesAndNewlines)
        guard policy.supported, (0...100).contains(confidence), ["typesafe", "openai_decisions"].contains(api),
              !model.isEmpty, !endpoint.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              reusable(policy) || !key.isEmpty || confidence == 0 else { return nil }
        var fields: [String: WireValue] = ["mode": .string("auto"), "check_version": .integer(1),
            "confidence": .integer(Int64(confidence)), "model_config": .object([
                "protocol": .string(api), "endpoint": .string(endpoint), "model": .string(model)])]
        if !key.isEmpty { fields["key"] = .string(key) }
        return fields
    }
}

extension EnvironmentControls {
    func loadPermissions() async throws {
        let event = try await ask("permissions.get")
        guard event.string("type") == "permissions.current" else { throw ConnectionIssue.invalidFrame }
        policy = PermissionPolicy(event)
        grants = []
        if info.bool("remembered_permissions") {
            let response = try await ask("permissions.remembered")
            grants = response["grants"]?.items ?? []
        }
    }

    func selectPolicy(_ fields: [String: WireValue]) async throws {
        let response = try await ask("permissions.select", fields)
        guard response.string("type") == "permissions.selected", response.string("mode") == fields["mode"]?.text,
              response.string("mode") != "auto" || (response["check_version"]?.integer == 1 &&
                  response["confidence"]?.integer == fields["confidence"]?.integer) else { throw ConnectionIssue.invalidFrame }
    }
}

struct PermissionSettings: View {
    let controls: EnvironmentControls

    var body: some View {
        if let policy = controls.policy {
            PermissionForm(controls: controls, policy: policy, draft: CheckDraft(policy), mode: policy.mode)
        } else if controls.busy { Text("Loading policy…") }
        else { Button("Retry Loading Policy") { controls.refresh() } }
    }
}

private struct PermissionForm: View {
    let controls: EnvironmentControls
    let policy: PermissionPolicy
    @State var draft: CheckDraft
    @State var mode: String
    @State private var changing = false
    @State private var forget = false
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        Form {
            Section("Shared permission policy") {
                Picker("Policy", selection: Binding(get: { mode }, set: { choose($0) })) {
                    Text("Ask before").tag("ask")
                    Text("AI Check").tag("auto").disabled(!policy.supported)
                    Text("Danger").tag("danger")
                }.pickerStyle(.segmented)
                if mode == "ask" {
                    Text("You approve actions that require permission.")
                }
                Text("Ask before and Danger apply immediately. Sane and review restrictions always apply.")
                    .foregroundStyle(.secondary)
                Text("Danger skips approval prompts. Actions can delete files. Choose AI Check if unsure.")
                    .foregroundStyle(mode == "danger" ? Color.slop : Color.secondary)
                if !policy.supported { Text("Update the daemon to configure AI Check.").foregroundStyle(Color.slop) }
            }
            if mode == "auto" && policy.supported { aiCheck }
            Section("Remembered approvals · this connection only") {
                if !controls.info.bool("remembered_permissions") {
                    Text("This daemon does not support listing remembered approvals.")
                } else if controls.grants.isEmpty { Text("No remembered approvals") }
                else {
                    ForEach(controls.grants.indices, id: \.self) { i in
                        let grant = controls.grants[i]
                        VStack(alignment: .leading, spacing: 8) {
                            Text(grant.string("permission")).bold()
                            Text(grant.string("scope")).foregroundStyle(.secondary)
                        }.textSelection(.enabled)
                    }
                    Button("Forget All Approvals…", role: .destructive) { forget = true }
                }
            }
        }.formStyle(.grouped)
        .onChange(of: policy) { _, value in mode = value.mode; draft = CheckDraft(value) }
        .onDisappear { draft.key = "" }
        .sheet(isPresented: $changing) { VerifierEditor(draft: draft, policy: policy) { draft = $0 } }
        .alert("Forget all Always approvals on this connection?", isPresented: $forget) {
            Button("Cancel", role: .cancel) {}
            Button("Forget", role: .destructive) {
                controls.run {
                    _ = try await controls.ask("permissions.forget")
                    try await controls.loadPermissions()
                }
            }
        } message: { Text("This does not answer any pending request or change manual approvals in Activity.") }
    }

    private var aiCheck: some View {
        Section("AI Check · changes apply only after Save") {
            VStack(alignment: .leading, spacing: 8) {
                HStack {
                    Text("Minimum allow probability")
                    Spacer()
                    Text("\(draft.confidence)%").bold().monospacedDigit()
                        .foregroundStyle(draft.confidence == 0 ? Color.slop : Color.sane)
                    Stepper("Minimum allow probability", value: $draft.confidence, in: 0...100)
                        .labelsHidden().accessibilityValue("\(draft.confidence)%")
                }
                Slider(value: Binding(get: { Double(draft.confidence) }, set: { draft.confidence = Int($0) }), in: 0...100, step: 1) {
                    Text("Minimum allow probability")
                }.labelsHidden().accessibilityValue("\(draft.confidence)%")
                if draft.confidence == 0 {
                    Text("At 0%, actions pass without calling the verifier. Files can be deleted without approval.")
                        .foregroundStyle(Color.slop)
                } else {
                    Text("Allow actions at or above this threshold. Estimates vary by model and do not guarantee safety.")
                        .foregroundStyle(.secondary)
                }
            }.padding(.vertical, 8)
            if draft.reusable(policy) || !draft.key.isEmpty {
                VStack(alignment: .leading, spacing: 8) {
                    Text("API: \(draft.apiLabel)")
                    Text("Model: \(draft.model)")
                    Text(draft.endpoint).foregroundStyle(.secondary)
                }.textSelection(.enabled)
            } else if draft.confidence != 0 {
                Text("Choose a decision model and enter its dedicated API key.").foregroundStyle(.secondary)
            }
            HStack(spacing: 12) {
                Button("Change Model…") { changing = true }
                Spacer()
                Button("Save AI Check") {
                    guard let fields = draft.fields(policy) else { return }
                    controls.run {
                        try await controls.selectPolicy(fields)
                        draft.key = ""
                        dismiss()
                    }
                }.buttonStyle(.borderedProminent).disabled(draft.fields(policy) == nil)
            }
        }
    }

    private func choose(_ next: String) {
        if next == "auto" { mode = next; return }
        draft = CheckDraft(policy)
        mode = policy.mode
        if next != policy.mode {
            controls.run {
                try await controls.selectPolicy(["mode": .string(next)])
                try await controls.loadPermissions()
            }
        }
    }
}

private struct VerifierEditor: View {
    @State var draft: CheckDraft
    let policy: PermissionPolicy
    let use: (CheckDraft) -> Void
    @State private var fields = false
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            PanelTitle("Change decision model")
            if fields {
                Form {
                    Section(draft.apiLabel) {
                        TextField("Full endpoint URL", text: $draft.endpoint)
                            .onChange(of: draft.endpoint) { draft.key = "" }
                        Button("Use Official Endpoint") { draft.endpoint = draft.official }
                            .disabled(draft.endpoint == draft.official)
                        TextField("Model ID", text: $draft.model)
                        SecureField("Dedicated API key", text: $draft.key)
                        if draft.reusable(policy) {
                            Text("Leave the key blank to keep the saved key for this API and endpoint.").foregroundStyle(.secondary)
                        } else if draft.confidence != 0 {
                            Text("A dedicated key is required for this API and endpoint.").foregroundStyle(.secondary)
                        }
                    }
                }.formStyle(.grouped)
                Text("Use Model updates the draft. Save AI Check applies it.").foregroundStyle(.secondary)
                HStack {
                    Button("Back") { draft.key = ""; fields = false }.keyboardShortcut(.cancelAction)
                    Spacer()
                    Button("Use Model") {
                        draft.endpoint = draft.endpoint.trimmingCharacters(in: .whitespacesAndNewlines)
                        draft.model = draft.model.trimmingCharacters(in: .whitespacesAndNewlines)
                        use(draft)
                        dismiss()
                    }.keyboardShortcut(.defaultAction).disabled(draft.fields(policy) == nil)
                }
            } else {
                Text("Choose a decision API.").foregroundStyle(.secondary)
                Button("OpenAI Decisions…") { edit("openai_decisions") }
                Button("TypeSafe…") { edit("typesafe") }
                Spacer()
                Button("Cancel", role: .cancel) { dismiss() }.keyboardShortcut(.cancelAction)
            }
        }.settingsPanel(width: 520, height: 408).onDisappear { draft.key = "" }
    }

    private func edit(_ api: String) {
        if draft.api != api {
            draft.api = api
            draft.endpoint = api == policy.api ? policy.endpoint : draft.official
            draft.model = api == policy.api ? policy.model : ""
            draft.key = ""
        }
        fields = true
    }
}
