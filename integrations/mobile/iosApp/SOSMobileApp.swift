import ImageIO
import PDFKit
import WebKit
import PhotosUI
import Security
import SOSMobile
import SwiftUI
import UniformTypeIdentifiers

@main
struct SOSMobileApp: App {
    var body: some Scene {
        WindowGroup {
            SOSView().ignoresSafeArea()
        }
    }
}

private struct SOSView: UIViewControllerRepresentable {
    func makeCoordinator() -> MobileHost { MobileHost() }

    func makeUIViewController(context: Context) -> UIViewController {
        let controller = IosEntryKt.mainViewController(host: context.coordinator)
        context.coordinator.presenter = controller
        return controller
    }

    func updateUIViewController(_ controller: UIViewController, context: Context) {}
}

// UIKit owns touches inside native previews, including PDFKit's scrolling and pinch gestures.
private final class FilePan: UIPanGestureRecognizer, UIGestureRecognizerDelegate {
    private let navigation: FileNavigation

    init(_ navigation: FileNavigation) {
        self.navigation = navigation
        super.init(target: nil, action: nil)
        addTarget(self, action: #selector(moved))
        maximumNumberOfTouches = 1
        cancelsTouchesInView = false
        delegate = self
    }

    private var fitted: Bool {
        if let pdf = view as? PDFView { return pdf.scaleFactor <= pdf.scaleFactorForSizeToFit + 0.001 }
        if let web = view as? WKWebView { return web.scrollView.zoomScale <= 1.001 }
        return true
    }

    func gestureRecognizerShouldBegin(_ gestureRecognizer: UIGestureRecognizer) -> Bool {
        let speed = velocity(in: view)
        return fitted && abs(speed.x) > 1.5 * abs(speed.y)
    }

    func gestureRecognizer(_ gestureRecognizer: UIGestureRecognizer,
                           shouldRecognizeSimultaneouslyWith otherGestureRecognizer: UIGestureRecognizer) -> Bool { true }

    @objc private func moved() {
        guard state == .ended, fitted else { return }
        let distance = translation(in: view)
        guard abs(distance.x) >= 64, abs(distance.x) > 1.5 * abs(distance.y) else { return }
        navigation.move(step: distance.x < 0 ? 1 : -1)
    }
}

private final class DocumentPreview: PDFView {
    private let pages: PdfPages

    init(document: PDFDocument, pages: PdfPages) {
        self.pages = pages
        super.init(frame: .zero)
        autoScales = true
        self.document = document
        NotificationCenter.default.addObserver(self, selector: #selector(pageChanged), name: .PDFViewPageChanged, object: self)
        pageChanged()
    }

    required init(coder: NSCoder) { fatalError("No storyboard") }

    @objc private func pageChanged() {
        guard let doc = document, let page = currentPage else { return }
        pages.update(index: Int32(doc.index(for: page)), count: Int32(doc.pageCount))
    }
}

final class MobileHost: NSObject, IosHost, PHPickerViewControllerDelegate, UIDocumentPickerDelegate,
                        UIAdaptivePresentationControllerDelegate, WKNavigationDelegate {
    weak var presenter: UIViewController?
    private var completion: IosAttachmentPickerResult?
    private let imageTypes: [UTType] = [.png, .jpeg, .webP]
    private let preferencesKey = "daemon-connections"
    private let service = "org.limpidd.sos.mobile.daemon-token"

    func exportFile(data: Data, name: String) -> Bool {
        guard var controller = presenter else { return false }
        while let child = controller.presentedViewController { controller = child }
        let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let url = directory.appendingPathComponent(name)
        do {
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: false)
            try data.write(to: url, options: .completeFileProtection)
        } catch { return false }
        let sheet = UIActivityViewController(activityItems: [url], applicationActivities: nil)
        sheet.completionWithItemsHandler = { _, _, _, _ in try? FileManager.default.removeItem(at: directory) }
        sheet.popoverPresentationController?.sourceView = controller.view
        controller.present(sheet, animated: true)
        return true
    }

