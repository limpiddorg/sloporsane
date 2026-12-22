import SwiftUI

struct RunningTool: Identifiable {
    let id: String
    let name: String
    let label: String
    var slow = false
    var job: String?

    var status: String? {
        if name == "bash" && slow { return "Running \(label)" }
        guard name == "wait" else { return nil }
        let status = label.replacing(/[. …]+$/, with: "")
        return status.isEmpty || status == "wait" ? "Waiting" : status
    }

    // Keep only the display label, never a command, prompt value or file body.
    init?(_ part: WireValue, userSkill: String?) {
        id = part.string("callId")
        let tool = part.string("toolName")
        let args = part["arguments"]
        let detail: String?
        switch tool {
        case "", "report_implementation_progress", "complete_implementation_step", "submit_objective_plan",
             "patch_objective_plan", "submit_implementation_plan": return nil
        case "wait": detail = args?["status"]?.text
        case "bash", "bash_prompt": detail = args?["mainCommand"]?.text
        case "grep", "glob": detail = args?["pattern"]?.text
        case "read", "write", "edit": detail = args?["filePath"]?.text
        case "skill": detail = userSkill ?? args?["name"]?.text
        default: detail = nil
        }
        name = tool.hasPrefix("mcp_") ? "mcp" : tool
        let text = (detail ?? "").split(whereSeparator: \.isNewline).joined(separator: " ")
            .trimmingCharacters(in: .whitespaces)
        label = text.isEmpty ? name : text
    }
}

struct LiveActivity {
    var tools: [RunningTool] = []
    var reasoning: String?
    var started: ContinuousClock.Instant?

    mutating func apply(_ event: WireValue) {
        if event.string("type") == "execution.command_slow",
           let i = tools.firstIndex(where: { $0.id == event.string("callId") }) { tools[i].slow = true }
        for message in event["messages"]?.items ?? [] {
            if message.string("role") == "system" {
                let id = message.string("id")
                tools.removeAll { $0.job.map { "background_" + $0 == id } == true }
                continue
            }
            for part in message["content"]?.items ?? [] {
                let call = part.string("callId")
                switch part.string("type") {
                case "reasoning":
                    if let text = part["text"]?.text, !text.isEmpty { reasoning = text }
                case "tool_call" where !call.isEmpty:
                    tools.removeAll { $0.id == call }
                    if let tool = RunningTool(part, userSkill: message["user_skill"]?.text) { tools.append(tool) }
                case "tool_result" where !call.isEmpty:
                    if let job = part["metadata"]?["background_job"]?.text, !job.isEmpty,
                       let i = tools.firstIndex(where: { $0.id == call }) {
                        tools[i].job = job
                    } else { tools.removeAll { $0.id == call } }
                default: break
                }
            }
        }
    }
}

struct ActivityStatus: View {
    let activity: LiveActivity

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 8) {
                ProgressView().controlSize(.small).accessibilityHidden(true)
                Text("Activity").font(.custom("DM Sans", size: 14).weight(.medium))
                if let started = activity.started {
                    TimelineView(.periodic(from: .now, by: 1)) { _ in
                        let elapsed = max(0, started.duration(to: .now).components.seconds)
                        Text(Duration.seconds(elapsed).formatted(.units(allowed: [.hours, .minutes, .seconds], width: .narrow)))
                            .monospacedDigit().foregroundStyle(.secondary)
                    }
                }
            }
            if let reasoning = activity.reasoning {
                DisclosureGroup("Reasoning") {
                    ScrollView { SaneDocument(text: reasoning).padding(.trailing, 8) }.frame(maxHeight: 128)
                }.padding(.leading, 24)
            }
            if !activity.tools.isEmpty {
                ViewThatFits(in: .vertical) {
                    tools.fixedSize(horizontal: false, vertical: true)
                    ScrollView { tools }
                }.frame(maxHeight: 104).padding(.leading, 24)
            }
        }
        .frame(maxWidth: 800, alignment: .leading).padding(.horizontal, 24).padding(.vertical, 12)
        .frame(maxWidth: .infinity).font(.callout)
    }

    private var tools: some View {
        VStack(alignment: .leading, spacing: 8) {
            ForEach(activity.tools) { tool in
                HStack(spacing: 8) {
                    if let status = tool.status {
                        WaitLabel(status: status)
                    } else {
                        Text(verbatim: tool.name)
                        if tool.label != tool.name {
                            Text(verbatim: tool.label).foregroundStyle(.secondary).help(tool.label)
                        }
                    }
                    if tool.job != nil { Text("Background").foregroundStyle(Color.seaGlass) }
                }.lineLimit(1).truncationMode(.middle).accessibilityElement(children: .combine)
            }
        }.frame(maxWidth: .infinity, alignment: .leading)
    }
}

private struct WaitLabel: View {
    let status: String
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.colorScheme) private var scheme

    var body: some View {
        if reduceMotion { Text(verbatim: status + "…") }
        else {
            TimelineView(.animation(minimumInterval: 1.0 / 20)) { context in
                let seconds = context.date.timeIntervalSinceReferenceDate.truncatingRemainder(dividingBy: 3)
                let center = seconds / 2 - 0.25
                let ink = scheme == .dark ? Color.white : Color.primary
                HStack(spacing: 0) {
                    Text(verbatim: status).foregroundStyle(LinearGradient(
                        colors: [ink.opacity(0.7), ink, ink.opacity(0.7)],
                        startPoint: UnitPoint(x: center - 0.25, y: 0), endPoint: UnitPoint(x: center + 0.25, y: 0)))
                    Text(verbatim: String(repeating: ".", count: Int(seconds * 2) % 3 + 1))
                        .frame(width: 16, alignment: .leading).accessibilityHidden(true)
                }
            }
        }
    }
}
