import SwiftUI

extension WireValue {
    var saneMessageText: String {
        self["content"]?.items.filter { $0.string("type") == "text" }.compactMap { $0["text"]?.text }.joined(separator: "\n") ?? ""
    }
}

struct SaneDocument: View {
    let text: String
    @State private var blocks: [MessageBlock] = []

    var body: some View {
        SaneBlocks(blocks: blocks)
            .task(id: text) {
                let content = await Task.detached { [text] in MessageBlock.parse(text) }.value
                if !Task.isCancelled { blocks = content }
            }
    }
}

struct SaneBlocks: View {
    let blocks: [MessageBlock]

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            ForEach(blocks.indices, id: \.self) { i in
                switch blocks[i] {
                case let .prose(value, heading):
                    Text(value).font(.custom("DM Sans", size: heading > 0 ? 17 : 15))
                        .fontWeight(heading > 0 ? .bold : .regular).lineSpacing(4)
                        .accessibilityAddTraits(heading > 0 ? .isHeader : [])
                case let .code(value, language):
                    CodeBlock(text: value, language: language)
                case let .table(table):
                    MessageTableView(table: table)
                }
            }
        }.frame(maxWidth: .infinity, alignment: .leading)
            .fixedSize(horizontal: false, vertical: true).textSelection(.enabled)
    }
}

struct ObjectiveDrawer: View {
    let reader: SessionReader
    let record: HistoryRecord
    @State private var expanded = false
    @State private var hovering = false
    @State private var browsing: String?
    @State private var settings = false
    @AppStorage("implementation.reviewFirst") private var reviewFirst = false
    @AppStorage("implementation.pace") private var pace = SanePace.everything

    var body: some View {
        if record.role == "assistant", let plan = SaneObjective(info: reader.turn.info, message: record.id, browsing: browsing) {
            let branch = SaneObjective.branch(for: plan.id, in: reader.turn.info)
            let idle = reader.canSwitchImplementation && (!reader.discussionLocked || branch != nil)
            VStack(alignment: .leading, spacing: 8) {
                HStack(spacing: 8) {
                    Button { expanded.toggle() } label: {
                        Label(plan.title, systemImage: expanded ? "chevron.down" : "chevron.right").bold().foregroundStyle(Color.sane)
                            .font(.custom("DM Sans", size: 15)).multilineTextAlignment(.leading)
                            .fixedSize(horizontal: false, vertical: true)
                            .frame(maxWidth: .infinity, minHeight: 32, alignment: .leading)
                            .contentShape(Rectangle())
                    }.buttonStyle(.plain).onHover { hovering = $0 }
                        .background(hovering ? Color.sane.opacity(0.08) : .clear, in: RoundedRectangle(cornerRadius: 8))
                        .accessibilityValue(expanded ? "Expanded" : "Collapsed")
                    if !reader.showImplementation, branch != nil {
                        Button("Implementation", systemImage: "arrow.right.circle") { reader.openObjective(plan.id, defaults: SaneDefaults()) }
                            .fixedSize().disabled(!idle).help("Open implementation for version \(plan.index + 1)")
                    }
                }
                if expanded {
                    let version = plan.versions[plan.index]
                    VStack(alignment: .leading, spacing: 16) {
                        if plan.versions.count > 1 { versions(plan) }
                        SaneDocument(text: version.saneMessageText).id("content:" + plan.id)
                        if let stack = version["objective_stack"]?.text, !stack.isEmpty {
                            Text("Stack").font(.custom("DM Sans", size: 17).bold()).accessibilityAddTraits(.isHeader)
                            SaneDocument(text: stack).id("stack:" + plan.id)
                        }
                        if !reader.showImplementation, branch == nil {
                            Divider()
                            HStack(spacing: 8) {
                                Button("Implement", systemImage: "play.fill") { reader.openObjective(plan.id, defaults: SaneDefaults()) }
                                    .buttonStyle(.borderedProminent).tint(Color.sane)
                                    .disabled(!idle || !reader.turn.info.string("active_implementation_id").isEmpty)
                                    .help("Start from objective version \(plan.index + 1)")
                                Button("Implementation settings", systemImage: "gearshape") { settings = true }
                                    .labelStyle(.iconOnly).help("Implementation settings")
                            }.controlSize(.large).frame(maxWidth: .infinity)
                            Text(SaneChoices.explanation(reviewFirst: reviewFirst, pace: pace))
                                .font(.callout).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
                                .multilineTextAlignment(.center).frame(maxWidth: .infinity)
                        }
                    }.padding(16).frame(maxWidth: .infinity, alignment: .leading).background(Color.sane.opacity(0.06))
                        .overlay(alignment: .leading) { Rectangle().fill(Color.sane).frame(width: 3) }
                }
            }.sheet(isPresented: $settings) { SaneChoices() }
        }
    }

    private func versions(_ plan: SaneObjective) -> some View {
        HStack(spacing: 12) {
            Button("Previous objective version", systemImage: "chevron.left") { browsing = plan.versions[plan.index - 1].string("id") }
                .disabled(plan.index == 0).help("Previous objective version")
            Text("Version \(plan.index + 1) of \(plan.versions.count)").monospacedDigit()
            Button("Next objective version", systemImage: "chevron.right") { browsing = plan.versions[plan.index + 1].string("id") }
                .disabled(plan.index + 1 == plan.versions.count).help("Next objective version")
        }.labelStyle(.iconOnly).frame(maxWidth: .infinity)
    }
}

private struct SaneChoices: View {
    @Environment(\.dismiss) private var dismiss
    @State private var draft = SaneDefaults()

    private static func planning(_ review: Bool) -> String {
        review ? "Review and adjust the plan before starting." : "Start construction automatically when the plan is ready."
    }

    private static func steps(_ pace: SanePace) -> String {
        pace == .everything ? "Build all steps in sequence. You still validate each step before import."
            : "Wait for your validation to import each step before building the next."
    }

    static func explanation(reviewFirst: Bool, pace: SanePace) -> String {
        "\(planning(reviewFirst)) \(steps(pace))"
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 24) {
            PanelTitle("Implementation settings")
            VStack(alignment: .leading, spacing: 8) {
                Text("Implementation plan").font(.headline)
                Picker("Implementation plan", selection: $draft.reviewFirst) {
                    Text("Review plan first").tag(true)
                    Text("Auto plan").tag(false)
                }.pickerStyle(.segmented).labelsHidden()
                Text(Self.planning(draft.reviewFirst)).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
            }
            VStack(alignment: .leading, spacing: 8) {
                Text("Implementation pace").font(.headline)
                Picker("Implementation pace", selection: $draft.pace) {
                    ForEach(SanePace.allCases, id: \.self) { pace in Text(pace.label).tag(pace) }
                }.pickerStyle(.segmented).labelsHidden()
                Text(Self.steps(draft.pace)).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
            }
            HStack(spacing: 8) {
                Spacer()
                Button("Cancel", role: .cancel) { dismiss() }.keyboardShortcut(.cancelAction)
                Button("Save") { draft.save(); dismiss() }.keyboardShortcut(.defaultAction).buttonStyle(.borderedProminent).tint(Color.sane)
            }
        }.padding(24).frame(width: 440)
    }
}
