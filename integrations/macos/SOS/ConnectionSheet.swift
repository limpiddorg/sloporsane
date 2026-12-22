import SwiftUI

extension View {
    func settingsPanel(width: CGFloat = 680, height: CGFloat = 560) -> some View {
        font(.custom("DM Sans", size: 14))
            .padding(24)
            .frame(minWidth: 500, idealWidth: width, maxWidth: .infinity,
                   minHeight: 360, idealHeight: height, maxHeight: .infinity)
    }
}

// A daemon diagnostic or path may be longer than the entire sheet. Keep actions reachable.
struct PanelMessage: View {
    let message: String
    var color: Color = .secondary

    var body: some View {
        let text = Text(verbatim: message).textSelection(.enabled).frame(maxWidth: .infinity, alignment: .leading)
        ViewThatFits(in: .vertical) {
            text.fixedSize(horizontal: false, vertical: true)
            ScrollView { text }
        }
        .frame(maxHeight: 64, alignment: .topLeading)
        .foregroundStyle(color)
    }
}

struct ConnectionStatus: View {
    let model: WorkspaceModel
    var owner: UUID? = nil

    var body: some View {
        if let notice = model.notice { PanelMessage(message: notice) }
        if let message = model.browser.errorMessage { PanelMessage(message: message, color: .slop) }
        if model.unpairing { ProgressView("Removing connection…").controlSize(.small) }
        if let progress = model.progress {
            HStack(spacing: 12) {
                ProgressView().controlSize(.small)
                Text(progress)
                Button("Cancel", action: model.cancelAttempt)
            }
        } else if let failure = model.failure {
            PanelMessage(message: failure, color: .slop)
            if let target = model.retryTarget {
                Button("Retry") { model.connect(target, owner: owner) }.help("Retry \(target.label)")
                    .disabled(model.unpairing)
            }
        }
    }
}

struct ConnectionSheet: View {
    let model: WorkspaceModel
    @Environment(\.dismiss) private var dismiss
    @State private var owner = UUID()
    @State private var name = ""
    @State private var address = ""
    @State private var token = ""
    @State private var managed = false
    @State private var origin = ""
    @State private var username = ""
    @State private var password = ""
    @State private var removing: RemoteProfile?

