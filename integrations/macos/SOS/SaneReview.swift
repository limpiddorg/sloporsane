import SwiftUI

struct SaneReviewShortcut: Equatable {
    enum Action: Equatable { case toggle, command, choice(Bool), move(Int), unavailable }
    let action: Action
    // Consecutive presses of the same arrow are distinct requests.
    private let id = UUID()

    init?(_ key: KeyEquivalent, modifiers: EventModifiers, context: SaneReviewContext?, inspection: SaneSelection) {
        guard modifiers.isDisjoint(with: [.command, .control, .option]), key == "/" || !modifiers.contains(.shift) else { return nil }
        switch key {
        case .tab, "/":
            if let context, context.eligible, !context.preparing { action = key == .tab ? .toggle : .command }
            else { action = .unavailable }
        case .leftArrow, .rightArrow:
            guard let context else { return nil }
            if context.eligible && context.proposed { action = .choice(key == .leftArrow) }
            else if case .substep = inspection { action = .move(key == .leftArrow ? -1 : 1) }
            else { return nil }
        default: return nil
        }
    }
}

struct SaneChanges: View {
    let reader: SessionReader
    let context: SaneReviewContext
    @Binding var inspection: SaneSelection
    let compact: Bool
    @State private var expanded = false
    // Keep choices and completed reads when the compact disclosure removes its content.
    @State private var browsing = SnapshotTree.Browsing()

    var body: some View {
        let title = Text("Changes").font(.custom("DM Sans", size: 15).bold()).accessibilityAddTraits(.isHeader)
        if compact {
            DisclosureGroup(isExpanded: $expanded) { if expanded { tree } } label: { title }
        } else {
            VStack(alignment: .leading, spacing: 8) { title; tree }.padding(12)
        }
    }

    private var tree: some View {
        let selected = reader.reviewState.file(inspection, in: context)
        return SnapshotChanges(reader: reader, session: context.session, step: context.step, tree: context.built.string("repository_tree"),
                               projection: SnapshotTree(files: context.files, root: context.built.string("repository_root"), selected: selected),
                               selected: selected, browsing: $browsing) { file in
            reader.reviewState.inspect(file, in: context)
            inspection = .substep(context.step, file.substep)
            if compact { expanded = false }
        }
    }
}

