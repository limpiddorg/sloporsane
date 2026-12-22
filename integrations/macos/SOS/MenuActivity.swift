import CryptoKit
import Foundation

enum MenuAction: Hashable {
    case open(String), newChat, flows, folder, connections, settings, show
}

enum AlertCategory: String, Codable, CaseIterable {
    case decisions = "Approvals and questions"
    case reviews = "Steps ready for review"
    case replies = "Unread replies"
    case jobs = "Unread Flow results"
    case quota = "Low usage limits"
}

struct MenuEvent: Identifiable {
    let id: String
    let action: MenuAction?
    let category: AlertCategory?
    let status: String
    let title: String
    let workspace: String
    var agents = 0
    var started: Date?

    // Only this opaque key leaves the app. A daemon ID can contain a username or socket path.
    private static func key(_ parts: String...) -> String {
        let identity = parts.map { "\($0.utf8.count):\($0)" }.joined()
        return Data(SHA256.hash(data: Data(identity.utf8))).base64EncodedString()
    }

    static func decision(_ waitingFor: String?) -> String? {
        switch waitingFor {
        case "permission": "Approval needed"
        case "question": "Reply needed"
        case "bash_prompt": "Input needed"
        default: nil
        }
    }

    static func session(_ item: SessionSummary, activity: SessionActivity?, summary: SessionAttention?, daemon: String) -> Self? {
        let category: AlertCategory?
        let status: String
        if let waiting = decision(activity?.waitingFor) {
            category = .decisions; status = waiting
        } else if let step = summary?.reviewStep, step >= 0, step < Int.max {
            category = .reviews; status = "Review step \(step + 1)"
        } else if activity?.working == true {
            category = nil; status = "Working"
        } else if item.unseenCompletion == true && activity?.openedBy == nil {
            category = .replies; status = "Unread reply"
        } else { return nil }
        let token = summary?.eventId ?? String(item.lastSent)
        let start = summary?.startedAt.map { Date(timeIntervalSince1970: Double($0) / 1000) }
        return Self(id: key(daemon, item.id, status, token), action: .open(item.id), category: category,
                    status: status, title: item.label, workspace: item.workspace, agents: summary?.agents ?? 0, started: start)
    }

    static func job(_ job: FlowJob, waitingFor: String? = nil, summary: SessionAttention? = nil,
                    ready: Bool, daemon: String, workspace: String) -> Self? {
        guard job.running || job.unread else { return nil }
        let waiting = job.running ? decision(waitingFor) : nil
        let status = waiting ?? (job.running ? "Running job" : (job.failed ? "Job failed" : "Job completed"))
        let category: AlertCategory? = waiting != nil ? .decisions : (job.running ? nil : .jobs)
        let destination: MenuAction = job.sessionId.isEmpty ? .flows : .open(job.sessionId)
        let token = waiting == nil ? "" : (summary?.eventId ?? waiting ?? "")
        let start = summary?.startedAt.map { Date(timeIntervalSince1970: Double($0) / 1000) }
        return Self(id: key(daemon, workspace, "job", job.id, token), action: ready ? destination : nil,
                    category: category, status: status, title: job.title, workspace: workspace,
                    agents: summary?.agents ?? 0, started: start)
    }

    static func quota(_ token: String, daemon: String) -> Self {
        Self(id: key(daemon, "quota", token), action: .settings, category: .quota,
             status: "Low remaining quota", title: "Usage & Limits", workspace: "")
    }
}

struct MenuActivity {
    var attention: [MenuEvent] = []
    var running: [MenuEvent] = []

    @MainActor init(_ model: WorkspaceModel) {
        guard let current = model.current, model.catalog.ready else { return }
        let daemon = model.daemonID(for: current.target)
        let catalog = model.catalog.snapshot
        for item in catalog.sessions {
            if let event = MenuEvent.session(item, activity: catalog.activity[item.id], summary: catalog.attention[item.id],
                                             daemon: daemon) { add(event) }
        }
        for job in model.flows.jobs.reversed() where job.running || job.unread {
            if let event = MenuEvent.job(job, waitingFor: catalog.activity[job.sessionId]?.waitingFor,
                                         summary: catalog.attention[job.sessionId],
                                         ready: model.flows.ready, daemon: daemon, workspace: current.workspace.path) {
                add(event)
            }
        }
        if let alert = model.quota.lowAlert { add(.quota(alert, daemon: daemon)) }
    }

    private mutating func add(_ event: MenuEvent) {
        if event.category == nil { running.append(event) } else { attention.append(event) }
    }
}
