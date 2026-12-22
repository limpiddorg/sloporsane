import AVFoundation
import Darwin
import Foundation
import Synchronization

// sos-voice reads at most one minute of little-endian mono PCM16 on stdin.
private final class VoiceSamples: NSObject, AVCaptureAudioDataOutputSampleBufferDelegate {
    let pcm = Mutex(Data())

    func captureOutput(_ output: AVCaptureOutput, didOutput sampleBuffer: CMSampleBuffer, from connection: AVCaptureConnection) {
        guard let block = CMSampleBufferGetDataBuffer(sampleBuffer) else { return }
        pcm.withLock { data in
            let start = data.count
            let count = min(CMBlockBufferGetDataLength(block), VoiceInput.byteLimit - start)
            guard count > 0 else { return }
            data.count += count
            let status = data.withUnsafeMutableBytes { bytes in
                CMBlockBufferCopyDataBytes(block, atOffset: 0, dataLength: count, destination: bytes.baseAddress!.advanced(by: start))
            }
            if status != noErr { data.count = start }
        }
    }
}

enum VoiceInput {
    static let seconds = 60
    static let byteLimit = 16_000 * seconds * MemoryLayout<Int16>.size
    static var helper: URL { Bundle.main.bundleURL.appending(path: "Contents/Helpers/sos-voice") }

    static func authorize(_ status: AVAuthorizationStatus) async throws {
        try Task.checkCancellation()
        if status == .authorized { return }
        if status == .notDetermined, await AVCaptureDevice.requestAccess(for: .audio) { return }
        throw ConnectionIssue("Allow SOS in System Settings > Privacy & Security > Microphone, then try again.")
    }

    static func record(until stop: AsyncStream<Void>, started: @MainActor @Sendable () -> Void) async throws -> Data {
        try Task.checkCancellation()
        let unavailable = ConnectionIssue("Cannot record audio. Check the microphone and try again.")
        guard AVCaptureDevice.authorizationStatus(for: .audio) == .authorized,
              let microphone = AVCaptureDevice.default(for: .audio) else { throw unavailable }
        let session = AVCaptureSession()
        let input = try AVCaptureDeviceInput(device: microphone)
        guard session.canAddInput(input) else { throw unavailable }
        session.addInput(input)
        let samples = VoiceSamples(), output = AVCaptureAudioDataOutput()
        output.audioSettings = [AVFormatIDKey: kAudioFormatLinearPCM, AVSampleRateKey: 16_000,
                                AVNumberOfChannelsKey: 1, AVLinearPCMBitDepthKey: 16,
                                AVLinearPCMIsFloatKey: false, AVLinearPCMIsBigEndianKey: false]
        output.setSampleBufferDelegate(samples, queue: DispatchQueue(label: "org.limpidd.sos.voice"))
        guard session.canAddOutput(output) else { throw unavailable }
        session.addOutput(output)
        try Task.checkCancellation()
        session.startRunning()
        defer { session.stopRunning() }
        guard session.isRunning else { throw unavailable }
        try Task.checkCancellation()
        await started()
        for await _ in stop { break }
        try Task.checkCancellation()
        let data = samples.pcm.withLock { $0 }
        guard session.isRunning, !data.isEmpty else { throw unavailable }
        return data
    }

    static func transcribe(_ pcm: Data, model: URL, language: String) async throws -> String {
        try Task.checkCancellation()
        guard !pcm.isEmpty, pcm.count <= byteLimit, pcm.count.isMultiple(of: 2) else {
            throw ConnectionIssue("Invalid microphone recording. Try again.")
        }
        let input = Pipe(), output = Pipe(), process = Process()
        process.executableURL = helper
        process.arguments = [model.path, language]
        process.standardInput = input
        process.standardOutput = output
        process.standardError = FileHandle.nullDevice
        // The helper may be cancelled before it has consumed the whole recording.
        guard fcntl(input.fileHandleForWriting.fileDescriptor, F_SETNOSIGPIPE, 1) != -1 else {
            throw ConnectionIssue("Cannot open the local transcription pipe.")
        }
        try RuntimeLease.launch(process)
        return try await withTaskCancellationHandler {
            defer {
                try? input.fileHandleForWriting.close()
                if process.isRunning { process.terminate(); process.waitUntilExit() }
            }
            try Task.checkCancellation()
            try input.fileHandleForWriting.write(contentsOf: pcm)
            try input.fileHandleForWriting.close()
            let response = try output.fileHandleForReading.readToEnd() ?? Data()
            process.waitUntilExit()
            try Task.checkCancellation()
            guard process.terminationStatus == 0, let text = String(data: response, encoding: .utf8) else {
                throw ConnectionIssue("Whisper failed. Try a smaller model.")
            }
            let transcript = text.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !transcript.isEmpty else { throw ConnectionIssue("No speech detected. Try recording again.") }
            return transcript
        } onCancel: {
            if process.isRunning { process.terminate() }
        }
    }
}
