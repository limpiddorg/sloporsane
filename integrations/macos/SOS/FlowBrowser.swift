import SwiftUI

struct FlowBrowser: View {
    let model: WorkspaceModel
    let open: (String) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var selected: String?

    private var catalog: FlowCatalog { model.flows }

    private var webHint: String {
        guard let current = model.current else { return "Connect to a workspace to manage Flows." }
        if model.browser.destination(.webApp, for: current.target) != nil {
            return "Verify the daemon and workspace in the browser before editing."
        }
        return current.target.account == nil ? "Pair a web app in File > Connections… to create or edit Flows." :
            "Web access is not enabled. Check the portal, then pair again."
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 12) {
                PanelTitle("Flows")
                if catalog.busy { ProgressView().controlSize(.small).accessibilityLabel("Updating Flows") }
                Spacer(minLength: 0)
                Button("Refresh", systemImage: "arrow.clockwise", action: catalog.refresh)
                    .disabled(catalog.busy || model.current == nil)
                if let current = model.current {
                    let paired = model.browser.destination(.webApp, for: current.target) != nil
                    Button(catalog.snapshot?.flows.isEmpty == true ? "Create in Web App" : "Edit in Web App", systemImage: "arrow.up.right.square") {
                        model.browser.open(.webApp, for: current.target)
                    }.disabled(!paired).help(paired ? model.browser.instructions(for: current) : webHint)
                }
            }
            if let current = model.current {
                let path = "\(current.target.label) · \(current.workspace.path)"
                Text(verbatim: path).foregroundStyle(.secondary).textSelection(.enabled)
                    .lineLimit(1).truncationMode(.middle).help(path)
            }
            if let error = catalog.failure ?? model.browser.errorMessage {
                PanelMessage(message: error, color: .slop)
            }
            if let snapshot = catalog.snapshot, let flow = snapshot.flows.first(where: { $0.id == selected }) ?? snapshot.flows.first {
                let unread = Set(snapshot.runs.filter(\.unread).map(\.flowId))
                let running = Dictionary(grouping: snapshot.runs.filter(\.running), by: \.flowId)
                Picker("Flow", selection: Binding(get: { flow.id }, set: { selected = $0 })) {
                    ForEach(snapshot.flows) { item in
                        let notifying = Set(item.agents.filter { $0.notify == true }.map(\.id))
                        let active = running[item.id]?.contains { notifying.contains($0.agentId) } == true
                        Text(verbatim: item.title + (active ? " · Running" : "") + (unread.contains(item.id) ? " · Unread" : ""))
                            .tag(item.id)
                    }
                }.help(flow.title)
                let index = FlowActivityIndex(snapshot, flowID: flow.id)
                FlowActivity(flow: flow, index: index, catalog: catalog, scope: catalog.scope, canOpen: model.catalog.ready) { id in
                    dismiss()
                    open(id)
                }.id(flow.id).id(catalog.scope)
            } else if catalog.snapshot != nil {
                VStack(spacing: 12) {
                    Spacer(minLength: 0)
                    Wordmark(width: 62)
                    Text("No saved Flows").heroTitle(20)
                    Text("Create a Flow in the web app for this workspace.").foregroundStyle(.secondary)
                    Spacer(minLength: 0)
                    ASCIIWater().frame(minHeight: 0, idealHeight: 60, maxHeight: 76).opacity(0.55)
                        .layoutPriority(-1)
                }.multilineTextAlignment(.center).frame(maxWidth: .infinity, maxHeight: .infinity)
            } else {
                Text(catalog.busy ? "Loading Flows…" : "Refresh to load Flows for this workspace.")
                    .foregroundStyle(.secondary).frame(maxWidth: .infinity, maxHeight: .infinity)
            }
            HStack(spacing: 12) {
                Text(webHint).font(.caption).foregroundStyle(.secondary)
                Spacer()
                Button("Done") { dismiss() }.keyboardShortcut(.cancelAction)
            }
        }.settingsPanel(width: 720)
    }
}

struct FlowActivityIndex {
    let tasks: [FlowTask]
    let requests: [String: String]
    let byTask: [String: [FlowJob]]
    let byID: [String: FlowJob]
    let byAgent: [String: [FlowJob]]
    let unread: [FlowJob]
    let waiting: [FlowQueue]

