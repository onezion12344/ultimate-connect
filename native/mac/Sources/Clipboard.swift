import AppKit
import CryptoKit
import Foundation

struct ClipMark {
    var kind = ""        // "text" | "image" | "file" | ""
    var text = ""
    var pngPath = ""
    var files: [String] = []
}

final class ClipboardBridge {
    private let pb: NSPasteboard

    /// Production uses the live system pasteboard. Tests pass a named one so a
    /// protocol run never reads or writes what the owner is copying.
    init(pasteboard: NSPasteboard = .general) {
        self.pb = pasteboard
    }

    /// Only names in this namespace may be opened as test pasteboards, so an
    /// accidental flag can never point at Finder's find buffer or another
    /// system pasteboard either.
    static let testPasteboardPrefix = "ai.onezion.phoneclip.test."

    /// Whether a name may be opened as a test pasteboard. A process that was
    /// given --pasteboard must treat `false` as a hard error: silently falling
    /// back to .general would put a test run on the owner's live clipboard.
    static func isTestPasteboardName(_ name: String) -> Bool {
        !name.isEmpty
            && name.hasPrefix(testPasteboardPrefix)
            && name != NSPasteboard.general.name.rawValue
    }

    /// A named pasteboard for an isolated run, or nil when the name is not in
    /// the test namespace or is the system pasteboard.
    static func isolatedPasteboard(named name: String) -> NSPasteboard? {
        guard isTestPasteboardName(name) else { return nil }
        return NSPasteboard(name: NSPasteboard.Name(rawValue: name))
    }

    func count() -> Int { pb.changeCount }

    func read(pngPath: String) -> ClipMark {
        var m = ClipMark()
        guard let types = pb.types else { return m }
        if types.contains(NSPasteboard.PasteboardType("org.nspasteboard.ConcealedType")) {
            return m
        }
        if types.contains(.fileURL) {
            let urls = pb.readObjects(forClasses: [NSURL.self],
                                      options: [.urlReadingFileURLsOnly: true]) as? [URL] ?? []
            m.files = urls.filter { url in
                guard url.isFileURL else { return false }
                var isDir: ObjCBool = false
                return FileManager.default.fileExists(atPath: url.path, isDirectory: &isDir)
                    && !isDir.boolValue
            }.map { $0.path }
            m.kind = m.files.isEmpty ? "" : "file"
            return m
        }
        if let data = pngData() {
            do {
                try data.write(to: URL(fileURLWithPath: pngPath))
                m.kind = "image"
                m.pngPath = pngPath
            } catch {
                m.kind = ""
            }
            return m
        }
        if let s = pb.string(forType: .string) {
            m.kind = "text"
            m.text = s
        }
        return m
    }

    private func pngData() -> Data? {
        if let d = pb.data(forType: .png) { return d }
        if let tiff = pb.data(forType: .tiff), let img = NSImage(data: tiff),
           let rep = NSBitmapImageRep(data: img.tiffRepresentation ?? tiff) {
            return rep.representation(using: .png, properties: [:])
        }
        return nil
    }

    @discardableResult
    func writeText(_ s: String) -> Int {
        pb.clearContents()
        pb.setString(s, forType: .string)
        return pb.changeCount
    }

    @discardableResult
    func writeImage(path: String) -> Int? {
        guard let img = NSImage(contentsOfFile: path), let tiff = img.tiffRepresentation else {
            return nil
        }
        var png: Data?
        if let rep = NSBitmapImageRep(data: tiff) {
            png = rep.representation(using: .png, properties: [:])
        }
        pb.clearContents()
        pb.declareTypes([.png, .tiff], owner: nil)
        if let png { pb.setData(png, forType: .png) }
        pb.setData(tiff, forType: .tiff)
        return pb.changeCount
    }

    @discardableResult
    func writeFiles(_ paths: [String]) -> Int? {
        guard !paths.isEmpty else { return nil }
        pb.clearContents()
        pb.writeObjects(paths.map { URL(fileURLWithPath: $0) as NSURL })
        return pb.changeCount
    }

    static func signature(_ m: ClipMark) -> String {
        switch m.kind {
        case "text":
            return "t:" + hash(m.text.data(using: .utf8) ?? Data())
        case "image":
            return "i:" + hash((try? Data(contentsOf: URL(fileURLWithPath: m.pngPath))) ?? Data())
        case "file":
            // A constant signature would miss a second copy of a different file.
            var s = ""
            for p in m.files {
                let a = try? FileManager.default.attributesOfItem(atPath: p)
                let size = (a?[.size] as? NSNumber)?.int64Value ?? 0
                let mtime = (a?[.modificationDate] as? Date)?.timeIntervalSince1970 ?? 0
                s += "\(p)|\(size)|\(mtime)\n"
            }
            return "f:" + hash(Data(s.utf8))
        default:
            return ""
        }
    }

    static func hash(_ data: Data) -> String {
        SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
    }
}

