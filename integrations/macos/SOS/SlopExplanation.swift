import SwiftUI

extension HistoryRecord {
    var explainableTurn: String? {
        guard role == "assistant", let turn = metadata?["explain_changes"]?.text, !turn.isEmpty else { return nil }
        return turn
    }
}

struct SlopTurn: Hashable {
    let session, id: String
}

enum SlopResult {
    case loading, ready([MessageBlock]), failed(String)
}

struct SlopExplanation: View {
    let reader: SessionReader
    let record: HistoryRecord
    @State private var expanded = false
    @State private var hovering = false
    @FocusState private var focused: Bool

    var body: some View {
        if let id = record.explainableTurn, let session = reader.page?.session.id {
            let turn = SlopTurn(session: session, id: id)
            let result = reader.walkthroughs.explanations[turn]
            let loading = if case .loading = result { true } else { false }
            let ready = if case .ready = result { true } else { false }
            HStack(spacing: 12) {
                Button {
                    if ready || loading { expanded.toggle() }
                    else { reader.walkthroughs.explain(turn, in: reader) }
                } label: {
                    HStack(spacing: 8) {
                        if ready || loading { Image(systemName: expanded ? "chevron.down" : "chevron.right").accessibilityHidden(true) }
                        Text("Explain changes").underline()
                        if loading { ProgressView().controlSize(.mini) }
                    }.frame(minHeight: 28).contentShape(Rectangle())
                }
                .buttonStyle(.plain).focused($focused).onHover { hovering = $0 }
                .layoutPriority(1)
                .foregroundStyle(hovering || focused ? Color.primary : Color.secondary)
                .accessibilityLabel("Explain changes")
                .accessibilityValue(loading ? "Loading" : ready ? expanded ? "Expanded" : "Collapsed" : "")
                .help(ready || loading ? (expanded ? "Collapse explanation" : "Expand explanation") : "Explain this turn’s saved changes")
                .disabled(!ready && !loading && (reader.walkthroughs.busy || !reader.canChangeHistory))
                if let model = record.metadata?["model"]?.text {
                    Spacer()
                    Text(verbatim: model).foregroundStyle(.secondary).lineLimit(1).truncationMode(.middle).help(model)
                }
            }.font(.callout)
            if case .failed(let reason) = result { Text(verbatim: reason).foregroundStyle(Color.slop).textSelection(.enabled) }
            if expanded, case .ready(let blocks) = result {
                SaneBlocks(blocks: blocks).padding(.leading, 16)
            } else if expanded && loading {
                Text("Preparing explanation…").foregroundStyle(.secondary).padding(.leading, 16)
            }
        }
    }
}
