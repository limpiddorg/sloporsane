import Foundation
import ImageIO
import UniformTypeIdentifiers

struct MessageImage: Encodable, Sendable, Equatable {
    let name: String
    let origin: String
    let mime: String
    let data: Data

    static let maxBytes = 5 * 1024 * 1024
    static let maxTotal = 10 * 1024 * 1024

    init(name: String, origin: String, data: Data, clipboardTIFF: Bool = false) throws {
        guard name.utf8.count <= 4096, origin.utf8.count <= 4096,
              data.count <= (clipboardTIFF ? 40_000_000 : Self.maxBytes) else {
            throw ConnectionIssue("Use an image up to 5 MiB with a shorter filename.")
        }
        guard let source = CGImageSourceCreateWithData(data as CFData, nil),
              let type = CGImageSourceGetType(source) as String?,
              let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
              let width = properties[kCGImagePropertyPixelWidth] as? Int,
              let height = properties[kCGImagePropertyPixelHeight] as? Int,
              (1...16384).contains(width), (1...16384).contains(height), width * height <= 40_000_000 else {
            throw ConnectionIssue("Use a valid image up to 16,384 pixels per side and 40 megapixels.")
        }
        self.name = name
        self.origin = origin
        if clipboardTIFF && type == UTType.tiff.identifier {
            let png = NSMutableData()
            guard let output = CGImageDestinationCreateWithData(png, UTType.png.identifier as CFString, 1, nil) else {
                throw ConnectionIssue("Cannot convert the clipboard image.")
            }
            CGImageDestinationAddImageFromSource(output, source, 0, nil)
            guard CGImageDestinationFinalize(output), png.length <= Self.maxBytes else {
                throw ConnectionIssue("Cannot paste this image as a PNG up to 5 MiB.")
            }
            self.data = png as Data
            mime = "image/png"
        } else {
            guard data.count <= Self.maxBytes else { throw ConnectionIssue("Images must be no larger than 5 MiB.") }
            switch type {
            case UTType.png.identifier: mime = "image/png"
            case UTType.jpeg.identifier: mime = "image/jpeg"
            case UTType.webP.identifier: mime = "image/webp"
            default: throw ConnectionIssue("Only PNG, JPEG and WebP images can be sent.")
            }
            self.data = data
        }
    }
}

struct DraftFile: Identifiable, Equatable, Sendable {
    enum Content: Equatable, Sendable {
        case document(String), paste(String), image(MessageImage), pdf(Data)
    }
    let id = UUID()
    let name: String
    let content: Content

    static func paste(_ text: String) -> Self {
        let lines = 1 + text.utf8.count(where: { $0 == 10 })
        return Self(name: "Pasted text (\(lines) \(lines == 1 ? "line" : "lines"))", content: .paste(text))
    }

    var byteCount: Int {
        switch content {
        case .document(let text), .paste(let text): text.utf8.count
        case .image(let image): image.data.count
        case .pdf(let data): data.count
        }
    }

    static func read(_ url: URL) throws -> Self {
        guard url.isFileURL, try url.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile == true else {
            throw ConnectionIssue("Choose a local file, not a folder or link.")
        }
        let file = try FileHandle(forReadingFrom: url)
        defer { try? file.close() }
        let name = url.lastPathComponent
        let type = UTType(filenameExtension: url.pathExtension)
        let limit = type == .pdf ? 20 * 1024 * 1024 : MessageImage.maxBytes
        let data = try file.read(upToCount: limit + 1) ?? Data()
        guard data.count <= limit else { throw ConnectionIssue("\(name) exceeds the local file size limit.") }
        if data.starts(with: "%PDF-".utf8) { return Self(name: name, content: .pdf(data)) }
        if type?.conforms(to: .image) == true || CGImageSourceCreateWithData(data as CFData, nil).flatMap(CGImageSourceGetType) != nil {
            return try Self(name: name, content: .image(MessageImage(name: name, origin: "file", data: data)))
        }
        guard data.count <= 80_000, let text = String(data: data, encoding: .utf8),
              !data.contains(where: { $0 < 32 && ![9, 10, 13].contains($0) }), type != .pdf else {
            throw ConnectionIssue("Use UTF-8 documents up to 80 kB or PNG, JPEG and WebP images. Other binary files cannot be sent.")
        }
        return Self(name: name, content: .document(text))
    }

    static func restored(_ items: [WireValue]) throws -> [Self] {
        guard items.count <= 8 else { throw ConnectionIssue("Saved images exceed the eight-file limit.") }
        var total = 0
        return try items.map { item in
            guard let name = item["name"]?.text, let origin = item["origin"]?.text,
                  let encoded = item["data"]?.text, encoded.utf8.count <= 7 * 1024 * 1024,
                  let bytes = Data(base64Encoded: encoded), bytes.base64EncodedString() == encoded else {
                throw ConnectionIssue("The saved attachment has no valid captured data.")
            }
            total += bytes.count
            guard total <= MessageImage.maxTotal else { throw ConnectionIssue("Saved images exceed the 10 MiB limit.") }
            let image = try MessageImage(name: name, origin: origin, data: bytes)
            guard image.mime == item.string("mime") else { throw ConnectionIssue("The saved image format does not match its data.") }
            return Self(name: image.name, content: .image(image))
        }
    }
}

struct MessageDraft: Equatable, Sendable {
    var text = ""
    var files: [DraftFile] = []
    var literal = false

    var empty: Bool { files.isEmpty && text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }
    var images: [MessageImage] { files.compactMap { if case .image(let image) = $0.content { image } else { nil } } }

    func combinedText() throws -> String {
        guard files.count <= 8 else { throw ConnectionIssue("Attach at most eight files.") }
        guard images.reduce(0, { $0 + $1.data.count }) <= MessageImage.maxTotal else {
            throw ConnectionIssue("Images must total no more than 10 MiB.")
        }
        var parts = text.isEmpty ? [] : [text]
        var bytes = 0
        for file in files {
            switch file.content {
            case .image: break
            case .pdf: throw ConnectionIssue("PDF is available for local preview only.")
            case .paste(let value): parts.append(value)
            case .document(let value):
                bytes += value.utf8.count
                guard bytes <= 80_000 else { throw ConnectionIssue("Text documents must total no more than 80 kB.") }
                let label = String(decoding: try JSONEncoder().encode(file.name), as: UTF8.self)
                parts.append("Attached document \(label):\n\(value)")
            }
        }
        let message = parts.joined(separator: "\n\n")
        guard message.utf8.count <= 100_000, !message.utf8.contains(0) else {
            throw ConnectionIssue("The message and documents must fit in 100 kB of UTF-8 text without null characters.")
        }
        return message
    }

    mutating func add(_ additions: [DraftFile]) throws {
        var next = self
        next.files += additions
        _ = try next.combinedText()
        self = next
    }

    mutating func prepend(_ earlier: Self) {
        if !earlier.text.isEmpty {
            text = [earlier.text, text].filter { !$0.isEmpty }.joined(separator: "\n\n")
            literal = earlier.literal
        }
        files = earlier.files + files
    }
}
