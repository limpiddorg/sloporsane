import SwiftUI

extension SessionReader {
    // A fork can contain the job's anchor but is never the job's session.
    var flowJob: FlowJob? {
        guard flowSession, let id = page?.session.id, !id.isEmpty else { return nil }
        return model?.flows.jobs.first { $0.sessionId == id }
    }

    var canQueueFlow: Bool {
        ready && flowJob?.running == true && live.executing && live.turn?.isEmpty == false &&
            turn.info.bool("flow_message_queue") && live.permission == nil && live.question == nil
    }

    var canResumeFlow: Bool {
        ready && flowJob?.canResume == true && !live.executing && live.queued == nil &&
            live.permission == nil && live.question == nil
    }

    var flowSendReady: Bool {
        model?.flows.ready == true && !turn.busy && turn.secondsLeft() == 0 && controlPeer != nil &&
            position.composition.files.isEmpty && !position.readingFiles
    }

    func queueFlow() {
        guard canQueueFlow, live.queued == nil, let job = flowJob else { return }
        sendFlow(SessionRequest(type: "message.queue", sessionId: job.sessionId, afterRequestId: live.turn,
                                previousQueueId: "", interpretCommands: false))
    }

    func resumeFlow(quick: Bool = false) {
        guard canResumeFlow, let job = flowJob, !quick || job.status == "error" else { return }
        sendFlow(SessionRequest(type: "flow.resume", sessionId: job.sessionId, runId: job.id), quick: quick)
    }

    private func sendFlow(_ command: SessionRequest, quick: Bool = false) {
        guard flowSendReady else { return }
        let literal = MessageDraft(text: quick ? "Resume" : position.draft, literal: true)
        guard !literal.empty else { return }
        var request = command
        do { request.text = try literal.combinedText() }
        catch { turn.failure = error.localizedDescription; return }
        // A quick action never takes ownership of the user's draft, even on rejection.
        turn.submitted = quick ? MessageDraft() : literal
        if !quick { position.composition = MessageDraft() }
        perform(request)
    }

    func recoverPending(_ draft: WireValue, sessionId: String) {
        if flowSession && !sessionId.isEmpty {
            position.composition.prepend(MessageDraft(text: draft.string("text"), literal: true))
        } else {
            position.recovered = draft
        }
    }
}

struct FlowResumeAction: View {
    let reader: SessionReader

    var body: some View {
        if reader.canResumeFlow && reader.flowJob?.status == "error" {
            TimelineView(.animation(minimumInterval: 0.25, paused: reader.turn.secondsLeft() == 0)) { _ in
                Button("Resume") { reader.resumeFlow(quick: true) }.controlSize(.small)
                    .disabled(!reader.flowSendReady)
                    .help("Send “Resume” to this job without changing your draft.")
            }
        }
    }
}

struct FlowComposer: View {
    let reader: SessionReader
    private var turn: TurnControls { reader.turn }

