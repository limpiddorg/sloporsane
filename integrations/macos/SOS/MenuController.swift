import SwiftUI

@MainActor
final class MenuController: NSObject, NSPopoverDelegate {
    static var keepRunning: Bool { MenuSettings.shared.options.keepRunning }

    private let model: WorkspaceModel
    private let perform: (MenuAction) -> Void
    private var item: NSStatusItem?
    private var shortcut = MenuShortcut.off
    private let popover = NSPopover()
    private lazy var alerts = NotificationAlerts { [weak self] id in
        guard let self else { return }
        // Never trust a stale notification to identify a session on the newly selected daemon.
        let event = MenuActivity(self.model).attention.first { $0.id == id }
        self.choose(event?.action ?? .show)
    }

    init(model: WorkspaceModel, perform: @escaping (MenuAction) -> Void) {
        self.model = model
        self.perform = perform
        super.init()
        popover.behavior = .transient
        popover.delegate = self
        observe()
    }

    private func observe() {
        let (options, events, percent) = withObservationTracking {
            (MenuSettings.shared.options, MenuActivity(model), model.quota.percent)
        } onChange: { [weak self] in
            Task { @MainActor in self?.observe() }
        }
        let count = events.attention.count
        NSApp.dockTile.badgeLabel = options.dockBadge && count > 0 ? String(count) : nil
        alerts.update(events.attention, options: options)
        let next = options.visible ? options.shortcut : .off
        if next != shortcut {
            shortcut = next
            MenuSettings.shared.conflict = !next.register { [weak self] in self?.toggle() }
        }
        guard options.visible else {
            popover.performClose(nil)
            if let item { NSStatusBar.system.removeStatusItem(item) }
            item = nil
            return
        }
        if item == nil {
            item = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)
            item?.button?.target = self
            item?.button?.action = #selector(toggle)
        }
        guard let button = item?.button else { return }
        button.image = Self.buoy(ring: options.style == .ring ? percent : nil)
        button.title = Self.title(options.style, count: count, percent: percent)
        button.imagePosition = button.title.isEmpty ? .imageOnly : .imageLeading
        let quota = percent.map { " · \($0)% remaining" } ?? ""
        let description = "SOS · \(count) need attention · \(events.running.count) running\(quota)"
        button.setAccessibilityLabel(description)
        button.toolTip = description
    }

    static func title(_ style: BuoyStyle, count: Int, percent: Int?) -> String {
        switch style {
        case .icon: ""
        case .count: String(count)
        case .percent: percent.map { "\($0)%" } ?? "–"
        case .ring: percent == nil ? "–" : ""
        }
    }

    private static func buoy(ring: Int?) -> NSImage {
        let buoy = BrandAssets.buoy
        return NSImage(size: NSSize(width: 20, height: 20), flipped: false) { rect in
            let inset: CGFloat = ring == nil ? 1 : 3.5
            buoy?.draw(in: rect.insetBy(dx: inset, dy: inset))
            if let ring {
                let track = NSBezierPath(ovalIn: rect.insetBy(dx: 1, dy: 1))
                track.lineWidth = 2
                NSColor.secondaryLabelColor.setStroke()
                track.stroke()
                if ring > 0 {
                    let path = NSBezierPath()
                    path.appendArc(withCenter: NSPoint(x: rect.midX, y: rect.midY), radius: 9,
                                   startAngle: 90, endAngle: 90 - 3.6 * CGFloat(ring), clockwise: true)
                    path.lineWidth = 2
                    NSColor.systemTeal.setStroke()
                    path.stroke()
                }
            }
            return true
        }
    }

    @objc private func toggle() {
        if popover.isShown { popover.performClose(nil); return }
        guard let button = item?.button else { return }
        model.catalog.refresh()
        if !model.flows.ready { model.flows.refresh() }
        NSApp.activate()
        let panel = MenuPanel(model: model, perform: { [weak self] in self?.choose($0) },
                              close: { [weak self] in self?.popover.performClose(nil) })
        popover.contentViewController = NSHostingController(rootView: panel)
        popover.show(relativeTo: button.bounds, of: button, preferredEdge: .minY)
        popover.contentViewController?.view.window?.makeKey()
    }

    private func choose(_ action: MenuAction) {
        popover.performClose(nil)
        NSApp.activate()
        perform(action)
    }

    func popoverDidClose(_ notification: Notification) {
        // Drop the hosted view so elapsed time and quota countdowns cannot tick while hidden.
        popover.contentViewController = nil
    }
}
