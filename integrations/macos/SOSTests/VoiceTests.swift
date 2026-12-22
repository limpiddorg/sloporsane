import AVFoundation
import Foundation
import Testing
@testable import SOS

@Test func verifiedWhisperInstallation() async throws {
    let home = try TestHome()
    defer { try? FileManager.default.removeItem(at: home.root) }
    let catalog = try WhisperCatalog.bundled()
    #expect(catalog.models.map(\.id) == ["base", "small", "turbo"])
    let directory = try WhisperCatalog.directory(environment: home.environment)
    #expect(directory.path == home.root.appending(path: ".local/share/sos/macos/voice").path)
    let model = WhisperModel(id: "sample", name: "Sample", file: "sample.bin", bytes: 3,
                             sha256: "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
    let source = home.root.appending(path: "download"), installed = directory.appending(path: model.file)
    try Data("abc".utf8).write(to: source)
    try await model.install(source, to: installed)
    try await model.verify(installed)
    for corrupt in ["xyz", "ab", "abcd"] {
        try Data(corrupt.utf8).write(to: source)
        await #expect(throws: ConnectionIssue.self) { try await model.install(source, to: installed) }
        try await model.verify(installed)
    }
    #expect(try FileManager.default.contentsOfDirectory(atPath: directory.path) == [model.file])
    try FileManager.default.createSymbolicLink(at: source, withDestinationURL: installed)
    await #expect(throws: ConnectionIssue.self) { try await model.verify(source) }
}

@MainActor @Test func deniedOrCancelledVoiceAndSilence() async throws {
    // Never ask the host for access to a microphone in tests.
    await #expect(throws: ConnectionIssue.self) { try await VoiceInput.authorize(.denied) }
    await #expect(throws: ConnectionIssue.self) { try await VoiceInput.authorize(.restricted) }
    let silence = Data(count: 32_000)
    let cancelled = Task { try await VoiceInput.transcribe(silence, model: TestHome.project, language: "auto") }
    cancelled.cancel()
    await #expect(throws: CancellationError.self) { _ = try await cancelled.value }
    // The real helper rejects silence before loading any weights.
    await #expect(throws: ConnectionIssue.self) {
        _ = try await VoiceInput.transcribe(silence, model: TestHome.project, language: "auto")
    }
}

@MainActor @Test func dictationOnlyEditsTheOriginalDraft() async throws {
    try await withConversation("turns") { model, pane, _, _ in
        pane.newChat(model)
        let reader = pane.reader
        try await waitFor("editable conversation") { reader.discussion }
        reader.position.draft = "/voice"
        var opened = false
        reader.sendDraft { command, _ in opened = command == "voice" }
        #expect(opened && reader.position.draft.isEmpty)
        try DictationDraft(reader).insert("/compact")
        #expect(reader.position.composition.literal && reader.position.draft == "/compact")
        let file = DraftFile(name: "pasted", content: .paste("notes"))
        reader.position.composition = MessageDraft(text: "one three", files: [file])
        reader.position.selection = NSRange(location: 0, length: 3)
        try DictationDraft(reader).insert("two")
        #expect(reader.position.draft == "one two three" && reader.position.selection.location == 7)
        #expect(reader.position.composition.files == [file])
        let old = DictationDraft(reader)
        reader.position.draft = "new edits"
        #expect(throws: ConnectionIssue.self) { try old.insert("ignored") }
        let target = DictationDraft(reader)
        let cancelled = Task { try target.insert("ignored") }
        cancelled.cancel()
        await #expect(throws: CancellationError.self) { try await cancelled.value }
        #expect(reader.position.draft == "new edits")
        #expect(reader.turn.pending == nil && reader.page == nil && model.catalog.snapshot.sessions.isEmpty)
        pane.newChat(model, temporary: true)
        try await waitFor("different conversation") { reader.discussion }
        #expect(throws: ConnectionIssue.self) { try target.insert("ignored") }
        #expect(reader.position.draft.isEmpty && reader.turn.pending == nil && reader.page == nil)
    }
}

// Optional integration fixture: place the catalog's Base weights here. Tests
// never download weights or send the bundled whisper.cpp sample to a service.
private let sampleModel = TestHome.project.appending(path: "../../build-ai/macos/voice-base-test.bin").standardizedFileURL

@Test(.enabled(if: FileManager.default.fileExists(atPath: sampleModel.path)))
func localSpeechSample() async throws {
    let catalog = try WhisperCatalog.bundled()
    let base = try #require(catalog.models.first { $0.id == "base" })
    try await base.verify(sampleModel)
    let wav = sampleModel.deletingLastPathComponent().appending(path: "daemon/_deps/whisper-src/samples/jfk.wav")
    let sample = try AVAudioFile(forReading: wav, commonFormat: .pcmFormatInt16, interleaved: false)
    let buffer = try #require(AVAudioPCMBuffer(pcmFormat: sample.processingFormat, frameCapacity: AVAudioFrameCount(sample.length)))
    try sample.read(into: buffer)
    let pcm = Data(bytes: try #require(buffer.int16ChannelData)[0], count: Int(buffer.frameLength) * 2)
    let text = try await VoiceInput.transcribe(pcm, model: sampleModel, language: "en")
    #expect(text.localizedCaseInsensitiveContains("your country"))
}