    func pdfPreview(data: Data, pages: PdfPages, navigation: FileNavigation?) -> UIView {
        let view: UIView
        if let doc = PDFDocument(data: data), !doc.isLocked, doc.pageCount > 0 {
            view = DocumentPreview(document: doc, pages: pages)
        } else {
            let error = UILabel()
            error.text = "PDF unavailable"
            error.isUserInteractionEnabled = true
            view = error
        }
        if let navigation { view.addGestureRecognizer(FilePan(navigation)) }
        return view
    }

    func showPage(view: UIView, index: Int32) {
        guard let pdf = view as? PDFView, let page = pdf.document?.page(at: Int(index)), page !== pdf.currentPage else { return }
        pdf.go(to: page)
    }

    func preview(data: Data, mime: String, navigation: FileNavigation?) -> UIView {
        let config = WKWebViewConfiguration()
        config.websiteDataStore = .nonPersistent()
        config.defaultWebpagePreferences.allowsContentJavaScript = mime == "text/html"
        let view = WKWebView(frame: .zero, configuration: config)
        view.navigationDelegate = self
        if mime == "text/html" {
            view.loadHTMLString(String(decoding: data, as: UTF8.self), baseURL: nil)
        } else {
            if let navigation { view.addGestureRecognizer(FilePan(navigation)) }
            let html = "<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; img-src data:; style-src 'unsafe-inline'\"><meta name=viewport content=\"width=device-width, initial-scale=1\"><style>body{margin:0}img{width:100%;height:100vh;object-fit:contain}</style><img src=\"data:\(mime);base64,\(data.base64EncodedString())\">"
            view.loadHTMLString(html, baseURL: nil)
        }
        return view
    }

    func webView(_ webView: WKWebView, decidePolicyFor action: WKNavigationAction,
                 decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
        decisionHandler(action.targetFrame?.isMainFrame == true && action.request.url?.absoluteString == "about:blank" ? .allow : .cancel)
    }

    func readPreferences() -> String? { UserDefaults.standard.string(forKey: preferencesKey) }
    func writePreferences(value: String) { UserDefaults.standard.set(value, forKey: preferencesKey) }

    private func tokenIdentity(_ endpoint: String) -> [String: Any] {
        [kSecClass as String: kSecClassGenericPassword,
         kSecAttrService as String: service,
         kSecAttrAccount as String: endpoint]
    }

