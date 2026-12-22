import SwiftUI

// Day/night inks from the site. Keep system selection, focus and text colors in controls.
extension Color {
    init(rgb: Int) {
        self.init(red: Double(rgb >> 16) / 255, green: Double(rgb >> 8 & 255) / 255, blue: Double(rgb & 255) / 255)
    }

    private static func ink(day: Int, night: Int) -> Color {
        Color(nsColor: NSColor(name: nil) { appearance in
            NSColor(Color(rgb: appearance.bestMatch(from: [.aqua, .darkAqua]) == .darkAqua ? night : day))
        })
    }

    static let seaGlass = ink(day: 0x277be3, night: 0x81d8d0)
    static let sane = ink(day: 0x047b58, night: 0x05b07d)
    static let slop = ink(day: 0xbc2854, night: 0xff7482)
    static let readingSurface = ink(day: 0xf8fafb, night: 0x181b1b)
}

@MainActor enum BrandAssets {
    static func image(_ name: String, extension suffix: String = "png") -> NSImage? {
        Bundle.main.url(forResource: name, withExtension: suffix).flatMap(NSImage.init(contentsOf:))
    }

    static let buoy = image("logo-white")
    static let night = image("logomark-white")
    static let day = image("logomark-black")
    static let water = image("ascii-waves", extension: "webp")
    static let icon = image("sos_buoy")

    // The website's hero uses locally available faces, not a downloaded web font.
    static let heroFace: String? = {
        let manager = NSFontManager.shared
        for family in ["Bembo", "Palatino Linotype", "Book Antiqua", "Georgia"] {
            if let face = manager.font(withFamily: family, traits: [], weight: 5, size: 36) {
                return face.fontName
            }
        }
        return nil
    }()
}

extension Text {
    @MainActor func heroTitle(_ size: CGFloat = 19) -> some View {
        let face = BrandAssets.heroFace.map { Font.custom($0, size: size) } ?? .system(size: size, design: .serif)
        return font(face).tracking(-0.043 * size).accessibilityAddTraits(.isHeader)
    }
}

struct Wordmark: View {
    @Environment(\.colorScheme) private var scheme
    var width: CGFloat = 66

    var body: some View {
        if let mark = scheme == .dark ? BrandAssets.night : BrandAssets.day {
            Image(nsImage: mark).resizable().interpolation(.high).scaledToFit().frame(width: width).accessibilityLabel("SOS")
        } else { Text("SOS").bold() }
    }
}

struct Buoy: View {
    @Environment(\.colorScheme) private var scheme
    let size: CGFloat

    var body: some View {
        if let logo = BrandAssets.buoy {
            Image(nsImage: logo).resizable().interpolation(.high).scaledToFit().frame(width: size, height: size)
                .background {
                    if scheme == .light { Circle().stroke(Color.primary.opacity(0.65), lineWidth: 1) }
                }.accessibilityHidden(true)
        }
    }
}

struct PanelTitle: View {
    let title: String
    init(_ title: String) { self.title = title }

    var body: some View {
        HStack(spacing: 8) {
            Buoy(size: 23)
            Text(verbatim: title).heroTitle()
        }
    }
}

// Borderless icon buttons otherwise hit-test only the symbol, sometimes just a few pixels high.
struct ActionIcon: LabelStyle {
    func makeBody(configuration: Configuration) -> some View {
        Label(configuration).labelStyle(.iconOnly)
            .frame(width: 24, height: 24).contentShape(Rectangle())
    }
}

struct TrashButton: View {
    let title: String
    let action: () -> Void
    @State private var hovering = false
    @Environment(\.isEnabled) private var enabled

    var body: some View {
        Button(role: .destructive, action: action) {
            Label(title, systemImage: "trash").labelStyle(.iconOnly).frame(width: 28, height: 28)
                .foregroundStyle(Color.slop).background(Color.slop.opacity(hovering && enabled ? 0.22 : 0.14),
                                                        in: RoundedRectangle(cornerRadius: 8))
                .contentShape(Rectangle())
        }.buttonStyle(.plain).help(title).accessibilityLabel(title).onHover { hovering = $0 }
    }
}

struct SiteSky: View {
    @Environment(\.colorScheme) private var scheme

    var body: some View {
        let sky = scheme == .dark ? [0x151b22, 0x1d2c36, 0x263d44, 0x181b1b] : [0xa9d5f1, 0xd1e6f2, 0xe7f1f5, 0xc7e0ef]
        LinearGradient(stops: zip(sky, [0.0, 0.52, 0.73, 1.0]).map { .init(color: Color(rgb: $0), location: $1) },
                       startPoint: .top, endPoint: .bottom)
    }
}

// The web status sheets have 10 columns and 20 rows. Keep just the resting
// frame in the native sidebar instead of animating every offscreen session.
struct Signal: View {
    enum Kind: String, CaseIterable {
        case unread = "session_anchor", waiting = "session_hand", success = "job_success", failure = "job_torn"
    }
    static let frames: [Kind: CGImage] = Dictionary(uniqueKeysWithValues: Kind.allCases.compactMap { kind in
        guard let sheet = BrandAssets.image(kind.rawValue)?.cgImage(forProposedRect: nil, context: nil, hints: nil),
              let frame = sheet.cropping(to: CGRect(x: 0, y: 0, width: sheet.width / 10, height: sheet.height / 20)) else { return nil }
        return (kind, frame)
    })
    let kind: Kind
    init(_ kind: Kind) { self.kind = kind }

    var body: some View {
        if let frame = Self.frames[kind] {
            Image(decorative: frame, scale: 2).renderingMode(.template).resizable().scaledToFit()
                .frame(width: 20, height: 20)
        }
    }
}