struct SaneReview<Overview: View>: View {
    let reader: SessionReader
    let context: SaneReviewContext
    @Binding var inspection: SaneSelection
    let compact: Bool
    let shortcut: SaneReviewShortcut?
    @ViewBuilder var overview: () -> Overview
    @State private var discussing = false
    @State private var reviewFocusRequest = 0
    @State private var confirming: Int?
    @FocusState private var accepting: Bool?
    private var state: SaneReviewState { reader.reviewState }
    private var files: [SnapshotChange] { context.files }
    private var current: SnapshotChange? { state.file(inspection, in: context) }
    private var hunk: Int { current.map { state.hunk($0, in: context) } ?? 0 }
    private var chatLocked: Bool {
        state.busy || reader.sane.busy || !reader.ready || reader.request?.switchesImplementation == true
    }
    private var locked: Bool { chatLocked || reader.decision != nil }
    private var recap: Bool { inspection == .validation(context.step) && context.canValidate }
    private var reworking: Bool { context.eligible && state.pending?.type == "implementation.rework" }

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            if context.eligible, let error = state.error {
                Text(verbatim: error).foregroundStyle(Color.slop).textSelection(.enabled)
                Button("Reload implementation") { reader.performSane(.state) }.disabled(locked)
            }
            if (context.eligible && context.preparing) || reworking {
                ProgressView("Preparing corrections…").controlSize(.small)
            } else {
                controls
            }
            if context.eligible {
                if context.proposed && !reworking {
                    SaneReviewProposal(reader: reader, context: context, locked: locked || state.responding(context), accepting: $accepting)
                }
                if discussing && !context.preparing && !reworking {
                    GroupBox(context.planning ? "Discuss revised plan" : "Read-only review") {
                        SaneReviewChat(reader: reader, context: context, file: current, hunk: hunk, chatLocked: chatLocked,
                                       navigate: move, focusRequest: reviewFocusRequest, focusProposal: { accepting = $0 })
                            .padding(8)
                    }
                }
            } else if context.hasSavedReview {
                SaneSavedReview(reader: reader, context: context)
            } else if context.archive && !context.branch.isEmpty {
                Text("This version has no saved review boundary.").foregroundStyle(.secondary)
            }
            if compact, !files.isEmpty, context.built["whole"]?.bool("complete") == true {
                SaneChanges(reader: reader, context: context, inspection: $inspection, compact: true)
                    .id([context.positionKey, context.built.string("repository_tree")])
            }
            if recap {
                validation
            } else if let file = current {
                diff(file)
            } else {
                overview()
                if files.isEmpty && !context.preparing {
                    Text("No saved substep diffs for this step.").foregroundStyle(.secondary)
                }
            }
        }
        .onChange(of: context.planning, initial: true) { _, open in if open { discussing = true } }
        .onChange(of: shortcut) { _, request in
            guard let request, !reworking else { return }
            switch request.action {
            case .toggle: toggleReview()
            case .command:
                state.drafts[context.draftKey, default: ""] += "/"
                discussing = true
                reviewFocusRequest += 1
            case .choice(let accept):
                if !locked && !state.responding(context) && (accept || !context.preparing) { accepting = accept }
            case .move(let direction): move(direction)
            case .unavailable: break
            }
        }
    }

    private func toggleReview() {
        reviewFocusRequest = 0
        discussing.toggle()
        if discussing && context.proposed && !locked && !state.responding(context) { accepting = true }
    }

    private var controls: some View {
        ViewThatFits(in: .horizontal) {
            HStack(spacing: 8) { actions }.fixedSize()
            HStack(spacing: 8) { actions }.labelStyle(.titleOnly).fixedSize()
            VStack(alignment: .leading, spacing: 8) { actions }
        }
    }

    @ViewBuilder private var actions: some View {
        if inspection != .step(context.step) {
            Button("Step overview", systemImage: "list.bullet") { inspection = .step(context.step) }
        } else if let first = files.first {
            Button("Inspect changes", systemImage: "doc.text.magnifyingglass") { inspection = .substep(context.step, first.substep) }
        }
        if context.eligible {
            Button(discussing ? "Close review" : "Discuss changes", systemImage: "bubble.left.and.bubble.right", action: toggleReview)
                .accessibilityValue(discussing ? "Expanded" : "Collapsed").help("Discuss this selection in a read-only review")
            if context.canValidate && !recap {
                Button("Human validation", systemImage: "checklist") { inspection = .validation(context.step) }
                    .help("Review the substep recap before validating and importing this step")
            }
        }
    }

    @ViewBuilder private func diff(_ file: SnapshotChange) -> some View {
        if context.titles.indices.contains(file.substep) {
            Text("\(file.substep + 1). \(context.titles[file.substep].string("title"))")
                .font(.custom("DM Sans", size: 16).bold()).accessibilityAddTraits(.isHeader)
        }
        // Reserve room while the patch loads so scrolling to its controls isn't clamped to the step heading.
        VStack(alignment: .leading, spacing: compact ? 12 : 16) { fileDetail(file) }
            .frame(minHeight: compact ? 340 : nil, alignment: .topLeading).id(file)
    }

    @ViewBuilder private func fileDetail(_ file: SnapshotChange) -> some View {
        @Bindable var state = reader.reviewState
        Menu {
            ForEach(files, id: \.self) { change in
                Button { select(change) } label: {
                    let name = "\(change.substep + 1). \(change.path)"
                    if file == change { Label(name, systemImage: "checkmark") } else { Text(verbatim: name) }
                }
            }
        } label: {
            Text(verbatim: file.path).lineLimit(1).truncationMode(.middle).frame(maxWidth: .infinity, alignment: .leading)
        }.help(file.path).accessibilityLabel("Changed file").accessibilityValue(file.path)
        ViewThatFits(in: .horizontal) {
            HStack(spacing: 12) { navigation(file); Spacer(); indicator(file.substep) }
            VStack(alignment: .leading, spacing: 8) { navigation(file); indicator(file.substep) }
        }
        if let selection = SnapshotSelection(session: context.session, implementation: context.run.value,
                                             step: context.step, substep: file.substep, path: file.path) {
            SnapshotDetail(reader: reader, selection: selection, hunk: Binding(get: { hunk }, set: { select(file, at: $0) }),
                           explain: $state.explain).id(selection)
        } else { Text("Saved diff selection unavailable.").foregroundStyle(.secondary) }
    }

    private func navigation(_ file: SnapshotChange) -> some View {
        HStack(spacing: 8) {
            Button("Previous change", systemImage: "chevron.left") { move(-1) }
                .disabled(file == files.first && hunk == 0).help("Previous change")
            if file.hunks > 0 {
                Text("\(hunk + 1) / \(file.hunks)").monospacedDigit().accessibilityLabel("Hunk \(hunk + 1) of \(file.hunks)")
            } else { Text("File change") }
            Button("Next change", systemImage: "chevron.right") { move(1) }
                .disabled(file == files.last && hunk + 1 >= file.hunks).help("Next change")
        }.labelStyle(.iconOnly).fixedSize()
    }

    private func select(_ file: SnapshotChange, at index: Int? = nil) {
        state.inspect(file, in: context, at: index)
        inspection = .substep(context.step, file.substep)
    }

    private func move(_ direction: Int) {
        guard let current, let index = files.firstIndex(of: current) else { return }
        let target = hunk + direction
        if (0..<max(current.hunks, 1)).contains(target) { select(current, at: target) }
        else if files.indices.contains(index + direction) {
            let file = files[index + direction]
            select(file, at: direction > 0 ? 0 : max(0, file.hunks - 1))
        }
    }

    @ViewBuilder private func indicator(_ part: Int) -> some View {
        if context.canValidate, context.parts.indices.contains(part), !context.parts[part].bool("unnecessary") {
            Toggle("Reviewed", isOn: Binding(get: { context.parts[part].bool("reviewed") }, set: { _ in
                state.perform(.mark(part), context: context, reader: reader)
            })).toggleStyle(.checkbox).fixedSize().disabled(locked)
                .accessibilityLabel("Substep \(part + 1) reviewed").help("Mark this substep as reviewed without importing changes")
        }
    }

    @ViewBuilder private var validation: some View {
        Text("Human validation").font(.custom("DM Sans", size: 17).bold()).accessibilityAddTraits(.isHeader)
        ForEach(context.parts.indices, id: \.self) { i in
            let part = context.parts[i]
            let title = context.titles.indices.contains(i) ? context.titles[i].string("title") : "Substep"
            Divider()
            VStack(alignment: .leading, spacing: 8) {
                Text(verbatim: "\(i + 1). \(title)").font(.custom("DM Sans", size: 16).bold())
                    .strikethrough(part.bool("unnecessary")).accessibilityAddTraits(.isHeader)
                    .foregroundStyle(part.bool("reviewed") ? Color.sane : .primary)
                if part.bool("unnecessary") { Text("Previous changes make this substep unnecessary.").foregroundStyle(.secondary) }
                else {
                    if !part.string("explanation").isEmpty { SaneDocument(text: part.string("explanation")) }
                    if files.contains(where: { $0.substep == i }) {
                        HStack(spacing: 12) {
                            Button("Inspect") { inspection = .substep(context.step, i) }.accessibilityLabel("Inspect substep \(i + 1)")
                            indicator(i)
                        }
                    }
                }
            }
        }
        Divider()
        let responding = state.responding(context)
        if responding { Text("Wait for the review response before validating this step.").foregroundStyle(.secondary) }
        Button(state.importing(context) ? "Validating…" : "Validate step…") { confirming = context.revision }
            .buttonStyle(.borderedProminent).tint(Color.sane).controlSize(.large).frame(maxWidth: .infinity)
            .disabled(locked || responding || !context.canImport)
            .alert("Validate and import step \(context.step + 1)?", isPresented: Binding(
                get: { confirming != nil }, set: { if !$0 { confirming = nil } }), presenting: confirming) { revision in
                Button("Cancel", role: .cancel) {}
                Button("Validate and import") {
                    guard revision == context.revision, !locked, !state.responding(context) else { return }
                    state.perform(.validate, context: context, reader: reader)
                }
            } message: { _ in
                Text("This imports the saved changes into your workspace and accepts all remaining unchecked substeps. Final validation cannot be undone.")
            }
    }
}

private struct SnapshotDetail: View {
    let reader: SessionReader
    let selection: SnapshotSelection
    @Binding var hunk: Int
    @Binding var explain: Bool
    @State private var file: SnapshotFile?
    @State private var issue: String?
    @State private var retry = 0

    var body: some View {
        Group {
            if let file { SnapshotDiff(file: file, hunk: $hunk, explain: $explain, showsPath: false) }
            else if let issue {
                Text(verbatim: issue).foregroundStyle(Color.slop).textSelection(.enabled)
                Button("Retry saved diff") { retry += 1 }
            } else { ProgressView("Loading saved diff…") }
        }.task(id: retry) {
            let state = reader.reviewState
            issue = nil
            do {
                if let saved = state.cache[selection] { file = saved; return }
                guard let peer = reader.controlPeer, selection.session == reader.page?.session.id else { throw ConnectionIssue.disconnected }
                let saved = try await selection.read { try await peer.control("implementation.diff", $0) }
                guard !Task.isCancelled, reader.reviewState === state else { return }
                state.cache.insert(saved, for: selection)
                file = saved
            } catch { if !Task.isCancelled { issue = error.localizedDescription } }
        }
    }
}