    init(_ snapshot: FlowSnapshot, flowID: String) {
        tasks = snapshot.tasks.reversed().filter { $0.flowId == flowID }
        requests = Dictionary(uniqueKeysWithValues: tasks.map { ($0.id, $0.request) })
        let jobs = snapshot.runs.filter { $0.flowId == flowID }.reversed()
        byTask = Dictionary(grouping: jobs, by: \.taskId)
        byID = Dictionary(uniqueKeysWithValues: jobs.map { ($0.id, $0) })
        byAgent = Dictionary(grouping: jobs, by: \.agentId)
        unread = jobs.filter(\.unread)
        waiting = snapshot.waiting(in: flowID)
    }

    func agentJobs(_ id: String) -> [FlowJob] {
        let jobs = byAgent[id] ?? []
        return jobs.filter(\.running) + jobs.filter { !$0.running }
    }

    func target(for task: FlowTask) -> FlowJob? {
        let jobs = byTask[task.id] ?? []
        return jobs.first { $0.running && !$0.sessionId.isEmpty } ?? jobs.first { !$0.sessionId.isEmpty }
    }
}

private struct FlowActivity: View {
    let flow: FlowDefinition
    let index: FlowActivityIndex
    let catalog: FlowCatalog
    let scope: UUID
    let canOpen: Bool
    let open: (String) -> Void
    @State private var agentID = ""
    @State private var inbox = false
    @State private var draft = ""
    @State private var markingRead: [FlowJob] = []
    @State private var selecting = false
    @State private var selected = Set<String>()
    @State private var change: FlowChange?

