import SwiftUI

struct SaneConstruction: View {
    let reader: SessionReader
    let run: SaneRun
    @State private var historyError: String?
    @State private var retry = 0
    @State private var confirmingStop: Int?
    @State private var reviewShortcut: SaneReviewShortcut?
    @State private var reviewUnavailable = false
    private var version: Int? { reader.sane.past?.index }
    private var archive: Bool { reader.implementationArchive || version != nil }
    private var displayed: SaneRun? { version == nil ? run : reader.sane.past?.run }
    private var inspection: SaneSelection {
        get { reader.sane.inspection }
        nonmutating set { reader.sane.inspection = newValue }
    }

    private var selection: Binding<SaneSelection> {
        Binding(get: { inspection }, set: { inspection = $0 })
    }

    private func review(_ current: SaneRun) -> SaneReviewContext? {
        guard let session = reader.page?.session.id, let step = inspection.stepIndex else { return nil }
        return SaneReviewContext(session: session, implementation: current.value, step: step, archive: archive)
    }

    var body: some View {
        GeometryReader { area in
            if area.size.width < 600 {
                VStack(spacing: 0) {
                    HStack(spacing: 12) {
                        versionSelector
                        if let displayed { compactMenu(displayed) }
                    }.padding(12)
                    historyNotice
                    Divider()
                    content(compact: true)
                }
            } else {
                HSplitView {
                    VStack(spacing: 0) {
                        versionSelector.padding(12).frame(maxWidth: .infinity).background(.primary.opacity(0.04))
                        historyNotice
                        Divider()
                        if let displayed {
                            menu(displayed)
                            if let context = review(displayed), context.built["whole"]?.bool("complete") == true, !context.files.isEmpty {
                                Divider()
                                SaneChanges(reader: reader, context: context, inspection: selection, compact: false)
                                    .id([context.positionKey, context.built.string("repository_tree")])
                                    .frame(maxHeight: area.size.height * 0.4)
                            }
                        } else { Spacer() }
                    }.frame(minWidth: 200, idealWidth: 248, maxWidth: 340)
                    content(compact: false).frame(minWidth: 340)
                }
            }
        }
        .task(id: "\(reader.generation):\(reader.page?.session.id ?? ""):\(run.version):\(version ?? -1):\(retry)") { await loadVersion() }
        .onChange(of: run.version) { _, total in
            if let version, version >= total - 1 { switchVersion(nil) }
        }
        .onChange(of: inspection) { _, _ in reviewUnavailable = false }
        .confirmationDialog("Interrupt construction?", isPresented: Binding(
            get: { confirmingStop != nil }, set: { if !$0 { confirmingStop = nil } }), presenting: confirmingStop) { step in
            Button("Keep running", role: .cancel) {}
            Button("Interrupt construction", role: .destructive) {
                guard !archive, run.running, run.work == step, inspection == .step(step) else { return }
                reader.cancelExecution()
            }
        } message: { _ in Text("Changes already made in the isolated checkout will be kept. Continue to resume the step.") }
    }

