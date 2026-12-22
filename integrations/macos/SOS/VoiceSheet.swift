import AVFoundation
import SwiftUI

@MainActor
struct DictationDraft: Identifiable {
    let id = UUID()
    private let reader: SessionReader
    private let generation: UUID
    private let position: ReadingPosition
    private let original: MessageDraft
    private let cursor: Int

    init(_ reader: SessionReader) {
        self.reader = reader
        generation = reader.generation
        position = reader.position
        original = position.composition
        cursor = min(NSMaxRange(position.selection), original.text.utf16.count)
    }

    var current: Bool {
        reader.generation == generation && reader.position === position && reader.discussion &&
            !reader.turn.busy && reader.branches.reading == nil && !position.readingFiles && position.composition == original
    }

    func insert(_ text: String) throws {
        try Task.checkCancellation()
        guard current, let index = Range(NSRange(location: cursor, length: 0), in: original.text)?.lowerBound else {
            throw ConnectionIssue("The draft changed. Dictation discarded.")
        }
        // Insert after a selection without overwriting it or interpreting speech as a command.
        let prefix = original.text[..<index].last?.isWhitespace == false ? " " : ""
        let suffix = original.text[index...].first?.isWhitespace == false ? " " : ""
        let insertion = prefix + text + suffix
        var edited = original
        edited.text.insert(contentsOf: insertion, at: index)
        if edited.text.drop(while: \.isWhitespace).first == "/" { edited.literal = true }
        _ = try edited.combinedText()
        position.composition = edited
        position.selection = NSRange(location: cursor + insertion.utf16.count, length: 0)
    }
}

struct VoiceSheet: View {
    let draft: DictationDraft
    @Environment(\.dismiss) private var dismiss
    @State private var catalog: WhisperCatalog?
    @State private var directory: URL?
    @State private var selected = ""
    @State private var language = "auto"
    @State private var status = ""
    @State private var failure: String?
    @State private var job: Task<Void, Never>?
    @State private var recording: Date?
    @State private var stop: AsyncStream<Void>.Continuation?

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            PanelTitle("Local dictation")
            Text("Audio stays on this Mac. Record up to 60 seconds, then review the text in your draft before sending.")
                .foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true)
            if let catalog {
                Grid(alignment: .leading, horizontalSpacing: 12, verticalSpacing: 12) {
                    GridRow {
                        Text("Model")
                        Picker("Model", selection: $selected) {
                            ForEach(catalog.models) { model in
                                Text("\(model.name) · \((model.bytes + 500_000) / 1_000_000) MB\(model.id == "small" ? " · Recommended" : "")").tag(model.id)
                            }
                        }.labelsHidden().onChange(of: selected) { failure = nil }
                    }
                    GridRow {
                        Text("Language")
                        Picker("Language", selection: $language) {
                            Text("Automatic").tag("auto")
                            ForEach(["en", "fr", "de", "it", "es", "pt"], id: \.self) { code in
                                Text(Locale(identifier: "en").localizedString(forLanguageCode: code) ?? code).tag(code)
                            }
                        }.labelsHidden()
                    }
                }.disabled(job != nil).padding(16).background(Color.readingSurface, in: RoundedRectangle(cornerRadius: 12))
            }
            if let failure { Text(failure).foregroundStyle(Color.slop).textSelection(.enabled) }
            if let recording {
                TimelineView(.periodic(from: recording, by: 1)) { tick in
                    Label("Recording · \(max(0, Int(tick.date.timeIntervalSince(recording))))s / 60s", systemImage: "mic.fill")
                        .monospacedDigit().foregroundStyle(Color.slop)
                }
            } else if job != nil {
                ProgressView(status).controlSize(.small)
            } else if let catalog, let directory, let model = catalog.models.first(where: { $0.id == selected }),
                      !model.installed(at: directory.appending(component: model.file)) {
                Text("Download from Hugging Face to use this model offline.").foregroundStyle(.secondary)
            }
            HStack(spacing: 12) {
                Spacer()
                Button(job == nil ? "Close" : "Cancel") { cancel(); dismiss() }.keyboardShortcut(.cancelAction)
                if recording != nil {
                    Button("Stop and Transcribe") { stop?.finish() }.keyboardShortcut(.defaultAction).tint(Color.sane)
                } else if job == nil, let catalog, let directory, let model = catalog.models.first(where: { $0.id == selected }) {
                    let url = directory.appending(component: model.file)
                    if model.installed(at: url) {
                        if failure != nil { Button("Download Again") { download(model, from: catalog.source, to: url) } }
                        Button("Record", systemImage: "mic") { record(model, at: url) }.buttonStyle(.borderedProminent)
                    } else {
                        Button("Download Model") { download(model, from: catalog.source, to: url) }.buttonStyle(.borderedProminent)
                    }
                }
            }
        }.font(.custom("DM Sans", size: 14)).padding(24).frame(width: 480).onAppear {
            do {
                let catalog = try WhisperCatalog.bundled(), directory = try WhisperCatalog.directory()
                self.catalog = catalog
                self.directory = directory
                let installed = catalog.models.first { $0.installed(at: directory.appending(component: $0.file)) }
                selected = installed?.id ?? catalog.models.first(where: { $0.id == "small" })?.id ?? catalog.models[0].id
            } catch { failure = error.localizedDescription }
        }.onDisappear { cancel() }
            .onChange(of: draft.current) { if !draft.current { cancel(); dismiss() } }
    }

    private func cancel() {
        job?.cancel()
        stop?.finish()
    }

    private func download(_ model: WhisperModel, from source: URL, to url: URL) {
        failure = nil
        status = "Downloading and verifying \(model.name)…"
        job = Task {
            defer { job = nil }
            do { try await model.download(from: source, to: url) }
            catch { if !Task.isCancelled { failure = error.localizedDescription } }
        }
    }

    private func record(_ model: WhisperModel, at url: URL) {
        guard draft.current else { dismiss(); return }
        failure = nil
        status = "Verifying \(model.name)…"
        job = Task {
            defer { job = nil; stop = nil; recording = nil }
            do {
                guard FileManager.default.isExecutableFile(atPath: VoiceInput.helper.path) else {
                    throw ConnectionIssue("The local dictation engine is missing. Rebuild the SOS app.")
                }
                try await model.verify(url)
                try Task.checkCancellation()
                guard draft.current else { dismiss(); return }
                status = "Opening microphone…"
                try await VoiceInput.authorize(AVCaptureDevice.authorizationStatus(for: .audio))
                guard draft.current else { dismiss(); return }
                let (stream, end) = AsyncStream<Void>.makeStream()
                stop = end
                let audio = try await VoiceInput.record(until: stream) {
                    recording = .now
                    DispatchQueue.main.asyncAfter(deadline: .now() + .seconds(VoiceInput.seconds)) { end.finish() }
                }
                recording = nil
                status = "Transcribing locally…"
                let text = try await VoiceInput.transcribe(audio, model: url, language: language)
                try draft.insert(text)
                dismiss()
            } catch { if !Task.isCancelled { failure = error.localizedDescription } }
        }
    }
}