/// Test-only CLI (`--pasteboard-cli <name> <command>`) used by
/// tests/server_test.py. It drives a named pasteboard through the same
/// ClipboardBridge the daemon uses, so an isolated protocol run can seed and
/// inspect clipboard state without touching the live system pasteboard.
enum ClipboardTestCLI {
    static func run(arguments args: [String]) -> Int32? {
        guard let i = args.firstIndex(of: "--pasteboard-cli") else { return nil }
        guard i + 2 < args.count else {
            return usage("--pasteboard-cli <name> "
                + "read-text|write-text|read-image|write-image|name|general-name|clear")
        }
        let name = args[i + 1]
        guard let pb = ClipboardBridge.isolatedPasteboard(named: name) else {
            return usage("refusing pasteboard \(name.debugDescription): "
                + "only \(ClipboardBridge.testPasteboardPrefix)… names are test targets")
        }
        let command = args[i + 2]
        let value = i + 3 < args.count ? args[i + 3] : nil
        switch command {
        case "name":
            FileHandle.standardOutput.write(Data((pb.name.rawValue + "\n").utf8))
            return 0
        case "general-name":
            FileHandle.standardOutput.write(Data((NSPasteboard.general.name.rawValue + "\n").utf8))
            return 0
        case "clear":
            pb.clearContents()
            return 0
        case "read-text":
            FileHandle.standardOutput.write(Data((pb.string(forType: .string) ?? "").utf8))
            return 0
        case "write-text":
            guard let value else { return usage("write-text needs a value") }
            pb.clearContents()
            guard pb.setString(value, forType: .string) else {
                return usage("the pasteboard refused the text")
            }
            return 0
        case "read-image":
            guard let value else { return usage("read-image needs an output path") }
            let mark = ClipboardBridge(pasteboard: pb).read(pngPath: value)
            FileHandle.standardOutput.write(Data(mark.kind.utf8))
            return mark.kind == "image" ? 0 : 1
        case "write-image":
            guard let value else { return usage("write-image needs an input path") }
            return ClipboardBridge(pasteboard: pb).writeImage(path: value) == nil ? 1 : 0
        default:
            return usage("unknown command \(command)")
        }
    }

    private static func usage(_ message: String) -> Int32 {
        FileHandle.standardError.write(Data(("PhoneClip: " + message + "\n").utf8))
        return 2
    }
}

/// Small floating confirmation card in the top-right corner.
final class Toast {
    private static var current: NSPanel?

    static func show(_ title: String, _ detail: String) {
        DispatchQueue.main.async {
            current?.close()
            guard let screen = NSScreen.main else { return }
            let w: CGFloat = 340, h: CGFloat = 76, margin: CGFloat = 14
            let frame = NSRect(x: screen.visibleFrame.maxX - w - margin,
                               y: screen.visibleFrame.maxY - h - margin,
                               width: w, height: h)
            let panel = NSPanel(contentRect: frame,
                                styleMask: [.borderless, .nonactivatingPanel],
                                backing: .buffered, defer: false)
            panel.level = .statusBar
            panel.isOpaque = false
            panel.backgroundColor = .clear
            panel.hasShadow = true
            panel.ignoresMouseEvents = true
            panel.collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary, .stationary]

            let effect = NSVisualEffectView(frame: NSRect(origin: .zero, size: frame.size))
            effect.material = .hudWindow
            effect.blendingMode = .behindWindow
            effect.state = .active
            effect.wantsLayer = true
            effect.layer?.cornerRadius = 14
            effect.layer?.masksToBounds = true

            let icon = NSTextField(labelWithString: "📋")
            icon.font = NSFont.systemFont(ofSize: 22)
            icon.frame = NSRect(x: 16, y: 24, width: 32, height: 30)
            effect.addSubview(icon)

            let t = NSTextField(labelWithString: title)
            t.font = NSFont.systemFont(ofSize: 13, weight: .semibold)
            t.textColor = .labelColor
            t.frame = NSRect(x: 54, y: 42, width: w - 70, height: 18)
            effect.addSubview(t)

            let d = NSTextField(labelWithString: detail)
            d.font = NSFont.systemFont(ofSize: 11)
            d.textColor = .secondaryLabelColor
            d.lineBreakMode = .byTruncatingMiddle
            d.frame = NSRect(x: 54, y: 22, width: w - 70, height: 16)
            effect.addSubview(d)

            panel.contentView = effect
            panel.alphaValue = 0
            panel.orderFrontRegardless()
            current = panel

            NSAnimationContext.runAnimationGroup { ctx in
                ctx.duration = 0.12
                panel.animator().alphaValue = 1
            }
            DispatchQueue.main.asyncAfter(deadline: .now() + 1.7) {
                NSAnimationContext.runAnimationGroup({ ctx in
                    ctx.duration = 0.28
                    panel.animator().alphaValue = 0
                }, completionHandler: {
                    panel.close()
                    if current === panel { current = nil }
                })
            }
        }
    }
}
