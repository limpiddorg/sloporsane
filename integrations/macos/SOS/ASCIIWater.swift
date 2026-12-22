import SwiftUI

struct ASCIIWater: View {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.scenePhase) private var phase
    @Environment(\.colorScheme) private var scheme

    var body: some View {
        Group {
            if reduceMotion, let texture = BrandAssets.water {
                GeometryReader { proxy in
                    let width = max(1600, proxy.size.width)
                    Image(nsImage: texture).resizable().frame(width: width, height: width / 4)
                        .frame(width: proxy.size.width, height: proxy.size.height, alignment: .top).clipped()
                }
            } else {
                SeaCanvas(active: phase == .active && !reduceMotion, night: scheme == .dark)
            }
        }.accessibilityHidden(true).allowsHitTesting(false)
    }
}

// Redraw the water alone, without invalidating the surrounding SwiftUI controls.
private struct SeaCanvas: NSViewRepresentable {
    let active: Bool
    let night: Bool

    func makeNSView(context: Context) -> Surface { Surface() }

    func updateNSView(_ view: Surface, context: Context) {
        if view.night != night { view.night = night; view.needsDisplay = true }
        view.active = active
        view.updateClock()
    }

    final class Surface: NSView {
        var active = false
        var night = false
        private var clock: Timer?
        private var time = 1.5

