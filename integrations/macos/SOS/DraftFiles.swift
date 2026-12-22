import SwiftUI
import PDFKit
import ImageIO

extension ReadingPosition {
    func chooseFiles() {
        let panel = NSOpenPanel()
        panel.canChooseDirectories = false
        panel.allowsMultipleSelection = true
        panel.prompt = "Open"
        panel.message = "Attach UTF-8 documents, PNG, JPEG or WebP. PDFs are for preview only."
        panel.begin { if $0 == .OK { self.attach(panel.urls) } }
    }
}

private extension DraftFile {
    var icon: String {
        switch content {
        case .image: "photo"
        case .paste: "doc.on.clipboard"
        case .document, .pdf: "doc.text"
        }
    }

    var kind: String {
        switch content {
        case .image(let image): image.mime
        case .paste: "Pasted text"
        case .document: "UTF-8 document"
        case .pdf: "PDF"
        }
    }
}

struct DraftFiles: View {
    let position: ReadingPosition

    var body: some View {
        ScrollView(.horizontal) {
            HStack(spacing: 8) {
                ForEach(position.composition.files) { item in
                    HStack(spacing: 8) {
                        Button { position.inspecting = item } label: {
                            Label { Text(verbatim: item.name).lineLimit(1).truncationMode(.middle) } icon: {
                                Image(systemName: item.icon).foregroundStyle(Color.seaGlass)
                            }.frame(maxWidth: 200).contentShape(Rectangle())
                        }
                        .accessibilityLabel("View \(item.name)")
                        .help("View \(item.name) · \(item.kind) · \(item.byteCount.formatted()) bytes")
                        Button { position.composition.files.removeAll { $0.id == item.id } } label: {
                            Image(systemName: "xmark.circle.fill").foregroundStyle(.secondary)
                                .frame(width: 24, height: 24).contentShape(Rectangle())
                        }.accessibilityLabel("Remove \(item.name)").help("Remove \(item.name)")
                    }
                    .buttonStyle(.plain).padding(.leading, 12).padding(.trailing, 4).frame(height: 32)
                    .background(Color.primary.opacity(0.06), in: RoundedRectangle(cornerRadius: 8))
                }
            }
        }.frame(height: 32).scrollBounceBehavior(.basedOnSize, axes: .horizontal)
    }
}

struct FileInspector: View {
    let item: DraftFile
    let position: ReadingPosition
    @State private var edit = ""
    @State private var error: String?
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            VStack(alignment: .leading, spacing: 8) {
                PanelTitle("Attachment details")
                Label { Text(verbatim: item.name).lineLimit(2).truncationMode(.middle).textSelection(.enabled) } icon: {
                    Image(systemName: item.icon).foregroundStyle(Color.seaGlass)
                }.font(.custom("DM Sans", size: 15).bold())
                Text("\(item.kind) · \(item.byteCount.formatted()) bytes").foregroundStyle(.secondary)
            }
            preview.frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
                .padding(12).background(Color.readingSurface, in: RoundedRectangle(cornerRadius: 12))
            if let error { Text(error).foregroundStyle(Color.slop).textSelection(.enabled) }
            HStack(spacing: 12) {
                if position.composition.files.contains(where: { $0.id == item.id }) {
                    Button("Remove", role: .destructive) {
                        position.composition.files.removeAll { $0.id == item.id }
                        dismiss()
                    }.foregroundStyle(Color.slop)
                }
                Spacer()
                Button("Close") { dismiss() }.keyboardShortcut(.cancelAction)
                if case .paste = item.content {
                    Button("Save Paste", action: save).keyboardShortcut(.defaultAction).disabled(edit.isEmpty)
                }
            }
        }.padding(24).frame(width: 600, height: 480)
    }

    @ViewBuilder private var preview: some View {
        switch item.content {
        case .pdf(let data):
            VStack(alignment: .leading, spacing: 8) {
                Text("Local preview only. This PDF will not be sent.").foregroundStyle(.secondary)
                if let document = PDFDocument(data: data), !document.isLocked { PDFReader(document: document) }
                else { Text("This PDF cannot be opened.") }
            }
        case .document(let text):
            ScrollView([.horizontal, .vertical]) { Text(verbatim: text).textSelection(.enabled).font(.body.monospaced()) }
        case .paste(let text):
            TextEditor(text: $edit).font(.body.monospaced()).scrollContentBackground(.hidden)
                .accessibilityLabel("Pasted text").onAppear { edit = text }
        case .image(let image):
            if let source = CGImageSourceCreateWithData(image.data as CFData, nil),
               let thumbnail = CGImageSourceCreateThumbnailAtIndex(source, 0, [
                kCGImageSourceCreateThumbnailFromImageAlways: true, kCGImageSourceCreateThumbnailWithTransform: true,
                kCGImageSourceThumbnailMaxPixelSize: 1600] as CFDictionary) {
                Image(thumbnail, scale: 1, label: Text(verbatim: item.name)).resizable().scaledToFit()
                    .frame(maxWidth: .infinity, maxHeight: .infinity)
            } else { Text("Cannot display this image.") }
        }
    }

    private func save() {
        var next = position.composition
        guard let index = next.files.firstIndex(where: { $0.id == item.id }) else { dismiss(); return }
        next.files[index] = .paste(edit)
        do { _ = try next.combinedText(); position.composition = next; dismiss() }
        catch { self.error = error.localizedDescription }
    }
}

private struct PDFReader: NSViewRepresentable {
    let document: PDFDocument
    func makeNSView(context: Context) -> PDFView {
        let view = PDFView()
        view.autoScales = true
        view.document = document
        return view
    }
    func updateNSView(_ view: PDFView, context: Context) {}
}
