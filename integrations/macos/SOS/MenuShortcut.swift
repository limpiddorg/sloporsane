import Carbon.HIToolbox

enum MenuShortcut: String, Codable, CaseIterable {
    case off = "Off"
    case space = "Control-Option-Command-Space"
    case s = "Control-Option-Command-S"
    case b = "Control-Option-Command-B"

    private var code: Int? {
        switch self {
        case .off: nil
        case .space: kVK_Space
        case .s: kVK_ANSI_S
        case .b: kVK_ANSI_B
        }
    }

    // Register just the selected combination. No event tap or Input Monitoring access.
    @MainActor private static var handler: EventHandlerRef?
    @MainActor private static var registration: EventHotKeyRef?
    @MainActor private static var toggle: (() -> Void)?
    private static let signature: UInt32 = 0x534F534D // SOSM

    @MainActor func register(toggle: @escaping () -> Void) -> Bool {
        if let old = Self.registration {
            UnregisterEventHotKey(old)
            Self.registration = nil
        }
        Self.toggle = nil
        guard let code else { return true }
        if Self.handler == nil {
            var spec = EventTypeSpec(eventClass: OSType(kEventClassKeyboard), eventKind: UInt32(kEventHotKeyPressed))
            let status = InstallEventHandler(GetApplicationEventTarget(), { _, event, _ in
                var key = EventHotKeyID()
                guard GetEventParameter(event, EventParamName(kEventParamDirectObject), EventParamType(typeEventHotKeyID),
                                        nil, MemoryLayout<EventHotKeyID>.size, nil, &key) == noErr,
                      key.signature == MenuShortcut.signature else { return OSStatus(eventNotHandledErr) }
                Task { @MainActor in MenuShortcut.toggle?() }
                return noErr
            }, 1, &spec, nil, &Self.handler)
            guard status == noErr else { return false }
        }
        let key = EventHotKeyID(signature: Self.signature, id: UInt32(code))
        let modifiers = UInt32(controlKey | optionKey | cmdKey)
        guard RegisterEventHotKey(UInt32(code), modifiers, key, GetApplicationEventTarget(),
                                  UInt32(kEventHotKeyExclusive), &Self.registration) == noErr else { return false }
        Self.toggle = toggle
        return true
    }
}
