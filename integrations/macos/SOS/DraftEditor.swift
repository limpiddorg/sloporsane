import Carbon.HIToolbox
import SwiftUI
import UniformTypeIdentifiers

extension ReadingPosition {
    func replace(_ range: NSRange, with text: String) {
        guard let indices = Range(range, in: draft) else { return }
        draft.replaceSubrange(indices, with: text)
        selection = NSRange(location: range.location + text.utf16.count, length: 0)
    }

    func quote(_ source: String) {
        let quoted = source.components(separatedBy: "\n").map { "> " + $0 }.joined(separator: "\n")
        let start = min(selection.location, draft.utf16.count)
        let prefix = start > 0 && (draft as NSString).character(at: start - 1) != 10 ? "\n" : ""
        replace(NSRange(location: start, length: 0), with: prefix + quoted + "\n\n")
    }

    func paste(_ text: String, at range: NSRange) -> Bool {
        guard text.utf8.count <= 100_000 else { warning = "Pasted text exceeds the 100 kB message limit."; return true }
        let lines = 1 + text.utf8.count(where: { $0 == 10 })
        if text.utf16.count > 1000 || lines > 8 {
            do { try composition.add([DraftFile.paste(text)]) }
            catch { warning = error.localizedDescription }
            return true
        }
        if range.location <= draft.utf16.count, (draft as NSString).substring(to: range.location).allSatisfy(\.isWhitespace),
           text.drop(while: \.isWhitespace).hasPrefix("/") { composition.literal = true }
        return false
    }

    func attach(_ urls: [URL]) {
        guard urls.count + composition.files.count <= 8 else { warning = "Attach at most eight files."; return }
        loadFiles { try urls.map(DraftFile.read) }
    }

    func loadFiles(_ load: @escaping @Sendable () throws -> [DraftFile]) {
        guard !readingFiles else { warning = "Wait for the current files to finish loading."; return }
        readingFiles = true
        Task {
            defer { readingFiles = false }
            do {
                let items = try await Task.detached(priority: .userInitiated, operation: load).value
                if let pdf = items.first(where: { if case .pdf = $0.content { true } else { false } }) {
                    inspecting = pdf
                    warning = "PDF is preview only. No files from this selection were attached."
                    return
                }
                try composition.add(items)
            } catch { warning = error.localizedDescription }
        }
    }
}

enum DraftKey {
    case enter, newline, tab, backtab, up, down, escape, dictate, ignore

    init?(code: Int, modifiers: NSEvent.ModifierFlags, repeating: Bool, character: String?) {
        let flags = modifiers.intersection([.shift, .command, .control, .option])
        if flags == .control, character == "j" { self = .newline; return }
        if flags == .shift {
            switch code {
            case kVK_Return, kVK_ANSI_KeypadEnter: self = .newline
            case kVK_Tab: self = repeating ? .ignore : .backtab
            default: return nil
            }
            return
        }
        guard flags.isEmpty else { return nil }
        switch code {
        case kVK_Return, kVK_ANSI_KeypadEnter: self = repeating ? .ignore : .enter
        case kVK_Tab: self = repeating ? .ignore : .tab
        case kVK_Escape: self = repeating ? .ignore : .escape
        case kVK_F8: self = repeating ? .ignore : .dictate
        case kVK_UpArrow: self = .up
        case kVK_DownArrow: self = .down
        default: return nil
        }
    }
}

@MainActor @Observable
final class DraftFocus {
    @ObservationIgnored weak var view: NSTextView?
    var active = false
    var composing = false

    func focus() {
        guard let view, view.isEditable else { return }
        view.window?.makeFirstResponder(view)
    }

    func choose(_ suggestion: DraftSuggestion, in text: String) {
        guard let view, view.isEditable, !view.hasMarkedText(), view.string == text,
              Range(suggestion.range, in: text) != nil else { return }
        focus()
        // Use the native edit path so completion is a regular, undoable edit.
        view.insertText(suggestion.insertion, replacementRange: suggestion.range)
    }
}

private final class MessageTextView: NSTextView {
    var position: ReadingPosition?
    var focus: DraftFocus?
    var onKey: ((DraftKey) -> Bool)?
    static let placeholder = "What would you like to build?"

    override func becomeFirstResponder() -> Bool {
        guard super.becomeFirstResponder() else { return false }
        focus?.active = true
        return true
    }

    override func resignFirstResponder() -> Bool {
        guard super.resignFirstResponder() else { return false }
        focus?.active = false
        return true
    }

    override func draw(_ dirtyRect: NSRect) {
        super.draw(dirtyRect)
        guard string.isEmpty, let font else { return }
        (Self.placeholder as NSString).draw(at: textContainerOrigin,
            withAttributes: [.font: font, .foregroundColor: NSColor.placeholderTextColor])
    }

    override func keyDown(with event: NSEvent) {
        guard isEditable, !hasMarkedText(), let key = DraftKey(code: Int(event.keyCode), modifiers: event.modifierFlags,
              repeating: event.isARepeat, character: event.charactersIgnoringModifiers) else {
            super.keyDown(with: event)
            return
        }
        switch key {
        case .ignore: return
        case .newline: insertText("\n", replacementRange: selectedRange())
        default: if onKey?(key) != true { super.keyDown(with: event) }
        }
    }

    private func files(_ board: NSPasteboard) -> [URL] {
        board.readObjects(forClasses: [NSURL.self], options: [.urlReadingFileURLsOnly: true]) as? [URL] ?? []
    }

    override func performDragOperation(_ sender: any NSDraggingInfo) -> Bool {
        guard isEditable else { return false }
        let urls = files(sender.draggingPasteboard)
        guard !urls.isEmpty else { return super.performDragOperation(sender) }
        position?.attach(urls)
        return true
    }