    @ViewBuilder private var historyNotice: some View {
        if reviewUnavailable {
            Text("Review is available only on the first built, unvalidated step of the current version.")
                .foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true).padding(12)
        }
        if let error = historyError {
            VStack(alignment: .leading, spacing: 8) {
                Text(verbatim: error).foregroundStyle(Color.slop).textSelection(.enabled)
                Button("Retry loading versions") { retry += 1 }
            }.padding(12)
        }
    }

    @ViewBuilder private func content(compact: Bool) -> some View {
        if let displayed {
            detail(displayed, compact: compact)
        } else if historyError == nil {
            ProgressView("Loading implementation…").frame(maxWidth: .infinity, maxHeight: .infinity)
        } else {
            Text("This version is unavailable.").frame(maxWidth: .infinity, maxHeight: .infinity)
        }
    }

    private var versionSelector: some View {
        let index = version ?? run.version - 1
        let ready = reader.sane.revisions.count == run.version - 1
        return HStack(spacing: 8) {
            Button("Previous version", systemImage: "chevron.left") { switchVersion(index - 1) }
                .disabled(index <= 0 || !ready).help("Previous version")
            Text("Version \(index + 1)").bold().monospacedDigit().fixedSize()
                .accessibilityLabel("Version \(index + 1) of \(run.version)")
            Button("Next version", systemImage: "chevron.right") { switchVersion(index + 1 < run.version - 1 ? index + 1 : nil) }
                .disabled(index >= run.version - 1 || !ready).help("Next version")
        }.labelStyle(.iconOnly)
            .onKeyPress(keys: [.leftArrow, .rightArrow]) { key in
                let target = index + (key.key == .leftArrow ? -1 : 1)
                guard key.modifiers.isDisjoint(with: [.command, .control, .option, .shift]), ready,
                      (0..<run.version).contains(target) else { return .ignored }
                switchVersion(target == run.version - 1 ? nil : target)
                return .handled
            }
    }

    private func switchVersion(_ index: Int?) {
        reader.sane.switchVersion(index)
        historyError = nil
        reviewUnavailable = false
    }

    private func loadVersion() async {
        guard run.version > 1, let session = reader.page?.session.id, let peer = reader.controlPeer else { return }
        let epoch = reader.generation, total = run.version, selected = reader.sane.past?.revision
        func current() -> Bool {
            !Task.isCancelled && epoch == reader.generation && session == reader.page?.session.id && reader.sane.past?.revision == selected &&
                total == reader.live.implementation?["version_count"]?.integer
        }
        historyError = nil
        do {
            if reader.sane.revisions.count != total - 1 {
                let result = try await peer.control("implementation.history", ["sessionId": .string(session), "all": .boolean(true)])
                guard current() else { return }
                let ids = result["implementations"]?.items.compactMap { $0["revision"]?.integer } ?? []
                guard result.string("type") == "implementation.history", result.string("sessionId") == session,
                      ids.count == total - 1, ids.allSatisfy({ $0 >= 0 }), Set(ids).count == ids.count else { throw ConnectionIssue.invalidFrame }
                reader.sane.revisions = ids
            }
            guard let revision = selected, reader.sane.past?.run == nil else { return }
            let result = try await peer.control("implementation.version", ["sessionId": .string(session), "revision": .integer(Int64(revision))])
            guard current() else { return }
            guard result.string("type") == "implementation.version", result.string("sessionId") == session,
                  let value = result["implementation"], value["revision"]?.integer == revision, value.string("status") == "archived" else {
                throw ConnectionIssue.invalidFrame
            }
            reader.sane.past?.run = SaneRun(value: value)
        } catch { if current() { historyError = error.localizedDescription } }
    }

    private func compactMenu(_ current: SaneRun) -> some View {
        Menu {
            Button("Implementation plan") { inspection = .plan }
            ForEach(current.definitions.indices, id: \.self) { i in
                Button("\(i + 1). \(current.definitions[i].string("title"))") { inspection = .step(i) }
            }
            if current.built { Button("Conclusion") { inspection = .conclusion } }
        } label: {
            Label("Steps", systemImage: "list.bullet")
        }.help("Choose an implementation step, plan or conclusion")
    }

    private func menu(_ current: SaneRun) -> some View {
        let context = review(current)
        return ScrollViewReader { proxy in
            List(selection: Binding<SaneSelection?>(get: { inspection }, set: { if let value = $0 { inspection = value } })) {
                menuTitle("Implementation plan").tag(SaneSelection.plan).id(SaneSelection.plan)
                ForEach(current.definitions.indices, id: \.self) { i in
                    if current.steps.indices.contains(i) {
                        stepRow(current, i).tag(SaneSelection.step(i)).id(SaneSelection.step(i))
                        if let context, context.step == i, context.built["whole"]?.bool("complete") == true {
                            substeps(context)
                        }
                    }
                }
                if current.built { menuTitle("Conclusion").tag(SaneSelection.conclusion).id(SaneSelection.conclusion) }
            }.listStyle(.plain).scrollContentBackground(.hidden).accessibilityLabel("Implementation steps")
            .onChange(of: inspection, initial: true) { _, selected in proxy.scrollTo(selected) }
            .onKeyPress(keys: [.tab, "/", .leftArrow, .rightArrow]) { key in
                guard let shortcut = SaneReviewShortcut(key.key, modifiers: key.modifiers, context: context, inspection: inspection) else {
                    return .ignored
                }
                if shortcut.action == .unavailable {
                    reviewUnavailable = true
                    return key.key == .tab ? .ignored : .handled
                }
                reviewUnavailable = false
                reviewShortcut = shortcut
                return .handled
            }
            .onKeyPress(.return) {
                guard !archive, case .step(let i) = inspection, current.work == i else { return .ignored }
                if current.running, reader.turn.cancelling == nil { confirmingStop = i }
                else if current.interrupted, current.value.string("proposed_rework").isEmpty, reader.canSwitchImplementation {
                    reader.performSane(.resume)
                } else { return .ignored }
                return .handled
            }
        }
    }

    private func menuTitle(_ title: String) -> some View {
        Text(verbatim: title).font(.custom("DM Sans", size: 15).bold())
            .padding(.vertical, 8).frame(maxWidth: .infinity, alignment: .leading)
    }

    @ViewBuilder private func substeps(_ context: SaneReviewContext) -> some View {
        let changed = Set(context.files.map(\.substep))
        ForEach(context.titles.indices, id: \.self) { i in
            if context.parts.indices.contains(i), changed.contains(i), !context.parts[i].bool("unnecessary") {
                let part = context.parts[i], tag = SaneSelection.substep(context.step, i)
                VStack(alignment: .leading, spacing: 4) {
                    Text(verbatim: context.titles[i].string("title")).fixedSize(horizontal: false, vertical: true)
                        .foregroundStyle(part.bool("reviewed") ? Color.sane : .primary)
                    let stats = statistics(part)
                    if !stats.isEmpty { Text(stats).font(.caption).foregroundStyle(.secondary) }
                }.padding(.leading, 16).padding(.vertical, 4).tag(tag).id(tag)
                    .accessibilityValue(part.bool("reviewed") ? "Reviewed" : "Not reviewed")
            }
        }
        if context.canValidate {
            let tag = SaneSelection.validation(context.step)
            Text("Human validation").bold().padding(.leading, 16).padding(.vertical, 8).tag(tag).id(tag)
        }
    }

    private func stepRow(_ current: SaneRun, _ i: Int) -> some View {
        let step = current.steps[i], whole = step["whole"]
        let active = !archive && current.work == i && current.running
        let color: Color = whole?.bool("reviewed") == true ? .sane : whole?.bool("complete") == true || active ? .primary : .secondary
        return VStack(alignment: .leading, spacing: 4) {
            Text("\(i + 1). \(current.definitions[i].string("title"))").foregroundStyle(color)
                .font(.custom("DM Sans", size: 14).weight(.medium)).fixedSize(horizontal: false, vertical: true)
            if active {
                HStack {
                    ProgressView().controlSize(.small)
                    if step.bool("preparing") { Text("Preparing") }
                    else if step["validation"]?.bool("started") == true { Text("Validating") }
                    else {
                        let parts = current.definitions[i]["substeps"]?.items ?? []
                        Text("\(SaneRun.progress(step))/\(parts.count)").fixedSize()
                        if let index = current.value["work_substep"]?.integer, parts.indices.contains(index) {
                            Text(parts[index].string("title")).lineLimit(1)
                        }
                    }
                }.font(.caption)
            } else if !archive, current.work == i, current.interrupted {
                Text("Interrupted").font(.caption).foregroundStyle(Color.slop)
            } else if let whole, whole.bool("complete") {
                let stats = statistics(whole)
                if !stats.isEmpty { Text(stats).font(.caption).foregroundStyle(.secondary) }
            }
        }.padding(.vertical, 8).frame(maxWidth: .infinity, alignment: .leading)
            .accessibilityValue(whole?.bool("reviewed") == true ? "Validated" : whole?.bool("complete") == true ? "Built" : "")
    }

    private func statistics(_ item: WireValue) -> String {
        var fields: [String] = []
        if let ms = item["duration_ms"]?.integer, ms >= 0 {
            let seconds = ms / 1_000
            fields.append(seconds < 60 ? "\(seconds)s" : "\(seconds / 60)m \(seconds % 60)s")
        }
        if let stats = item["model_statistics"], let tokens = stats["output_tokens"]?.integer,
           let duration = stats["duration_ms"]?.integer, duration > 0 {
            fields.append(String(format: "%.1f tok/s", Double(tokens) * 1000 / Double(duration)))
        }
        return fields.joined(separator: " · ")
    }

    private func detail(_ current: SaneRun, compact: Bool) -> some View {
        let target = compact ? review(current).flatMap { reader.reviewState.file(inspection, in: $0) } : nil
        return ScrollViewReader { proxy in
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    if version != nil { Label("Read-only version", systemImage: "lock").foregroundStyle(.secondary) }
                    switch inspection {
                    case .plan:
                        heading("Implementation plan")
                        SaneDocument(text: current.value.string("accepted_plan_markdown"))
                    case .step, .substep, .validation:
                        if let context = review(current) {
                            let i = context.step
                            heading("\(i + 1). \(current.definitions[i].string("title"))")
                            if context.built["whole"]?.bool("complete") == true || context.eligible {
                                SaneReview(reader: reader, context: context, inspection: selection, compact: compact,
                                           shortcut: reviewShortcut) { stepContent(current, i) }
                            } else { stepContent(current, i) }
                        } else { Text("Step unavailable.") }
                    case .conclusion:
                        heading("Conclusion")
                        SaneDocument(text: current.value.string("conclusion"))
                        if !archive && current.finished {
                            Button("Finish implementation") { reader.selectDiscussion() }
                                .buttonStyle(.borderedProminent).tint(Color.sane).controlSize(.large).keyboardShortcut(.defaultAction)
                                .disabled(!reader.canSwitchImplementation).frame(maxWidth: .infinity)
                        }
                    }
                }.frame(maxWidth: .infinity, alignment: .leading).padding(compact ? 16 : 24).id("inspection")
            }
            .onChange(of: inspection) { _, _ in
                if target == nil { proxy.scrollTo("inspection", anchor: .top) }
            }
            .onChange(of: target, initial: true) { _, file in
                if let file { proxy.scrollTo(file, anchor: .top) }
            }
        }.frame(maxWidth: .infinity, maxHeight: .infinity)
            .id("\(version ?? -1):\(current.version):\(inspection.stepIndex ?? -1)")
    }

    private func heading(_ title: String) -> some View {
        Text(verbatim: title).heroTitle()
    }

    @ViewBuilder private func stepContent(_ current: SaneRun, _ i: Int) -> some View {
        let step = current.steps[i], definition = current.definitions[i]
        let parts = step["substeps"]?.items ?? [], titles = definition["substeps"]?.items ?? []
        let active = !archive && current.work == i
        let working = active && current.running
        let validating = step["validation"]?.bool("started") == true
        let explanation = step["whole"]?.string("explanation") ?? ""
        let request = step.string("correction_request")
        SaneDocument(text: !request.isEmpty ? request : !explanation.isEmpty ? explanation : definition.string("objective"))
        if working && step.bool("preparing") { ProgressView("Preparing").controlSize(.small) }
        else if working && validating { ProgressView("Validating").controlSize(.small) }
        let count = SaneRun.progress(step)
        HStack(spacing: 12) {
            Text("\(count)/\(titles.count)").monospacedDigit()
            ProgressView(value: Double(count), total: Double(max(1, titles.count)))
        }.foregroundStyle(.secondary).accessibilityElement(children: .ignore)
            .accessibilityLabel("Substeps completed").accessibilityValue("\(count) of \(titles.count)")
        if active, !current.value.string("error").isEmpty {
            Text(verbatim: current.value.string("error")).foregroundStyle(Color.slop).textSelection(.enabled)
        }
        if working {
            Button("Cancel", systemImage: "stop.fill") { confirmingStop = i }.disabled(reader.turn.cancelling != nil)
        } else if active, current.interrupted, current.value.string("proposed_rework").isEmpty {
            Button("Continue", systemImage: "play.fill") { reader.performSane(.resume) }
                .buttonStyle(.borderedProminent).tint(Color.sane).disabled(!reader.canSwitchImplementation)
        }
        ForEach(titles.indices, id: \.self) { part in
            let state = parts.indices.contains(part) ? parts[part] : WireValue.null
            Divider()
            VStack(alignment: .leading, spacing: 8) {
                Text("\(part + 1). \(titles[part].string("title"))").font(.custom("DM Sans", size: 16).bold())
                    .strikethrough(state.bool("unnecessary")).accessibilityAddTraits(.isHeader)
                SaneActivity(item: state, activeSince: working && !validating && current.value["work_substep"]?.integer == part ? reader.sane.activeSince : nil)
                if state.bool("unnecessary") { Text("Previous changes make this substep unnecessary.").foregroundStyle(.secondary) }
                else {
                    if !state.string("explanation").isEmpty { SaneDocument(text: state.string("explanation")) }
                    if titles.count > 1, step["whole"]?.bool("complete") == true, state["diffs"]?.items.isEmpty == false {
                        Button("Inspect changes", systemImage: "doc.text.magnifyingglass") { inspection = .substep(i, part) }
                            .accessibilityLabel("Inspect changes for substep \(part + 1)")
                    }
                }
            }
        }
        if validating, let item = step["validation"], item["activity"]?.items.isEmpty == false {
            Text("Technical validation").bold().foregroundStyle(.secondary)
            SaneActivity(item: item, activeSince: working ? reader.sane.activeSince : nil)
        }
    }
}
