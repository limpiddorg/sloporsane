import AppKit
import SwiftUI
import Testing
@testable import SOS

@MainActor @Test func loadsBundledArtworkWithoutNetworkAccess() throws {
    for image in [BrandAssets.day, BrandAssets.night, BrandAssets.buoy, BrandAssets.icon, BrandAssets.water] {
        let asset = try #require(image)
        #expect(asset.isValid)
    }
    #expect(Signal.frames.count == Signal.Kind.allCases.count)
    for frame in Signal.frames.values {
        #expect(frame.width == frame.height && frame.width >= 40)
    }
    #expect(NSFont(name: "DM Sans", size: 15) != nil)
}

@MainActor @Test func heroTitlesUseTheSiteSerifInCompactLayouts() throws {
    let families = ["Bembo", "Palatino Linotype", "Book Antiqua", "Georgia"]
    let available = NSFontManager.shared.availableFontFamilies
    if let expected = families.first(where: { available.contains($0) }) {
        let name = try #require(BrandAssets.heroFace)
        let font = try #require(NSFont(name: name, size: 36))
        #expect(font.familyName == expected)
        #expect(!font.fontDescriptor.symbolicTraits.contains(.bold))
    }
    let title = ImageRenderer(content: Text("Temporary chat").heroTitle(24))
    let image = try #require(title.nsImage)
    #expect(image.size.width > 0 && image.size.width <= 272)
}

@MainActor @Test func asciiWaterChangesWithTimeAndAppearance() throws {
    func frame(at time: Double, night: Bool) throws -> Data {
        let context = try #require(CGContext(data: nil, width: 320, height: 116, bitsPerComponent: 8,
                                           bytesPerRow: 0, space: CGColorSpaceCreateDeviceRGB(),
                                           bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue))
        ASCIISea.draw(in: context, size: CGSize(width: 320, height: 116), night: night, time: time)
        return try #require(context.makeImage()?.dataProvider?.data) as Data
    }
    let start = try frame(at: 1.5, night: true)
    let later = try frame(at: 2.5, night: true)
    let daylight = try frame(at: 1.5, night: false)
    #expect(start != later)
    #expect(start != daylight)
    let replay = try frame(at: 1.5, night: true)
    #expect(start == replay)
}