    override func paste(_ sender: Any?) {
        guard isEditable else { return }
        let board = NSPasteboard.general
        let urls = files(board)
        if !urls.isEmpty { position?.attach(urls); return }
        let types: [NSPasteboard.PasteboardType] = [.png, .init(UTType.jpeg.identifier), .init(UTType.webP.identifier), .tiff]
        if let type = board.availableType(from: types), let bytes = board.data(forType: type) {
            let ext = type == .tiff ? "png" : UTType(type.rawValue)?.preferredFilenameExtension ?? "png"
            position?.loadFiles {
                let image = try MessageImage(name: "Clipboard.\(ext)", origin: "clipboard", data: bytes, clipboardTIFF: true)
                return [DraftFile(name: image.name, content: .image(image))]
            }
        } else if let text = board.string(forType: .string), position?.paste(text, at: selectedRange()) != true {
            insertText(text, replacementRange: selectedRange())
        }
    }
}

struct DraftEditor: NSViewRepresentable {
    let position: ReadingPosition
    let focus: DraftFocus
    let maxHeight: CGFloat
    let commands: ComposerCommands?
    let onKey: (DraftKey) -> Bool

    final class Coordinator: NSObject, NSTextViewDelegate {
        var updating = false
        func textDidChange(_ notification: Notification) {
            guard !updating, let view = notification.object as? MessageTextView else { return }
            view.position?.draft = view.string
            view.position?.selection = view.selectedRange()
            view.focus?.composing = view.hasMarkedText()
            view.needsDisplay = true
        }
        func textViewDidChangeSelection(_ notification: Notification) {
            guard !updating, let view = notification.object as? MessageTextView else { return }
            view.position?.selection = view.selectedRange()
        }
    }

    func makeCoordinator() -> Coordinator { Coordinator() }

    func makeNSView(context: Context) -> NSScrollView {
        let scroll = NSScrollView()
        scroll.drawsBackground = false
        scroll.hasVerticalScroller = true
        scroll.autohidesScrollers = true
        let view = MessageTextView(usingTextLayoutManager: false)
        view.drawsBackground = false
        view.isRichText = false
        view.allowsUndo = true
        view.isAutomaticQuoteSubstitutionEnabled = false
        view.isAutomaticDashSubstitutionEnabled = false
        view.isAutomaticTextReplacementEnabled = false
        view.font = NSFont(name: "DM Sans", size: 15) ?? .systemFont(ofSize: 15)
        view.textContainerInset = .zero
        view.textContainer?.lineFragmentPadding = 0
        view.minSize = NSSize(width: 0, height: 60)
        view.maxSize = NSSize(width: CGFloat.greatestFiniteMagnitude, height: CGFloat.greatestFiniteMagnitude)
        view.isHorizontallyResizable = false
        view.isVerticallyResizable = true
        view.autoresizingMask = .width
        view.textContainer?.widthTracksTextView = true
        view.textContainer?.containerSize = NSSize(width: scroll.contentSize.width, height: .greatestFiniteMagnitude)
        view.setAccessibilityLabel("Message")
        view.setAccessibilityPlaceholderValue(MessageTextView.placeholder)
        view.setAccessibilityHelp("Return to send, Shift-Return for a new line. Type / for commands or > to quote a message.")
        view.registerForDraggedTypes([.fileURL, .string])
        view.delegate = context.coordinator
        view.focus = focus
        focus.view = view
        scroll.documentView = view
        return scroll
    }

    func sizeThatFits(_ proposal: ProposedViewSize, nsView: NSScrollView, context: Context) -> CGSize? {
        guard let width = proposal.width, width.isFinite,
              let view = nsView.documentView as? NSTextView, let font = view.font else { return nil }
        if width <= 0 { return CGSize(width: 0, height: 60) }
        // Keep three lines at rest and grow with wrapped text, including a final empty line.
        let text = position.draft + "\u{200B}"
        // Size the actual scroll viewport. A smaller SwiftUI frame alone leaves
        // the AppKit editor drawing (and intercepting clicks) over the toolbar.
        let bounds = (text as NSString).boundingRect(with: NSSize(width: width, height: maxHeight),
            options: [.usesLineFragmentOrigin, .usesFontLeading], attributes: [.font: font])
        return CGSize(width: width, height: min(maxHeight, max(60, ceil(bounds.height))))
    }

    func updateNSView(_ scroll: NSScrollView, context: Context) {
        guard let view = scroll.documentView as? MessageTextView else { return }
        view.position = position
        view.onKey = onKey
        view.isEditable = context.environment.isEnabled
        let text = position.draft, range = position.selection
        guard !view.hasMarkedText() else { return }
        context.coordinator.updating = true
        defer { context.coordinator.updating = false }
        if view.string != text {
            view.undoManager?.removeAllActions(withTarget: view)
            view.string = text
            view.needsDisplay = true
        }
        if let layout = view.layoutManager {
            layout.removeTemporaryAttribute(.foregroundColor, forCharacterRange: NSRange(location: 0, length: text.utf16.count))
            for token in commands?.highlights(text) ?? [] {
                let ink = token.skill ? NSColor.systemTeal : NSColor(Color.seaGlass)
                layout.addTemporaryAttribute(.foregroundColor, value: ink, forCharacterRange: token.range)
            }
        }
        let safe = NSMaxRange(range) <= text.utf16.count ? range : NSRange(location: text.utf16.count, length: 0)
        if view.selectedRange() != safe { view.setSelectedRange(safe); view.scrollRangeToVisible(safe) }
    }
}