    var body: some View {
        let agents = flow.agents
        let names = Dictionary(uniqueKeysWithValues: agents.map { ($0.id, $0.name) })
        let input = names[agentID] == nil
        let filtered = inbox ? index.unread : index.agentJobs(agentID)
        // A frozen batch for an agent removed from the current Flow still needs to be visible.
        let waiting = index.waiting.filter { !inbox && (input ? names[$0.agentId] == nil : $0.agentId == agentID) }
        HStack(spacing: 12) {
            if inbox {
                Button("Back to Flow", systemImage: "chevron.left") { inbox = false }
                Text("Inbox (\(index.unread.count))").bold().accessibilityAddTraits(.isHeader)
                Spacer()
                if !index.unread.isEmpty {
                    Button("Mark All as Read") { markingRead = Array(index.unread.reversed()) }
                        .disabled(!catalog.ready || catalog.failure != nil || !markingRead.isEmpty)
                        .help("Mark the current unread results in this Flow as read.")
                }
            } else {
                Picker("Jobs", selection: $agentID) {
                    Text("Input").tag("")
                    ForEach(agents) { agent in
                        Text(verbatim: agentLabel(agent)).tag(agent.id)
                    }
                }.help("Choose Input to see all tasks, or an agent to see its jobs and pending results.")
                let count = input ? index.tasks.count : filtered.count
                let running = input ? index.tasks.filter { $0.status == "running" }.count : filtered.filter(\.running).count
                let unit = input ? (count == 1 ? "task" : "tasks") : (count == 1 ? "job" : "jobs")
                Text("\(count) \(unit) · \(running) running").font(.caption).foregroundStyle(.secondary).monospacedDigit()
                Spacer(minLength: 0)
                Button {
                    inbox = true
                } label: {
                    HStack(spacing: 8) {
                        if index.unread.isEmpty { Image(systemName: "tray").accessibilityHidden(true) }
                        else { Signal(.unread).foregroundStyle(Color.seaGlass) }
                        Text("Inbox (\(index.unread.count))")
                    }
                }.help("Unread results in this Flow")
                    .disabled(selecting)
            }
        }
        .onChange(of: agents.map(\.id)) { _, ids in
            if !ids.contains(agentID) { agentID = "" }
        }
        .onChange(of: agentID) { cancelSelection() }
        // Wait for each acknowledgement. Don't clear results that arrived after the click.
        .onChange(of: catalog.busy ? nil : markingRead.last?.id) { _, next in
            guard next != nil else { return }
            guard catalog.ready, catalog.failure == nil else { markingRead = []; return }
            while let job = markingRead.popLast() {
                catalog.acknowledge(job)
                if catalog.busy { break }
            }
        }
        if input && !inbox {
            HStack(alignment: .bottom, spacing: 12) {
                TextField("Describe a task for this Flow", text: $draft, axis: .vertical)
                    .lineLimit(1...5).textFieldStyle(.roundedBorder)
                Button("Add Task", systemImage: "plus") {
                    let sent = draft
                    catalog.submit(flow.id, request: sent) { if draft == sent { draft = "" } }
                }.buttonStyle(.borderedProminent).keyboardShortcut(.return, modifiers: .command)
                    .disabled(!catalog.ready || draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    .help("Start this task at all connected Flow inputs (⌘Return).")
            }
        } else if !inbox {
            selectionControls(filtered)
        }
        List {
            ForEach(waiting.indices, id: \.self) { i in
                let queue = waiting[i]
                let receiver = queue.agentName ?? names[queue.agentId] ?? queue.agentId
                pendingResults(queue, receiver: receiver)
            }
            if input && !inbox {
                if index.tasks.isEmpty { Text("No tasks yet. Describe one above to get started.").foregroundStyle(.secondary) }
                ForEach(index.tasks) { task in
                    VStack(alignment: .leading, spacing: 8) {
                        HStack(spacing: 8) {
                            if let target = index.target(for: task) {
                                Button("Task #\(task.id)") { open(target.sessionId) }.buttonStyle(.link)
                                    .disabled(!canOpen || !catalog.ready).help("Open \(target.title)")
                                    .accessibilityLabel("Task #\(task.id), open \(target.title)")
                            } else { Text("Task #\(task.id)").bold() }
                            if let version = task.version { Text("Flow v\(version)").foregroundStyle(.secondary) }
                            Spacer()
                            Text(task.label)
                        }
                        Text(verbatim: task.request).textSelection(.enabled)
                        ForEach(index.byTask[task.id] ?? []) { job in jobRow(job) }
                    }.padding(.vertical, 8)
                }
            } else {
                if filtered.isEmpty { Text(inbox ? "No unread results." : "No jobs yet for this agent.").foregroundStyle(.secondary) }
                ForEach(filtered) { job in
                    VStack(alignment: .leading, spacing: 8) {
                        if selecting && !inbox {
                            Toggle(isOn: Binding(get: { selected.contains(job.id) }, set: { checked in
                                if checked { selected.insert(job.id) } else { selected.remove(job.id) }
                            })) {
                                JobHeading(job: job).frame(maxWidth: .infinity, alignment: .leading).contentShape(Rectangle())
                            }.toggleStyle(.checkbox).disabled(!catalog.ready || !job.canDelete)
                                .help(job.canDelete ? "Select \(job.title)" : "This job cannot be deleted.")
                        } else { jobRow(job, allowDeletion: !inbox) }
                        if let request = index.requests[job.taskId] {
                            Text(verbatim: "Task #\(job.taskId) · \(request)").textSelection(.enabled).foregroundStyle(.secondary)
                        }
                    }.padding(.vertical, 8)
                        .listRowBackground(selected.contains(job.id) && !inbox ? Color.primary.opacity(0.08) : Color.clear)
                }
            }
        }.listStyle(.inset)
            .sheet(item: $change) { action in
                FlowChangeReview(change: action, flow: flow, requests: index.requests, catalog: catalog, scope: scope) {
                    change = nil
                    cancelSelection()
                }
            }
    }

    private func cancelSelection() {
        selecting = false
        selected.removeAll()
    }

    private func selectionControls(_ jobs: [FlowJob]) -> some View {
        let eligible = jobs.filter(\.canDelete)
        let marked = eligible.filter { selected.contains($0.id) }
        return HStack(spacing: 8) {
            if selecting {
                Text("\(marked.count) selected").foregroundStyle(.secondary)
                Spacer()
                Button("Cancel", action: cancelSelection)
                TrashButton(title: "Delete selected jobs") { change = .delete(marked) }
                    .disabled(!catalog.ready || marked.isEmpty)
            } else {
                Spacer()
                Button("Select") { selecting = true }.disabled(!catalog.ready || eligible.isEmpty)
                    .help("Select jobs to delete from this Flow")
            }
        }.onChange(of: eligible.map(\.id)) { _, ids in selected.formIntersection(ids) }
    }

    private func pendingResults(_ queue: FlowQueue, receiver: String) -> some View {
        let jobs = queue.runIds.compactMap { index.byID[$0] }
        return Section("Pending results for \(receiver) · \(queue.runIds.count) · Oldest first") {
            if let version = queue.version {
                Text(verbatim: ["Flow v\(version)", queue.provider].compactMap { $0 }.joined(separator: " · "))
                    .foregroundStyle(.secondary)
            }
            if let trigger = queue.trigger {
                TriggerProgress(group: trigger, receivedAt: catalog.receivedAt, timers: catalog.supportsTimers)
            }
            if let hint = queue.hint, !hint.isEmpty { Text(verbatim: hint).foregroundStyle(.secondary) }
            if catalog.supportsTriggers, queue.triggerable, !selecting, jobs.count == queue.runIds.count {
                Button("Trigger now with \(jobs.count) \(jobs.count == 1 ? "result" : "results")…") {
                    change = .trigger(queue, jobs)
                }.buttonStyle(.bordered).disabled(!catalog.ready)
            }
            ForEach(jobs) { job in jobRow(job) }
        }
    }

    private func agentLabel(_ agent: FlowDefinition.Node) -> String {
        let jobs = index.byAgent[agent.id] ?? []
        let pending = index.waiting.filter { $0.agentId == agent.id }.reduce(0) { $0 + $1.runIds.count }
        var title = agent.name
        if jobs.contains(where: \.running) { title += " · Running" }
        if jobs.contains(where: \.unread) { title += " · Unread" }
        if pending > 0 { title += " · \(pending) pending" }
        return title
    }

    private func jobRow(_ job: FlowJob, allowDeletion: Bool = false) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            JobHeader(job: job, catalog: catalog) {
                if job.sessionId.isEmpty {
                    Text(job.status == "queued" || job.running ? "Awaiting conversation" : "No conversation").foregroundStyle(.secondary)
                } else {
                    Button("Open Job") { open(job.sessionId) }.disabled(!canOpen || !catalog.ready)
                        .accessibilityLabel("Open job: \(job.title)").help("Open the conversation for \(job.title)")
                }
                if allowDeletion && job.canDelete {
                    TrashButton(title: "Delete \(job.title)") { change = .delete([job]) }.disabled(!catalog.ready)
                }
            }
            if !job.output.isEmpty {
                if job.sessionId.isEmpty {
                    Text(verbatim: job.output).textSelection(.enabled).foregroundStyle(job.failed ? Color.slop : .primary)
                } else {
                    DisclosureGroup(job.status == "error" ? "Error details" : "Result") {
                        Text(verbatim: job.output).textSelection(.enabled).frame(maxWidth: .infinity, alignment: .leading)
                    }
                }
            }
        }
    }
}

