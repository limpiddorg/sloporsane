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

final class MobileHost: NSObject, IosHost, PHPickerViewControllerDelegate, UIDocumentPickerDelegate, WKNavigationDelegate {
    weak var presenter: UIViewController?
    private var completion: IosImagePickerResult?
    private let imageTypes: [UTType] = [.png, .jpeg, .webP]
    private let imageLimit = 5 * 1024 * 1024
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

    func pdfPreview(data: Data, pages: PdfPages) -> UIView {
        guard let doc = PDFDocument(data: data), !doc.isLocked, doc.pageCount > 0 else {
            let error = UILabel()
            error.text = "PDF unavailable"
            return error
        }
        return DocumentPreview(document: doc, pages: pages)
    }

    func showPage(view: UIView, index: Int32) {
        guard let pdf = view as? PDFView, let page = pdf.document?.page(at: Int(index)), page !== pdf.currentPage else { return }
        pdf.go(to: page)
    }

    func preview(data: Data, mime: String) -> UIView {
        let config = WKWebViewConfiguration()
        config.websiteDataStore = .nonPersistent()
        config.defaultWebpagePreferences.allowsContentJavaScript = mime == "text/html"
        let view = WKWebView(frame: .zero, configuration: config)
        view.navigationDelegate = self
        if mime == "text/html" {
            view.loadHTMLString(String(decoding: data, as: UTF8.self), baseURL: nil)
        } else {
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

    func pickImage(result: IosImagePickerResult) {
        guard let presenter, presenter.presentedViewController == nil, completion == nil else {
            result.finish(data: nil, name: nil, problem: "Could not open the image picker.")
            return
        }
        completion = result
        let prompt = UIAlertController(title: "Attach image", message: nil, preferredStyle: .actionSheet)
        prompt.addAction(UIAlertAction(title: "Photos", style: .default) { [weak self] _ in
            guard let self else { return }
            var config = PHPickerConfiguration()
            config.filter = .images
            config.selectionLimit = 1
            config.preferredAssetRepresentationMode = .compatible
            let picker = PHPickerViewController(configuration: config)
            picker.delegate = self
            presenter.present(picker, animated: true)
        })
        prompt.addAction(UIAlertAction(title: "Files", style: .default) { [weak self] _ in
            guard let self else { return }
            let picker = UIDocumentPickerViewController(forOpeningContentTypes: self.imageTypes, asCopy: true)
            picker.delegate = self
            presenter.present(picker, animated: true)
        })
        prompt.addAction(UIAlertAction(title: "Cancel", style: .cancel) { [weak self] _ in self?.finish() })
        if let popover = prompt.popoverPresentationController {
            popover.sourceView = presenter.view
            popover.sourceRect = CGRect(x: presenter.view.bounds.midX, y: presenter.view.bounds.midY, width: 1, height: 1)
            popover.permittedArrowDirections = []
        }
        presenter.present(prompt, animated: true)
    }

    func picker(_ picker: PHPickerViewController, didFinishPicking results: [PHPickerResult]) {
        picker.dismiss(animated: true)
        guard let provider = results.first?.itemProvider else { finish(); return }
        guard let type = imageTypes.first(where: { provider.hasItemConformingToTypeIdentifier($0.identifier) }) else {
            finish(problem: "Choose a PNG, JPEG, or WebP image.")
            return
        }
        provider.loadFileRepresentation(forTypeIdentifier: type.identifier) { [weak self] url, _ in
            guard let self else { return }
            // PHPicker's temporary file is available only for the lifetime of this callback.
            let data = url.flatMap(self.readImage)
            DispatchQueue.main.async {
                self.finish(data: data, name: provider.suggestedName ?? "Photo",
                            problem: data == nil ? "Could not read the image. Choose a file no larger than 5 MiB." : nil)
            }
        }
    }

    func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
        guard let url = urls.first else { finish(); return }
        let access = url.startAccessingSecurityScopedResource()
        defer { if access { url.stopAccessingSecurityScopedResource() } }
        let data = readImage(url)
        finish(data: data, name: url.lastPathComponent,
               problem: data == nil ? "Could not read the image. Choose a file no larger than 5 MiB." : nil)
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
              let image = CGImageSourceCreateThumbnailAtIndex(source, 0, [
                kCGImageSourceCreateThumbnailFromImageAlways: true,
                kCGImageSourceCreateThumbnailWithTransform: true,
                kCGImageSourceThumbnailMaxPixelSize: Int(limit)
              ] as CFDictionary) else { return nil }
        return UIImage(cgImage: image).pngData()
    }

    private func readImage(_ url: URL) -> Data? {
        guard let size = try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize,
              (1...imageLimit).contains(size) else { return nil }
        return try? Data(contentsOf: url)
    }

    private func finish(data: Data? = nil, name: String? = nil, problem: String? = nil) {
        let result = completion
        completion = nil
        result?.finish(data: data, name: name, problem: problem)
    }
}
