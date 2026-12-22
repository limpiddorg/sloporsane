import Foundation
import Observation

struct ReadingScope: Hashable, Codable {
    let daemon: String
    let launch: String
}

private struct PositionKey: Hashable {
    let scope: ReadingScope
    let workspace: String
    let session: String
}

@MainActor @Observable
final class ReadingPane {
    let reader = SessionReader()
    private(set) var scope: ReadingScope?
    private(set) var selected: String?
    private var connectionID: UUID?
    private var selections: [ReadingScope: String] = [:]
    private var positions: [PositionKey: ReadingPosition] = [:]
    private var createdID: String?
    private var pendingMove: (id: String, workspace: String)?
    var removingWorktrees = false
    var workspaceNotice: String?

    // A draft already has a configured peer, including its session.new temporary flag.
    // Only the welcome screen should open independent workspace or settings controls.
    func controlsPeer() throws -> DaemonConnection? {
        guard selected != nil || reader.composing else { return nil }
        guard let peer = reader.controlPeer else { throw ConnectionIssue("Wait for the conversation to connect, then try again.") }
        return peer
    }

    func bind(_ model: WorkspaceModel, restored: String? = nil) {
        guard let active = model.current else {
            reader.stop()
            pendingMove = nil
            connectionID = nil
            scope = nil
            selected = nil
            return
        }
        if connectionID != active.id {
            reader.stop()
            pendingMove = nil
            workspaceNotice = nil
            let key = ReadingScope(daemon: model.daemonID(for: active.target), launch: active.workspace.path)
            connectionID = active.id
            scope = key
            selected = selections[key] ?? restored
        } else if scope?.launch != active.workspace.path {
            let key = ReadingScope(daemon: model.daemonID(for: active.target), launch: active.workspace.path)
            scope = key
            selections[key] = selected
        }
        guard model.catalog.ready else { return }
        // Creation can be visible at the launch path before the workspace switch is published.
        if let pendingMove, model.catalog.snapshot.sessions.contains(where: {
            $0.id == pendingMove.id && $0.workspace == pendingMove.workspace
        }) {
            select(pendingMove.id, model: model)
            return
        }
        guard let selected, let scope else { return }
        if let summary = model.catalog.snapshot.sessions.first(where: { $0.id == selected }) {
            createdID = nil
            if !reader.opening && reader.page == nil && reader.failure == nil {
                select(selected, model: model)
            } else if reader.ready {
                reader.relocate(to: position(scope, summary), workspace: summary.workspace)
            }
        } else if let job = model.flows.jobs.first(where: { $0.sessionId == selected }) {
            if !reader.opening && reader.page == nil && reader.failure == nil { select(job.sessionId, model: model) }
        } else if !removingWorktrees && createdID != selected &&
                    (!model.catalog.capabilities.contains("agent_flows") || model.flows.ready) {
            select(nil, model: model)
        }
    }

    func newChat(_ model: WorkspaceModel, temporary: Bool = false) {
        guard let scope, let active = model.current, active.id == connectionID,
              !temporary || active.workspace.capabilities.contains("temporary_chats") else { return }
        select(nil, model: model)
        let key = draftKey(scope, temporary: temporary)
        let draft = positions[key] ?? ReadingPosition()
        positions[key] = draft
        reader.open(nil, position: draft, in: active, model: model, temporary: temporary)
        reader.onCreated = { [weak self] summary in
            guard let self, connectionID == active.id else { return }
            nameDraft(key, id: summary.id, workspace: summary.workspace)
        }
    }

    private func draftKey(_ scope: ReadingScope, temporary: Bool) -> PositionKey {
        PositionKey(scope: scope, workspace: scope.launch, session: temporary ? ":temporary" : ":new")
    }

    private func nameDraft(_ key: PositionKey, id: String, workspace: String) {
        positions[key] = nil
        positions[PositionKey(scope: key.scope, workspace: workspace, session: id)] = reader.position
        createdID = id
        selected = id
        selections[key.scope] = id
    }

    func moved(to id: String, workspace: String, model: WorkspaceModel) {
        guard let active = model.current, active.id == connectionID, let scope else { return }
        if reader.composing {
            // worktree.switched names this draft just like the first send. Attach by
            // the confirmed ID before the user can send another first message.
            nameDraft(draftKey(scope, temporary: reader.temporary), id: id, workspace: workspace)
            reader.open(id, position: reader.position, in: active, model: model, temporary: reader.temporary)
        } else if selected == nil { pendingMove = (id, workspace) }
        model.catalog.refresh()
        bind(model)
    }

    private func position(_ scope: ReadingScope, _ summary: SessionSummary) -> ReadingPosition {
        let key = PositionKey(scope: scope, workspace: summary.workspace, session: summary.id)
        let position = positions[key] ?? ReadingPosition()
        positions[key] = position
        return position
    }

    func select(_ id: String?, model: WorkspaceModel) {
        guard let scope, let active = model.current, active.id == connectionID else { return }
        pendingMove = nil
        createdID = nil
        guard let id else {
            selections[scope] = nil
            selected = nil
            reader.stop()
            return
        }
        guard model.catalog.ready else { return }
        let draft: ReadingPosition
        let job = model.flows.jobs.first { $0.sessionId == id }
        if let job, !job.sessionId.isEmpty {
            let key = PositionKey(scope: scope, workspace: scope.launch, session: job.sessionId)
            draft = positions[key] ?? ReadingPosition()
            positions[key] = draft
        } else if let summary = model.catalog.snapshot.sessions.first(where: { $0.id == id }) {
            draft = position(scope, summary)
        } else { return }
        selections[scope] = id
        selected = id
        reader.open(id, position: draft, in: active, model: model)
        reader.flowSession = job != nil
    }
}