struct JobHeader<Actions: View>: View {
    let job: FlowJob
    let catalog: FlowCatalog
    @ViewBuilder let actions: () -> Actions

    var body: some View {
        ViewThatFits(in: .horizontal) {
            HStack(spacing: 8) { JobHeading(job: job); Spacer(minLength: 0); buttons }
            VStack(alignment: .leading, spacing: 8) { JobHeading(job: job); buttons }
        }.frame(maxWidth: .infinity, alignment: .leading)
    }

    private var buttons: some View {
        HStack(spacing: 8) {
            if job.unread {
                Button("Mark as Read") { catalog.acknowledge(job) }.disabled(!catalog.ready)
                    .accessibilityLabel("Mark \(job.title) as read")
            }
            actions()
        }.buttonStyle(.bordered).controlSize(.small)
    }
}

private struct JobHeading: View {
    let job: FlowJob

    var body: some View {
        HStack(spacing: 8) {
            if job.running { Buoy(size: 16) }
            else if job.status == "queued" { Image(systemName: "clock").foregroundStyle(.secondary).accessibilityHidden(true) }
            else if job.status == "success" { Signal(.success).foregroundStyle(Color.sane) }
            else if job.failed { Signal(.failure).foregroundStyle(Color.slop) }
            if job.unread {
                Signal(.unread).foregroundStyle(Color.seaGlass).accessibilityElement().accessibilityLabel("Unread result")
            }
            Text(verbatim: job.title).font(.custom("DM Sans", size: 14).weight(.medium)).lineLimit(2).help(job.title)
            Text(job.label).foregroundStyle(job.failed ? Color.slop : .secondary)
        }.accessibilityElement(children: .combine)
    }
}

