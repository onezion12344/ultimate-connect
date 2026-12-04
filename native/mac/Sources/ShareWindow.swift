import AppKit
import UniformTypeIdentifiers

/// A small drag-and-drop window: drop files (or pick them) and push them to the
/// phone over the existing LAN/Tailscale channel. The phone decides where the
/// files land: clipboard, Download/ZionConnect or Documents/ZionConnect.
final class ShareWindowController: NSWindowController {
    private let server: PhoneClipServer
    private var status: NSTextField!
    private var drop: ShareDropView!

    init(server: PhoneClipServer) {
        self.server = server
        let w = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 420, height: 300),
                         styleMask: [.titled, .closable], backing: .buffered, defer: false)
        w.title = "分享到手机"
        w.center()
        w.isReleasedWhenClosed = false
        super.init(window: w)
        build()
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) is not used") }

    private func build() {
        guard let w = window, let content = w.contentView else { return }

        drop = ShareDropView(frame: NSRect(x: 20, y: 84, width: 380, height: 190))
        drop.onFiles = { [weak self] urls in self?.send(urls) }
        content.addSubview(drop)

        let pick = NSButton(title: "选择文件…", target: self, action: #selector(pickFiles))
        pick.frame = NSRect(x: 20, y: 44, width: 110, height: 28)
        content.addSubview(pick)

        status = NSTextField(labelWithString: "文件会存到手机「接收文件保存到」设置的位置")
        status.font = NSFont.systemFont(ofSize: 11)
        status.textColor = .secondaryLabelColor
        status.lineBreakMode = .byTruncatingTail
        status.frame = NSRect(x: 142, y: 50, width: 258, height: 16)
        content.addSubview(status)
    }

    @objc private func pickFiles() {
        guard let w = window else { return }
        let panel = NSOpenPanel()
        panel.canChooseFiles = true
        panel.canChooseDirectories = false
        panel.allowsMultipleSelection = true
        panel.prompt = "发送"
        panel.beginSheetModal(for: w) { [weak self] response in
            guard response == .OK else { return }
            self?.send(panel.urls)
        }
    }

    private func send(_ urls: [URL]) {
        guard !urls.isEmpty else { return }
        status.stringValue = "正在发送 \(urls.count) 个文件…"
        server.pushFiles(urls.map { $0.path }) { [weak self] n, text in
            self?.status.stringValue = text
            if n > 0 { Notifier.show("分享到手机", text, category: "clip") }
        }
    }
}

/// Accepts Finder drags; draws a dashed drop target.
final class ShareDropView: NSView {
    var onFiles: (([URL]) -> Void)?
    private var hot = false { didSet { needsDisplay = true } }
    private let hint = NSTextField(labelWithString: "拖放文件到这里")

    override init(frame: NSRect) {
        super.init(frame: frame)
        registerForDraggedTypes([.fileURL])
        hint.font = NSFont.systemFont(ofSize: 15)
        hint.textColor = .secondaryLabelColor
        hint.alignment = .center
        hint.frame = NSRect(x: 0, y: (frame.height - 22) / 2, width: frame.width, height: 22)
        hint.autoresizingMask = [.width, .minYMargin, .maxYMargin]
        addSubview(hint)
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) is not used") }

    override func draggingEntered(_ sender: NSDraggingInfo) -> NSDragOperation {
        hot = true
        return .copy
    }

    override func draggingExited(_ sender: NSDraggingInfo?) { hot = false }

    override func performDragOperation(_ sender: NSDraggingInfo) -> Bool {
        hot = false
        guard let urls = sender.draggingPasteboard.readObjects(
                forClasses: [NSURL.self],
                options: [.urlReadingFileURLsOnly: true]) as? [URL] else { return false }
        let files = urls.filter {
            (try? $0.resourceValues(forKeys: [.isRegularFileKey]))?.isRegularFile == true
        }
        guard !files.isEmpty else { return false }
        onFiles?(files)
        return true
    }

    override func draw(_ dirtyRect: NSRect) {
        let r = bounds.insetBy(dx: 1, dy: 1)
        let path = NSBezierPath(roundedRect: r, xRadius: 12, yRadius: 12)
        path.lineWidth = 1.5
        let dash: [CGFloat] = [6, 4]
        path.setLineDash(dash, count: dash.count, phase: 0)
        (hot ? NSColor.controlAccentColor : NSColor.separatorColor).setStroke()
        path.stroke()
    }
}
