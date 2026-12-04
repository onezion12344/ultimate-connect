// DEPRECATED (2026-12-03): unreachable. The menu item that opened this window
// was removed when Patrol's wiki writer was retired; the wiki reads WikiFeed.
// The file remains only so the retiral patch stays small; delete it with the
// Patrol core in the next cleanup.
import AppKit

/// Focused settings for the opt-in daily patrol: on/off, the hour it may run,
/// the wiki folder it may append to, and the photo folder it scans. Nothing here
/// creates a folder or enables the feature on its own; saving only records the
/// choice, and an empty wiki means "not configured".
final class PatrolSettingsWindowController: NSWindowController {
    private let server: PhoneClipServer
    private var enabledSwitch: NSButton!
    private var hourField: NSTextField!
    private var wikiField: NSTextField!
    private var photosField: NSTextField!
    private var statusLabel: NSTextField!

    init(server: PhoneClipServer) {
        self.server = server
        let w = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 520, height: 300),
                         styleMask: [.titled, .closable],
                         backing: .buffered, defer: false)
        w.title = "每日巡逻设置"
        w.center()
        w.isReleasedWhenClosed = false
        super.init(window: w)
        build()
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) is not used") }

    private func label(_ s: String, _ y: CGFloat) -> NSTextField {
        let l = NSTextField(labelWithString: s)
        l.frame = NSRect(x: 20, y: y, width: 130, height: 20)
        return l
    }

    private func build() {
        guard let v = window?.contentView else { return }

        enabledSwitch = NSButton(checkboxWithTitle: "每天自动巡逻（写入 wiki 的 inbox.md）",
                                 target: nil, action: nil)
        enabledSwitch.frame = NSRect(x: 20, y: 252, width: 320, height: 20)
        enabledSwitch.state = (server.config.patrol_enabled ?? false) ? .on : .off
        v.addSubview(enabledSwitch)

        v.addSubview(label("几点之后（0-23）", 218))
        hourField = NSTextField(frame: NSRect(x: 160, y: 214, width: 80, height: 24))
        hourField.stringValue = String(server.config.patrol_hour ?? 22)
        v.addSubview(hourField)

        v.addSubview(label("Wiki 目录", 180))
        wikiField = NSTextField(frame: NSRect(x: 160, y: 176, width: 270, height: 24))
        wikiField.stringValue = server.config.wiki_dir ?? ""
        wikiField.placeholderString = "…/personal-wiki/vault"
        v.addSubview(wikiField)
        let pickWiki = NSButton(title: "选择…", target: self, action: #selector(pickWiki))
        pickWiki.frame = NSRect(x: 436, y: 174, width: 64, height: 28)
        v.addSubview(pickWiki)

        v.addSubview(label("照片目录", 142))
        photosField = NSTextField(frame: NSRect(x: 160, y: 138, width: 340, height: 24))
        photosField.stringValue = server.config.patrol_photos_dir ?? ""
        photosField.placeholderString = NSHomeDirectory() + "/Pictures/PhoneClip"
        v.addSubview(photosField)

        statusLabel = NSTextField(labelWithString: "只追加 inbox.md 的管理块；不写入其他文件。")
        statusLabel.font = NSFont.systemFont(ofSize: 11)
        statusLabel.textColor = .secondaryLabelColor
        statusLabel.frame = NSRect(x: 20, y: 96, width: 480, height: 32)
        statusLabel.lineBreakMode = .byTruncatingTail
        v.addSubview(statusLabel)

        let cancel = NSButton(title: "取消", target: self, action: #selector(cancelTapped))
        cancel.frame = NSRect(x: 286, y: 46, width: 100, height: 30)
        v.addSubview(cancel)

        let save = NSButton(title: "保存", target: self, action: #selector(saveTapped))
        save.keyEquivalent = "\r"
        save.frame = NSRect(x: 396, y: 46, width: 104, height: 30)
        v.addSubview(save)

        window?.initialFirstResponder = wikiField
    }

    func show() {
        NSApp.activate(ignoringOtherApps: true)
        window?.makeKeyAndOrderFront(nil)
    }

    @objc private func pickWiki() {
        let panel = NSOpenPanel()
        panel.canChooseFiles = false
        panel.canChooseDirectories = true
        panel.canCreateDirectories = false
        panel.allowsMultipleSelection = false
        panel.prompt = "选择"
        let current = wikiField.stringValue
        if !current.isEmpty {
            panel.directoryURL = URL(fileURLWithPath: current)
        }
        panel.begin { [weak self] response in
            guard let self, response == .OK, let url = panel.url else { return }
            self.wikiField.stringValue = url.path
        }
    }

    @objc private func cancelTapped() {
        window?.orderOut(nil)
    }

    @objc private func saveTapped() {
        let wiki = wikiField.stringValue.trimmingCharacters(in: .whitespaces)
        let enabled = enabledSwitch.state == .on
        if enabled && wiki.isEmpty {
            // No feature enablement without a configured destination.
            enabledSwitch.state = .off
            statusLabel.stringValue = "先选择 Wiki 目录，才能启用每日自动巡逻。"
            return
        }
        let hour = min(max(Int(hourField.stringValue) ?? 22, 0), 23)
        server.updatePatrol(enabled: enabled, hour: hour, wikiDir: wiki,
                            photosDir: photosField.stringValue
                                .trimmingCharacters(in: .whitespaces))
        statusLabel.stringValue = "已保存。"
        if enabled {
            Notifier.show("每日巡逻", "已启用 · 每天 " + String(hour) + " 点后", category: "patrol")
        } else {
            Notifier.show("每日巡逻", "已关闭", category: "patrol")
        }
        window?.orderOut(nil)
    }
}