private struct TriggerProgress: View {
    let group: FlowCondition.Group
    let receivedAt: ContinuousClock.Instant
    let timers: Bool

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text("\(group.op.uppercased()) group · \(group.satisfied ? "Satisfied" : "Waiting")")
                .font(.caption.bold()).foregroundStyle(group.satisfied ? Color.sane : .secondary)
            ForEach(group.children.indices, id: \.self) { i in
                switch group.children[i] {
                case .group(let nested):
                    TriggerProgress(group: nested, receivedAt: receivedAt, timers: timers)
                case .result(let result):
                    let verdict = result.event == "finished" ? "Either" : result.event.capitalized
                    HStack(spacing: 8) {
                        Text(verbatim: "\(result.name) · \(verdict)")
                        Spacer(minLength: 0)
                        Text("\(result.received)/\(result.count) · \(result.satisfied ? "Satisfied" : "Waiting")")
                            .monospacedDigit().foregroundStyle(result.satisfied ? Color.sane : .secondary)
                    }.accessibilityElement(children: .combine)
                case .timer(let timer):
                    HStack(spacing: 8) {
                        Label("Timer · \(timer.durationSeconds)s", systemImage: "clock")
                        Spacer(minLength: 0)
                        if timers && !timer.satisfied {
                            TimelineView(.periodic(from: .now, by: 1)) { _ in
                                let seconds = timer.remaining(after: receivedAt.duration(to: .now))
                                Text(verbatim: String(format: "%02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60))
                                    .monospacedDigit().accessibilityLabel("\(seconds) seconds remaining")
                            }
                        }
                        Text(timer.satisfied ? "Satisfied" : "Waiting").foregroundStyle(timer.satisfied ? Color.sane : .secondary)
                    }.accessibilityElement(children: .combine)
                }
            }.padding(.leading, 8)
        }.padding(.vertical, 4)
    }
}

private enum FlowChange: Identifiable {
    case trigger(FlowQueue, [FlowJob])
    case delete([FlowJob])

    var jobs: [FlowJob] {
        switch self {
        case .trigger(_, let jobs), .delete(let jobs): jobs
        }
    }

    var id: String {
        switch self {
        case .trigger(let batch, _): "trigger:\(batch.agentId)"
        case .delete: "delete"
        }
    }
}

private struct FlowChangeReview: View {
    let change: FlowChange
    let flow: FlowDefinition
    let requests: [String: String]
    let catalog: FlowCatalog
    let scope: UUID
    let accepted: () -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var submitted = false

    private var valid: Bool {
        guard scope == catalog.scope, let snapshot = catalog.snapshot else { return false }
        switch change {
        case .trigger(let batch, _): return catalog.supportsTriggers && snapshot.canTrigger(batch)
        case .delete(let jobs): return !jobs.isEmpty && jobs.allSatisfy(snapshot.canDelete)
        }
    }

    private var deletionTitle: String {
        change.jobs.count == 1 ? "Delete job" : "Delete \(change.jobs.count) jobs"
    }

    var body: some View {
        let busy = submitted && catalog.busy
        VStack(alignment: .leading, spacing: 12) {
            switch change {
            case .trigger(let batch, let jobs):
                PanelTitle("Trigger \(batch.agentName ?? batch.agentId) now?").lineLimit(2)
                Text(verbatim: [flow.name, batch.version.map { "Flow v\($0)" }, batch.provider].compactMap { $0 }.joined(separator: " · "))
                    .foregroundStyle(.secondary).lineLimit(2)
                Text("The trigger is incomplete. This sends all pending results (\(jobs.count)) in this batch and resets its counters.")
            case .delete:
                PanelTitle("\(deletionTitle)?")
                Text(verbatim: flow.name).foregroundStyle(.secondary)
                Text("This removes the listed jobs and their waiting results from the Flow. Tasks and conversation histories are kept.")
            }
            List(change.jobs) { job in
                VStack(alignment: .leading, spacing: 4) {
                    JobHeading(job: job)
                    Text(verbatim: "Task #\(job.taskId) · \(requests[job.taskId] ?? "")").font(.caption).foregroundStyle(.secondary)
                        .lineLimit(2).help(requests[job.taskId] ?? job.title)
                }.padding(.vertical, 4)
            }.listStyle(.inset).frame(minHeight: 72)
            if let error = catalog.failure, submitted {
                PanelMessage(message: error, color: .slop)
            } else if !valid && !catalog.busy {
                Text("The results changed. Cancel and review the current jobs.").foregroundStyle(Color.slop)
            }
            HStack(spacing: 12) {
                if busy { ProgressView("Waiting for confirmation…").controlSize(.small) }
                Spacer()
                Button("Cancel") { dismiss() }.keyboardShortcut(.cancelAction).disabled(busy)
                Group {
                    switch change {
                    case .trigger(let batch, _):
                        Button("Trigger now") {
                            submitted = true
                            catalog.triggerConfirmed(batch, scope: scope, accepted: accepted)
                        }.buttonStyle(.borderedProminent)
                    case .delete(let jobs):
                        TrashButton(title: deletionTitle) {
                            submitted = true
                            catalog.deleteConfirmed(jobs, scope: scope, accepted: accepted)
                        }
                    }
                }.disabled(!catalog.ready || !valid)
            }
        }.settingsPanel(width: 520, height: 400).interactiveDismissDisabled(busy)
    }
}