    private var busy: Bool { model.progress != nil || model.unpairing }

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            HStack(spacing: 12) {
                PanelTitle("Connections")
                Spacer()
                if model.current != nil { Button("Disconnect", action: model.disconnect).disabled(busy) }
            }
            Form {
                if let current = model.current {
                    Section("Current connection") {
                        VStack(alignment: .leading, spacing: 8) {
                            Text("Connected to \(current.target.label)").bold().foregroundStyle(Color.sane)
                            Text(current.workspace.path).foregroundStyle(.secondary)
                        }.textSelection(.enabled)
                    }
                    WebAssociation(browser: model.browser, current: current).id(current.id)
                }
                Section("This Mac") { Button("Open Folder…", systemImage: "folder") { model.chooseFolder(owner: owner) } }
                if !model.profiles.isEmpty {
                    Section("Saved connections") {
                        ForEach(model.profiles) { profile in saved(profile) }
                    }
                }
                Section("Add connection") {
                    Picker("Destination", selection: $managed) {
                        Text("Remote").tag(false)
                        Text("Managed account").tag(true)
                    }.pickerStyle(.segmented).labelsHidden()
                    if managed {
                        TextField("Portal URL", text: $origin, prompt: Text("https://portal.example.com"))
                        TextField("Username", text: $username)
                        SecureField("Password", text: $password)
                        Text("Sign-in may start the daemon on a running VM. Only this Mac’s access keys are saved in Keychain.")
                            .foregroundStyle(.secondary)
                        HStack(spacing: 12) {
                            Button("Open Portal") { model.browser.openPortal(address: origin) }.disabled(origin.isEmpty)
                            Spacer()
                            Button("Sign In and Pair") {
                                model.signIn(address: origin, username: username, password: password, owner: owner)
                                password = ""
                            }.buttonStyle(.borderedProminent).disabled(origin.isEmpty || username.isEmpty || password.isEmpty)
                        }
                    } else {
                        TextField("Name (optional)", text: $name)
                        TextField("Daemon URL", text: $address, prompt: Text("wss://host/sos"))
                        SecureField("Daemon token", text: $token, prompt: Text("64 lowercase hexadecimal characters"))
                        Text("Connecting saves this token in Keychain and replaces any previous direct token for this address.")
                            .foregroundStyle(.secondary)
                        Button("Connect and Save") {
                            model.addRemote(name: name, address: address, token: token, owner: owner)
                            token = ""
                        }.buttonStyle(.borderedProminent).disabled(address.isEmpty || token.isEmpty)
                    }
                }
            }
            .formStyle(.grouped)
            .disabled(busy)
            ConnectionStatus(model: model, owner: owner)
            HStack {
                Spacer()
                Button("Done") {
                    model.cancelAttempt(ownedBy: owner)
                    dismiss()
                }.keyboardShortcut(.cancelAction)
            }
        }
        .settingsPanel(width: 560)
        .onChange(of: managed) { token = ""; password = "" }
        .onChange(of: origin) { password = "" }
        .onChange(of: username) { password = "" }
        .onChange(of: address) { token = "" }
        .alert("Remove this connection?", isPresented: Binding(get: { removing != nil }, set: { if !$0 { removing = nil } }),
               presenting: removing) { profile in
            Button("Cancel", role: .cancel) {}
            Button(profile.portal == nil ? "Forget" : "Unpair", role: .destructive) { model.forget(profile) }
        } message: { profile in
            if profile.portal?.renewable == true {
                Text("Revoke this Mac’s device key for \(profile.name) and remove its Keychain entry. Sessions remain on the daemon.")
            } else {
                Text("Remove \(profile.name) from this Mac. Revoke its key separately on the server or in the portal.")
            }
        }
        .onDisappear {
            password = ""
            token = ""
            model.cancelAttempt(ownedBy: owner)
        }
    }

    private func saved(_ profile: RemoteProfile) -> some View {
        let current = model.current?.target == .remote(profile)
        return VStack(alignment: .leading, spacing: 8) {
            Text(profile.name).bold().textSelection(.enabled)
            if profile.name != profile.endpoint.absoluteString {
                Text(profile.endpoint.absoluteString).foregroundStyle(.secondary).textSelection(.enabled)
            }
            if let portal = profile.portal {
                Text("\(portal.username) · \(portal.renewable ? "Renewable" : "Fixed 30-day key")")
                    .foregroundStyle(.secondary).textSelection(.enabled)
            }
            HStack(spacing: 12) {
                if current { Text("Connected").foregroundStyle(Color.sane) }
                else { Button("Connect") { model.connect(.remote(profile), owner: owner) } }
                if profile.portal != nil {
                    Button("Open Portal") { model.browser.open(.portal, for: .remote(profile)) }
                }
                Spacer()
                Button(profile.portal == nil ? "Forget…" : "Unpair…", role: .destructive) { removing = profile }
                    .disabled(current)
                    .help(current ? "Disconnect before removing this connection." : "Remove this connection from this Mac.")
            }.buttonStyle(.bordered)
        }.padding(.vertical, 8)
    }
}

private struct WebAssociation: View {
    let browser: BrowserLinks
    let current: ActiveWorkspace
    @State private var address = ""

    var body: some View {
        Section("Web app") {
            Text(browser.instructions(for: current)).textSelection(.enabled)
            if let url = browser.destination(.webApp, for: current.target) {
                Text(url.absoluteString).foregroundStyle(.secondary).textSelection(.enabled)
                HStack(spacing: 12) {
                    Button("Open Web App") { browser.open(.webApp, for: current.target) }
                    if current.target.account == nil {
                        Button("Remove Link") { browser.associate(nil, with: current.target); address = "" }
                    }
                }.buttonStyle(.bordered)
            } else if current.target.account == nil {
                TextField("Web URL", text: $address, prompt: Text("http://127.0.0.1:8000/"))
                Button("Pair Web App") { browser.associate(address, with: current.target) }.disabled(address.isEmpty)
            } else {
                Text("Web access is not enabled. Check the portal, then pair again.")
            }
            if current.target.account != nil {
                Button("Open Portal") { browser.open(.portal, for: current.target) }.help("Manage power, logs and keys")
            }
        }
    }
}