    var body: some View {
        @Bindable var position = reader.position
        VStack(alignment: .leading, spacing: 8) {
            if let job = reader.flowJob, let catalog = reader.model?.flows {
                JobHeader(job: job, catalog: catalog) {
                    Button(reader.forking ? "Forking…" : "Fork to chat", systemImage: "arrow.triangle.branch") {
                        reader.forkFlow(job)
                    }.disabled(!reader.canForkFlow(job))
                        .help("Open an independent chat from the original request without changing the job.")
                    if reader.live.executing {
                        Button(turn.cancelling == nil ? "Stop" : "Stopping…", role: .destructive) { reader.cancelExecution() }
                            .disabled(!reader.ready || turn.cancelling != nil).help("Stop this job. Completed changes may remain.")
                    }
                }
                if job.status == "error", !job.output.isEmpty {
                    PanelMessage(message: job.output, color: .slop)
                }
            } else if reader.model?.flows.busy == true {
                ProgressView("Updating job…").controlSize(.small)
            } else if reader.model?.flows.failure == nil {
                Text("This job is no longer available.").foregroundStyle(.secondary)
            }
            if let catalog = reader.model?.flows, let failure = catalog.failure {
                HStack(spacing: 8) {
                    PanelMessage(message: failure, color: .slop)
                    Button("Refresh Flows", action: catalog.refresh).disabled(catalog.busy)
                }
            }
            if let message = turn.failure ?? position.warning ?? turn.notice {
                HStack(spacing: 8) {
                    PanelMessage(message: message, color: turn.failure == nil ? .secondary : .slop)
                    Button("Dismiss") { turn.failure = nil; position.warning = nil; turn.notice = nil }
                }
            }
            if let retry = turn.retry { Text(retry).foregroundStyle(Color.slop) }
            if let sending = turn.pending?.text { Text(verbatim: "Sending: \(sending)").foregroundStyle(.secondary).lineLimit(2) }
            if let draft = position.unconfirmed, !draft.empty {
                recovery("Unconfirmed input", draft.text) { position.unconfirmed = nil }
            }
            if let revision = position.editRevision, revision != reader.live.queued?["requestId"]?.text {
                recovery("Pending changed elsewhere", position.editText) { position.editRevision = nil; position.editText = "" }
            }
            if let queued = reader.live.queued { pending(queued) }
            let queueing = reader.canQueueFlow
            if queueing || reader.canResumeFlow {
                TextField(queueing ? "Message this running job" : "Send a follow-up to resume this job", text: $position.draft, axis: .vertical)
                    .lineLimit(1...5).textFieldStyle(.roundedBorder).controlSize(.regular)
                    .font(.custom("DM Sans", size: 14)).help("Job messages are literal text. Slash commands are not interpreted.")
                TimelineView(.animation(minimumInterval: 0.25, paused: turn.secondsLeft() == 0)) { _ in
                    HStack(spacing: 8) {
                        if turn.secondsLeft() > 0 {
                            Text("Send in \(turn.secondsLeft())s").monospacedDigit().foregroundStyle(.secondary)
                        } else if reader.live.queued != nil {
                            Text("Edit or recall Pending to change the queued message.").foregroundStyle(.secondary)
                        } else {
                            Text("Literal text only").foregroundStyle(.secondary)
                        }
                        Spacer(minLength: 0)
                        Button(queueing ? "Queue" : "Send") {
                            if queueing { reader.queueFlow() } else { reader.resumeFlow() }
                        }.keyboardShortcut(.return, modifiers: .command).buttonStyle(.borderedProminent)
                            .disabled(!reader.flowSendReady || reader.live.queued != nil || position.composition.empty)
                            .help(queueing ? "Queue a message for this job (⌘Return)." : "Resume with this message (⌘Return).")
                    }
                }
            } else if !position.draft.isEmpty {
                PanelMessage(message: "Unsent draft: \(position.draft)")
            }
        }.controlSize(.small).frame(maxWidth: 800, alignment: .leading)
            .padding(.horizontal, 24).padding(.vertical, 16).frame(maxWidth: .infinity)
            .background(alignment: .bottom) {
                ASCIIWater().frame(height: 60).opacity(0.10)
                    .mask(LinearGradient(colors: [.black, .clear], startPoint: .top, endPoint: .bottom))
            }
    }

    private func pending(_ queued: WireValue) -> some View {
        @Bindable var position = reader.position
        let revision = queued.string("requestId")
        return VStack(alignment: .leading, spacing: 8) {
            if position.editRevision == revision {
                TextField("Edit Pending", text: $position.editText, axis: .vertical)
                    .lineLimit(1...4).textFieldStyle(.roundedBorder).controlSize(.regular)
                HStack(spacing: 8) {
                    Text("Pending").font(.caption.bold())
                    Spacer(minLength: 0)
                    Button("Cancel") { position.editRevision = nil; position.editText = "" }
                    TimelineView(.animation(minimumInterval: 0.25, paused: turn.secondsLeft() == 0)) { _ in
                        Button("Update") { reader.changePending(revision: revision, replacement: position.editText) }
                            .disabled(turn.secondsLeft() > 0 || position.editText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                    }
                }
            } else {
                HStack(spacing: 8) {
                    Text("Pending").font(.caption.bold())
                    Spacer(minLength: 0)
                    if position.editRevision == nil {
                        Button("Edit") { position.editText = queued.string("text"); position.editRevision = revision }
                            .help("Edit the pending message")
                    }
                    Button("Recall") { reader.changePending(revision: revision) }
                        .help("Remove Pending and restore the message to your draft.")
                }
                Text(verbatim: queued.string("text")).lineLimit(3).textSelection(.enabled)
            }
        }.disabled(!reader.canQueueFlow || turn.busy || revision.isEmpty)
    }

    private func recovery(_ label: String, _ text: String, clear: @escaping () -> Void) -> some View {
        HStack(spacing: 8) {
            Text(label).font(.caption.bold())
            Text(verbatim: text).textSelection(.enabled).lineLimit(2)
            Spacer()
            Button("Insert") { reader.position.restore(text); clear() }
            Button("Discard", role: .destructive, action: clear)
        }
    }
}