    func readToken(endpoint: String) -> String? {
        var query = tokenIdentity(endpoint)
        query[kSecReturnData as String] = true
        query[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: CFTypeRef?
        guard SecItemCopyMatching(query as CFDictionary, &result) == errSecSuccess,
              let data = result as? Data else { return nil }
        return String(data: data, encoding: .utf8)
    }

    func writeToken(endpoint: String, token: String?) -> Bool {
        let query = tokenIdentity(endpoint)
        guard let token else {
            let status = SecItemDelete(query as CFDictionary)
            return status == errSecSuccess || status == errSecItemNotFound
        }
        let attributes: [String: Any] = [kSecValueData as String: Data(token.utf8),
                                         kSecAttrAccessible as String: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly]
        let status = SecItemUpdate(query as CFDictionary, attributes as CFDictionary)
        if status != errSecItemNotFound { return status == errSecSuccess }
        return SecItemAdd(query.merging(attributes) { _, value in value } as CFDictionary, nil) == errSecSuccess
    }

    func pickImage(result: IosAttachmentPickerResult) {
        var config = PHPickerConfiguration()
        config.filter = .images
        config.selectionLimit = 1
        config.preferredAssetRepresentationMode = .compatible
        let picker = PHPickerViewController(configuration: config)
        picker.delegate = self
        present(picker, result: result)
    }

    func pickFile(result: IosAttachmentPickerResult) {
        // Some source and configuration extensions have no system text type.
        let extraTypes = ["md", "markdown", "yaml", "yml", "log", "py", "js", "ts", "tsx", "jsx", "css", "toml"]
            .compactMap { UTType(filenameExtension: $0) }
        let types = imageTypes + [.text, .json] + extraTypes
        let picker = UIDocumentPickerViewController(forOpeningContentTypes: types, asCopy: true)
        picker.delegate = self
        present(picker, result: result)
    }

    private func present(_ picker: UIViewController, result: IosAttachmentPickerResult) {
        guard let presenter, presenter.presentedViewController == nil, completion == nil else {
            result.finish(data: nil, name: nil, documentMime: nil, problem: "Could not open the attachment picker.")
            return
        }
        completion = result
        presenter.present(picker, animated: true)
        picker.presentationController?.delegate = self
    }

    func presentationControllerDidDismiss(_ presentationController: UIPresentationController) {
        finish()
    }

    func picker(_ picker: PHPickerViewController, didFinishPicking results: [PHPickerResult]) {
        picker.dismiss(animated: true)
        guard let provider = results.first?.itemProvider else { finish(); return }
        guard let type = imageTypes.first(where: { provider.hasItemConformingToTypeIdentifier($0.identifier) }) else {
            finish(problem: "Choose a PNG, JPEG, or WebP image.")
            return
        }
        guard let limit = completion?.imageLimit else { return }
        provider.loadFileRepresentation(forTypeIdentifier: type.identifier) { [weak self] url, _ in
            guard let self else { return }
            // PHPicker's temporary file is available only for the lifetime of this callback.
            let data = url.flatMap { Self.read($0, limit: limit) }
            DispatchQueue.main.async {
                self.finish(data: data, name: provider.suggestedName ?? "Photo",
                            problem: data == nil ? "Could not read the image." : nil)
            }
        }
    }

    func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
        guard let url = urls.first, let result = completion else { finish(); return }
        let access = url.startAccessingSecurityScopedResource()
        defer { if access { url.stopAccessingSecurityScopedResource() } }
        let type = (try? url.resourceValues(forKeys: [.contentTypeKey]))?.contentType ?? UTType(filenameExtension: url.pathExtension)
        let mime = type?.preferredMIMEType ?? ""
        let image = imageTypes.contains { $0.preferredMIMEType == mime }
        let data = Self.read(url, limit: image ? result.imageLimit : result.documentLimit)
        finish(data: data, name: url.lastPathComponent, documentMime: image ? nil : mime,
               problem: data == nil ? "Could not read the file." : nil)
    }

    func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) { finish() }

    func pasteImage() -> Data? {
        let clipboard = UIPasteboard.general
        for type in imageTypes {
            if let data = clipboard.data(forPasteboardType: type.identifier) { return data }
        }
        guard let image = clipboard.image,
              image.size.width * image.size.height * image.scale * image.scale <= 40_000_000 else { return nil }
        return image.pngData()
    }

    func thumbnail(data: Data, limit: Int32) -> Data? {
        guard let source = CGImageSourceCreateWithData(data as CFData, [kCGImageSourceShouldCache: false] as CFDictionary),
              let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
              let width = properties[kCGImagePropertyPixelWidth] as? Int,
              let height = properties[kCGImagePropertyPixelHeight] as? Int,
              (1...16_384).contains(width), (1...16_384).contains(height), width * height <= 40_000_000,
              let image = CGImageSourceCreateThumbnailAtIndex(source, 0, [
                kCGImageSourceCreateThumbnailFromImageAlways: true,
                kCGImageSourceCreateThumbnailWithTransform: true,
                kCGImageSourceThumbnailMaxPixelSize: Int(limit)
              ] as CFDictionary) else { return nil }
        return UIImage(cgImage: image).pngData()
    }

    private static func read(_ url: URL, limit: Int32) -> Data? {
        do {
            let file = try FileHandle(forReadingFrom: url)
            defer { try? file.close() }
            // Read one byte past the budget so shared validation rejects rather than truncates.
            let bound = Int(limit) + 1
            var data = Data()
            while data.count < bound, let chunk = try file.read(upToCount: bound - data.count), !chunk.isEmpty {
                data.append(chunk)
            }
            return data
        } catch { return nil }
    }

    private func finish(data: Data? = nil, name: String? = nil, documentMime: String? = nil, problem: String? = nil) {
        let result = completion
        completion = nil
        result?.finish(data: data, name: name, documentMime: documentMime, problem: problem)
    }
}