        override func viewDidMoveToWindow() {
            super.viewDidMoveToWindow()
            let center = NotificationCenter.default
            let event = NSWindow.didChangeOcclusionStateNotification
            center.removeObserver(self, name: event, object: nil)
            if let window { center.addObserver(self, selector: #selector(updateClock), name: event, object: window) }
            updateClock()
        }

        override func viewDidHide() { super.viewDidHide(); updateClock() }
        override func viewDidUnhide() { super.viewDidUnhide(); updateClock() }

        @objc func updateClock() {
            guard active, !isHiddenOrHasHiddenAncestor, window?.occlusionState.contains(.visible) == true else {
                clock?.invalidate()
                clock = nil
                return
            }
            guard clock == nil else { return }
            clock = Timer.scheduledTimer(withTimeInterval: 1.0 / 12, repeats: true) { [weak self] timer in
                guard let self else { timer.invalidate(); return }
                MainActor.assumeIsolated {
                    self.time += 1.0 / 12
                    self.needsDisplay = true
                }
            }
        }

        override func draw(_ dirtyRect: NSRect) {
            guard let context = NSGraphicsContext.current?.cgContext else { return }
            ASCIISea.draw(in: context, size: bounds.size, night: night, time: time)
        }
    }
}

// The site's fixed grid and wave equations, as in web/frontend/src/lib/workspace-sea.ts.
// A swell changes the ink and glyph density, never the positions of the characters.
@MainActor enum ASCIISea {
    private static let day = [0x194a91, 0x2062bd, 0x277be3, 0x559cee].map { NSColor(Color(rgb: $0)).cgColor }
    private static let night = [0x254368, 0x2e527d, 0x3a6494, 0x4c7bac].map { NSColor(Color(rgb: $0)).cgColor }
    private static let pitch = 20.0 / 1.2
    private static let font = NSFont(name: "Andale Mono", size: pitch) ?? .monospacedSystemFont(ofSize: pitch, weight: .regular)
    // Ordered by measured Andale Mono ink coverage in a 12 × 20 cell.
    private static let ramp = Array(#"_.',-:;!+^><\/ir|=*l()?c[]}{tv7f1sxFuny2C53oehakE4qpdbA69Dg80B&%"#.utf16)
    private static let glyphs = glyphs(for: ramp)
    private static let crests = glyphs(for: ramp.filter { !"=_-".utf16.contains($0) })

    private static func glyphs(for characters: [UniChar]) -> [CGGlyph] {
        var result = [CGGlyph](repeating: 0, count: characters.count)
        CTFontGetGlyphsForCharacters(font, characters, &result, result.count)
        return result
    }

    private static let density: [[Double]] = {
        let syntax = Array(#"{}[]()<>=+-*/\:;.,!?&|%^_0123456789abcdefABCDEF"#.utf16)
        let code = ["constagent={ready:true,id:0x2A};", "if(input.ok){sos.pause();}else{run();}",
                    "letnext=queue[i+1]??null;", "async()=>({ok:true,value:42});", "for(i=0;i<64;i++){tick(i);}",
                    "try{check(a!==b&&n>=0);}catch(e){retry(e);}", "data=[0,1,2,4,8,16];",
                    "path.split('/').filter(Boolean);", "flags=(a|b)^0xff;bits>>=1;"]
        func noise(_ x: Int, _ y: Int) -> Double {
            let n = sin(Double(x) * 127.1 + Double(y) * 311.7) * 43758.5453
            return n - floor(n)
        }
        return (30..<54).map { row in
            let line = Array(code[row % code.count].utf16)
            let start = Int(noise(0, row) * Double(line.count))
            return (0..<160).map { column in
                let char = noise(column, row) < 0.25 ? syntax[Int(noise(column + 67, row + 19) * Double(syntax.count))]
                                                    : line[(column + start) % line.count]
                return Double(ramp.firstIndex(of: char) ?? 0) / Double(ramp.count - 1)
            }
        }
    }()

    private struct Ink {
        var glyphs: [CGGlyph] = []
        var positions: [CGPoint] = []
        var blocks: [CGRect] = []
    }

    static func draw(in context: CGContext, size: CGSize, night: Bool, time: Double) {
        let colors = night ? Self.night : day
        let scale = max(1, size.width / 1600)
        let columns = min(160, Int(ceil(size.width / scale / 10)))
        let rows = min(density.count, Int(ceil(size.height / pitch)))
        let offset = (160 - columns) / 2
        let horizon = (0..<columns).map { column -> Int in
            let x = (Double(column + offset) + 0.5) / 160 * 18 - 9
            let wave = sin(x * 0.78 + time * 0.48) * 0.72 + sin(x * 0.31 - time * 0.33) * 0.42
            return 1 + Int(wave.rounded())
        }
        context.saveGState()
        defer { context.restoreGState() }
        context.scaleBy(x: scale, y: 1)
        context.textMatrix = .identity
        for row in 0..<rows {
            let y = size.height - (Double(row + 1) * pitch).rounded()
            let height = size.height - (Double(row) * pitch).rounded() - y
            let r = Double(row + 30) / 1.2
            var inks = [Ink](repeating: Ink(), count: colors.count)
            for column in 0..<columns where row >= horizon[column] {
                let c = Double(column + offset) / 1.2
                let swell = sin(c * 0.10 - r * 0.52 + time * 0.70) + 0.5 * sin(c * 0.045 + r * 0.76 - time * 0.42)
                let level = min(1, max(0, density[row][column + offset] + swell * 0.075))
                let tone = Int((swell + 1.5) / 3 * 3.95)
                let crest = row == horizon[column]
                let choices = crest ? crests : glyphs
                let x = Double(column * 10)
                inks[tone].glyphs.append(choices[Int((level * Double(choices.count - 1)).rounded())])
                inks[tone].positions.append(CGPoint(x: x, y: y + 3))
                if !crest { inks[tone].blocks.append(CGRect(x: x, y: y, width: 10, height: height)) }
            }
            // Batch the grid by tone so each row takes at most four text draws.
            for (color, ink) in zip(colors, inks) where !ink.glyphs.isEmpty {
                context.setFillColor(color)
                if !ink.blocks.isEmpty {
                    context.setAlpha(0.5 * Double(row) / Double(rows - 1))
                    context.fill(ink.blocks)
                    context.setAlpha(1)
                }
                CTFontDrawGlyphs(font, ink.glyphs, ink.positions, ink.glyphs.count, context)
            }
        }
    }
}
