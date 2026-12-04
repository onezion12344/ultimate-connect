import AppKit
import Darwin

/// Test-only launch overrides for an isolated protocol run: a named pasteboard
/// plus private file, picture and log destinations inside the throwaway root.
/// Production launches none of these flags, so every default is unchanged.
struct TestOptions {
    var pasteboard: NSPasteboard = .general
    var filesDir: String?
    var picturesDir: String?
    var logPath: String?
    var isolatedRoot: String?
    /// Validated --port for isolated mode; nil outside it (the delegate keeps
    /// its existing parsing for production runs).
    var port: Int?
    var isolated: Bool { isolatedRoot != nil }

    init(arguments args: [String]) {
        // The launch parser only understands space-separated flags. An equals
        // form (--isolated-root=/tmp/x) would be invisible to it and could slip
        // an intended test launch into normal startup, so refuse every test
        // launch flag in that form before anything else.
        let launchFlags = ["--isolated-root", "--pasteboard", "--files-dir",
                           "--pictures-dir", "--log-path"]
        for arg in args {
            for flag in launchFlags where arg.hasPrefix(flag + "=") {
                isolatedLaunchFailure(
                    "\(flag)= syntax is not supported; pass the value separately")
            }
        }

        /// Absent flag -> nil. Present but repeated, valueless, or followed by
        /// another flag -> exit 2. Every isolated flag goes through this, so no
        /// malformed invocation can silently fall back to a default.
        func uniqueValue(_ flag: String) -> String? {
            let hits = args.indices.filter { args[$0] == flag }
            guard !hits.isEmpty else { return nil }
            guard hits.count == 1 else {
                isolatedLaunchFailure("\(flag) may be given only once")
            }
            let i = hits[0]
            guard i + 1 < args.count, !args[i + 1].hasPrefix("--") else {
                isolatedLaunchFailure("\(flag) needs a value")
            }
            return args[i + 1]
        }

        // These flags exist only for the isolated protocol run. Without
        // --isolated-root they would redirect real writes, attach a named
        // pasteboard to the live config, or let --port fall through to the
        // config value. Refuse all of them outright.
        let testOnlyFlags = ["--pasteboard", "--files-dir", "--pictures-dir", "--log-path"]
        if !args.contains("--isolated-root") {
            if let flag = testOnlyFlags.first(where: { args.contains($0) }) {
                isolatedLaunchFailure("\(flag) requires --isolated-root")
            }
            return
        }

        // Fail closed: isolated mode supplies every throwaway-instance flag
        // itself. Missing or malformed values exit; nothing falls back to
        // the live config directory, config port, or general pasteboard.
        guard args.contains("--allow-multi") else {
            isolatedLaunchFailure("--isolated-root requires --allow-multi")
        }
        guard let rawRoot = uniqueValue("--isolated-root") else {
            isolatedLaunchFailure("--isolated-root needs a value")
        }
        guard let rawPort = uniqueValue("--port"),
              let validatedPort = IsolatedMode.validatedPort(rawPort) else {
            isolatedLaunchFailure(
                "--isolated-root requires --port in \(IsolatedMode.portRange), "
                    + "not \(IsolatedMode.productionPort)")
        }
        guard IsolatedMode.isPrivateTempRoot(rawRoot) else {
            isolatedLaunchFailure(
                "--isolated-root must be an owner-only directory under \(NSTemporaryDirectory())")
        }
        guard let root = IsolatedMode.canonical(rawRoot) else {
            isolatedLaunchFailure("--isolated-root cannot be resolved")
        }
        guard let rawDir = uniqueValue("--dir"),
              IsolatedMode.canonical(rawDir) == root else {
            isolatedLaunchFailure("--dir must equal --isolated-root")
        }
        guard let name = uniqueValue("--pasteboard"),
              ClipboardBridge.isTestPasteboardName(name) else {
            isolatedLaunchFailure(
                "--isolated-root requires --pasteboard \(ClipboardBridge.testPasteboardPrefix)…")
        }
        let files = uniqueValue("--files-dir") ?? root + "/files"
        let pictures = uniqueValue("--pictures-dir") ?? root + "/pictures"
        let log = uniqueValue("--log-path") ?? root + "/requests.log"
        guard IsolatedMode.fixturePathsAreDistinct([files, pictures, log], root: root) else {
            isolatedLaunchFailure(
                "every fixture dir and the request log must be distinct children of --isolated-root")
        }
        isolatedRoot = root
        port = validatedPort
        pasteboard = NSPasteboard(name: NSPasteboard.Name(rawValue: name))
        filesDir = files
        picturesDir = pictures
        logPath = log
    }
}

private func isolatedLaunchFailure(_ message: String) -> Never {
    FileHandle.standardError.write(Data(("PhoneClip: " + message + "\n").utf8))
    exit(2)
}

final class AppDelegate: NSObject, NSApplicationDelegate, NSMenuDelegate {
    /// Test-only launch overrides, parsed before the app starts. Production
    /// leaves every field at its default.
    var testOptions = TestOptions(arguments: [])
    private var server: PhoneClipServer!
    private var statusItem: NSStatusItem!
    private var prefsWindow: NSWindow?
    private var browser: PhoneBrowserController?
    private var shareWindow: ShareWindowController?
    private var portField: NSTextField!
    private var tokenField: NSTextField!
    private var autostartButton: NSButton!
    private var autostartStatus: NSTextField!
    private var transcriptStatus: NSTextField!
    private var notificationsDenied = false

    func applicationDidFinishLaunching(_ notification: Notification) {
        // Isolated runs never touch the notification center or its fallback UI.
        Notifier.start(isolated: testOptions.isolated)
        let args = ProcessInfo.processInfo.arguments
        let dir = testOptions.isolatedRoot
            ?? value(after: "--dir", in: args)
            ?? NSHomeDirectory() + "/Library/Application Support/PhoneClip"
        var portOverride = testOptions.port
        if portOverride == nil, let p = value(after: "--port", in: args) {
            portOverride = Int(p)
        }

        guard let server = PhoneClipServer(rootDir: dir, portOverride: portOverride,
                                           pasteboard: testOptions.pasteboard,
                                           filesDirOverride: testOptions.filesDir,
                                           picturesDirOverride: testOptions.picturesDir,
                                           logPathOverride: testOptions.logPath,
                                           isolatedRoot: testOptions.isolatedRoot) else {
            FileHandle.standardError.write(Data(
                "PhoneClip: isolated fixture rejected its root or config\n".utf8))
            exit(2)
        }
        self.server = server
        server.onStateChange = { [weak self] in self?.refreshMenu() }
        server.start()

        // No status item in an isolated run: nothing appears in the menu bar
        // and no window can be opened while the protocol tests execute.
        guard !testOptions.isolated else { return }
        statusItem = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)
        if let button = statusItem.button {
            button.image = NSImage(systemSymbolName: "doc.on.clipboard",
                                   accessibilityDescription: "OneZion Connect")
            button.image?.isTemplate = true
            button.toolTip = "OneZion Connect"
        }
        let menu = NSMenu()
        menu.delegate = self
        statusItem.menu = menu
        populateMenu(menu)
    }

    func applicationWillTerminate(_ notification: Notification) {
        server?.stop()
    }

    private func value(after flag: String, in args: [String]) -> String? {
        guard let i = args.firstIndex(of: flag), i + 1 < args.count else { return nil }
        return args[i + 1]
    }

    // MARK: menu

    func menuNeedsUpdate(_ menu: NSMenu) {
        guard !testOptions.isolated, menu === statusItem?.menu else { return }
        populateMenu(menu)
    }

    private func refreshMenu() {
        guard !testOptions.isolated else { return }
        if let menu = statusItem?.menu { populateMenu(menu) }
    }

    private func populateMenu(_ menu: NSMenu) {
        guard let server else { return }
        menu.removeAllItems()
        let state = server.running ? "运行中" : "已停止"
        let title = NSMenuItem(title: "OneZion Connect · \(state) · :\(server.config.port)",
                               action: nil, keyEquivalent: "")
        title.isEnabled = false
        menu.addItem(title)

        if !server.lastError.isEmpty {
            let err = NSMenuItem(title: server.lastError, action: nil, keyEquivalent: "")
            err.isEnabled = false
            menu.addItem(err)
        }

        menu.addItem(.separator())
        let header = NSMenuItem(title: "设备", action: nil, keyEquivalent: "")
        header.isEnabled = false
        menu.addItem(header)
        let now = Int64(Date().timeIntervalSince1970)
        for d in server.deviceList().prefix(8) {
            let name = d["name"] as? String ?? "?"
            let kind = d["kind"] as? String ?? ""
            let online = d["online"] as? Bool ?? false
            let last = d["last_seen"] as? Int64 ?? 0
            let caps = (d["caps"] as? [Any])?.compactMap { $0 as? String } ?? []
            var line = (online ? "● " : "○ ") + name + (kind == "mac" ? "（本机）" : "")
            if online {
                let labels = caps.map(Self.capLabel).joined(separator: " · ")
                if !labels.isEmpty { line += "  " + labels }
            } else {
                line += "  离线 · " + Self.ago(last, now: now)
            }
            let item = NSMenuItem(title: line, action: nil, keyEquivalent: "")
            item.isEnabled = false
            menu.addItem(item)
        }

        menu.addItem(.separator())
        add(menu, "复制服务器地址（\(server.primaryAddress()):\(server.config.port)）",
            #selector(copyAddress))
        add(menu, "复制 Token", #selector(copyToken))
        menu.addItem(.separator())
        add(menu, "打开照片文件夹", #selector(openPhotos))
        add(menu, "打开文件文件夹", #selector(openFiles))
        add(menu, "分享文件到手机…", #selector(openShare))
        add(menu, "手机文件…", #selector(openBrowser))
        add(menu, "让手机更新", #selector(updatePhone))
        add(menu, "索引手机相册（本机 AI）", #selector(indexAlbum))
        add(menu, "打开转录文件夹", #selector(openTranscripts))
        add(menu, "打开 Wiki 数据文件夹", #selector(openWikiFeed))
        add(menu, "启用系统通知…", #selector(enableNotifications))
        if notificationsDenied {
            let hint = NSMenuItem(title: "系统通知已关闭 · 在 系统设置 → 通知 → OneZion Connect 中开启",
                                  action: nil, keyEquivalent: "")
            hint.isEnabled = false
            menu.addItem(hint)
        }
        menu.addItem(.separator())
        add(menu, "偏好设置…", #selector(openPrefs))
        add(menu, "重启服务", #selector(restart))
        menu.addItem(.separator())
        add(menu, "退出 OneZion Connect", #selector(quit))
    }

    private static func capLabel(_ cap: String) -> String {
        switch cap {
        case "clipboard": return "剪贴板"
        case "photos": return "照片"
        case "files": return "文件"
        case "transcribe": return "转写"
        case "compress": return "压缩"
        case "inference": return "推理"
        case "index": return "索引"
        case "album": return "相册"
        case "adb": return "ADB"
        case "vpn": return "VPN"
        default: return cap
        }
    }

    private static func ago(_ epoch: Int64, now: Int64) -> String {
        let s = max(0, now - epoch)
        if s < 60 { return "刚刚" }
        if s < 3600 { return "\(s / 60) 分钟前" }
        if s < 86400 { return "\(s / 3600) 小时前" }
        return "\(s / 86400) 天前"
    }

    private func add(_ menu: NSMenu, _ title: String, _ action: Selector) {
        let item = NSMenuItem(title: title, action: action, keyEquivalent: "")
        item.target = self
        menu.addItem(item)
    }

    @objc private func copyAddress() {
        copy("http://\(server.primaryAddress()):\(server.config.port)")
    }

    @objc private func copyToken() {
        copy(server.config.token)
    }

    private func copy(_ s: String) {
        NSPasteboard.general.clearContents()
        NSPasteboard.general.setString(s, forType: .string)
        // The copied value may be the pairing token; never put it in Notification Center.
        Notifier.show("已复制到剪贴板", "可直接粘贴", category: "clip")
    }

    @objc private func openPhotos() {
        NSWorkspace.shared.open(URL(fileURLWithPath: NSHomeDirectory() + "/Pictures/PhoneClip"))
    }

    @objc private func openFiles() {
        NSWorkspace.shared.open(URL(fileURLWithPath: NSHomeDirectory() + "/Downloads/PhoneClip"))
    }

    @objc private func openBrowser() {
        if browser == nil { browser = PhoneBrowserController(server: server) }
        browser?.show()
    }

    @objc private func openShare() {
        if shareWindow == nil { shareWindow = ShareWindowController(server: server) }
        shareWindow?.showWindow(nil)
        NSApp.activate(ignoringOtherApps: true)
    }

    @objc private func indexAlbum() {
        server.indexAlbum()
        Notifier.show("相册索引", "正在从手机取缩略图，索引在后台进行")
    }

    @objc private func updatePhone() {
        Notifier.show("手机更新", "已请求；手机会下载并弹出安装确认", category: "update")
        server.updatePhone { res in
            let ok = res["ok"] as? Bool ?? false
            if ok, res["upToDate"] as? Bool == true {
                Notifier.show("手机更新", "已是最新版本 "
                    + ((res["installed"] as? String) ?? ""), category: "update")
            } else if ok {
                Notifier.show("手机更新", "已下载 " + ((res["version"] as? String) ?? "")
                    + "，请在手机上确认安装", category: "update")
            } else {
                Notifier.show("手机更新", "失败："
                    + ((res["error"] as? String) ?? "timeout"), category: "update")
            }
        }
    }

    @objc private func openTranscripts() {
        let dir = NSHomeDirectory() + "/Documents/PhoneClip/Transcripts"
        try? FileManager.default.createDirectory(atPath: dir, withIntermediateDirectories: true)
        NSWorkspace.shared.open(URL(fileURLWithPath: dir))
    }

    // MARK: wiki feed

    @objc private func openWikiFeed() {
        let dir = server.rootDir + "/wiki"
        try? FileManager.default.createDirectory(atPath: dir, withIntermediateDirectories: true)
        NSWorkspace.shared.open(URL(fileURLWithPath: dir))
    }

    @objc private func enableNotifications() {
        Notifier.requestAuthorization { [weak self] authorized in
            self?.notificationsDenied = !authorized
        }
    }

    @objc private func restart() {
        server.start()
        Notifier.show("OneZion Connect", "服务已重启")
    }

    @objc private func quit() {
        NSApp.terminate(nil)
    }

    // MARK: preferences

    @objc private func openPrefs() {
        if prefsWindow == nil { buildPrefs() }
        NSApp.activate(ignoringOtherApps: true)
        prefsWindow?.makeKeyAndOrderFront(nil)
    }

    private func buildPrefs() {
        let w = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 400, height: 250),
                         styleMask: [.titled, .closable], backing: .buffered, defer: false)
        let ver = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? "?"
        w.title = "OneZion Connect 设置 · v\(ver)"
        w.center()
        w.isReleasedWhenClosed = false
        let v = NSView(frame: NSRect(x: 0, y: 0, width: 400, height: 250))

        let portLabel = NSTextField(labelWithString: "端口")
        portLabel.frame = NSRect(x: 24, y: 200, width: 60, height: 20)
        v.addSubview(portLabel)

        portField = NSTextField(frame: NSRect(x: 100, y: 196, width: 270, height: 24))
        portField.stringValue = "\(server.config.port)"
        v.addSubview(portField)

        let tokenLabel = NSTextField(labelWithString: "Token")
        tokenLabel.frame = NSRect(x: 24, y: 160, width: 60, height: 20)
        v.addSubview(tokenLabel)

        tokenField = NSTextField(frame: NSRect(x: 100, y: 156, width: 270, height: 24))
        tokenField.stringValue = server.config.token
        tokenField.font = NSFont.monospacedSystemFont(ofSize: 11, weight: .regular)
        v.addSubview(tokenField)

        let regen = NSButton(title: "重新生成 Token", target: self, action: #selector(regenToken))
        regen.frame = NSRect(x: 100, y: 120, width: 150, height: 26)
        v.addSubview(regen)

        autostartButton = NSButton(title: "启用开机启动", target: self,
                                   action: #selector(toggleAutostart))
        autostartButton.frame = NSRect(x: 24, y: 78, width: 140, height: 28)
        v.addSubview(autostartButton)

        autostartStatus = NSTextField(labelWithString: "")
        autostartStatus.font = NSFont.systemFont(ofSize: 11)
        autostartStatus.textColor = .secondaryLabelColor
        autostartStatus.frame = NSRect(x: 176, y: 84, width: 200, height: 18)
        v.addSubview(autostartStatus)

        let tButton = NSButton(title: "选择转录文件夹…", target: self,
                               action: #selector(chooseTranscriptDir))
        tButton.frame = NSRect(x: 24, y: 46, width: 140, height: 26)
        v.addSubview(tButton)

        transcriptStatus = NSTextField(labelWithString: server.transcriptDir)
        transcriptStatus.font = NSFont.systemFont(ofSize: 10)
        transcriptStatus.textColor = .secondaryLabelColor
        transcriptStatus.lineBreakMode = .byTruncatingMiddle
        transcriptStatus.frame = NSRect(x: 176, y: 50, width: 200, height: 16)
        v.addSubview(transcriptStatus)

        let save = NSButton(title: "保存并重启", target: self, action: #selector(savePrefs))
        save.keyEquivalent = "\r"
        save.frame = NSRect(x: 246, y: 20, width: 124, height: 30)
        v.addSubview(save)

        let cancel = NSButton(title: "取消", target: self, action: #selector(closePrefs))
        cancel.frame = NSRect(x: 166, y: 20, width: 70, height: 30)
        v.addSubview(cancel)

        w.contentView = v
        prefsWindow = w
        updateAutostart()
    }

    private var autostartPath: String {
        NSHomeDirectory() + "/Library/LaunchAgents/ai.onezion.phoneclip.mac.plist"
    }

    private var autostartInstalled: Bool {
        FileManager.default.fileExists(atPath: autostartPath)
    }

    @objc private func toggleAutostart() {
        if autostartInstalled {
            // never bootout: that would terminate this very session
            try? FileManager.default.removeItem(atPath: autostartPath)
            Notifier.show("开机自启", "已停用（本次运行继续）")
        } else if let exe = Bundle.main.executablePath {
            let plist = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" "
                + "\"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n"
                + "<plist version=\"1.0\"><dict>\n"
                + "<key>Label</key><string>ai.onezion.phoneclip.mac</string>\n"
                + "<key>ProgramArguments</key><array><string>\(exe)</string></array>\n"
                + "<key>RunAtLoad</key><true/>\n"
                + "<key>KeepAlive</key><true/>\n"
                + "<key>LimitLoadToSessionType</key><string>Aqua</string>\n"
                + "<key>StandardOutPath</key><string>/tmp/phoneclip-app.log</string>\n"
                + "<key>StandardErrorPath</key><string>/tmp/phoneclip-app.log</string>\n"
                + "</dict></plist>\n"
            do {
                try plist.write(toFile: autostartPath, atomically: true, encoding: .utf8)
                Notifier.show("开机自启", "已启用（下次登录生效）")
            } catch {
                Notifier.show("开机自启", "写入失败：\(error.localizedDescription)")
            }
        }
        updateAutostart()
    }

    private func updateAutostart() {
        autostartButton?.title = autostartInstalled ? "停用开机启动" : "启用开机启动"
        autostartStatus?.stringValue = autostartInstalled ? "当前：已启用" : "当前：未启用"
    }

    @objc private func chooseTranscriptDir() {
        let panel = NSOpenPanel()
        panel.canChooseFiles = false
        panel.canChooseDirectories = true
        panel.canCreateDirectories = true
        panel.directoryURL = URL(fileURLWithPath: server.transcriptDir)
        panel.prompt = "选择"
        panel.begin { [weak self] response in
            guard let self, response == .OK, let url = panel.url else { return }
            self.server.setTranscriptDir(url.path)
            self.transcriptStatus.stringValue = url.path
            Notifier.show("转录文件夹", url.path)
        }
    }

    @objc private func regenToken() {
        tokenField.stringValue = UUID().uuidString
            .replacingOccurrences(of: "-", with: "").lowercased()
    }

    @objc private func savePrefs() {
        var port = Int(portField.stringValue) ?? server.config.port
        if port < 1 || port > 65535 { port = server.config.port }
        let token = tokenField.stringValue.trimmingCharacters(in: .whitespaces)
        if token.isEmpty {
            Notifier.show("设置", "Token 不能为空")
            return
        }
        server.update(port: port, token: token)
        closePrefs()
    }

    @objc private func closePrefs() {
        prefsWindow?.orderOut(nil)
    }
}

// Test-only clipboard CLI: drive a named pasteboard and exit without starting
// the app, so the protocol harness never needs pbpaste/pbcopy or AppleScript.
if let code = ClipboardTestCLI.run(arguments: CommandLine.arguments) {
    exit(code)
}

if let i = CommandLine.arguments.firstIndex(of: "--adb-test") {
    let args = CommandLine.arguments
    guard i + 4 < args.count,
          let connectPort = Int(args[i + 2]),
          let pairPort = Int(args[i + 3]),
          (1...65535).contains(connectPort),
          (1...65535).contains(pairPort) else {
        FileHandle.standardError.write(Data(
            "usage: PhoneClip --adb-test <host> <connectPort> <pairPort> <code>\n".utf8))
        exit(2)
    }
    let host = args[i + 1]
    let code = args[i + 4]
    let paired = AdbRunner.pair(host: host, port: pairPort, code: code)
    print("PAIR \(paired.status) \(paired.output)")
    let connected = AdbRunner.connect(host: host, port: connectPort)
    print("CONNECT \(connected.status) \(connected.output)")
    exit(paired.ok && connected.ok ? 0 : 1)
}

if let i = CommandLine.arguments.firstIndex(of: "--wiki-feed-test") {
    let args = CommandLine.arguments
    guard i + 1 < args.count else {
        FileHandle.standardError.write(Data("usage: PhoneClip --wiki-feed-test <dir>\n".utf8))
        exit(2)
    }
    exit(WikiFeed.selftest(dir: args[i + 1]) ? 0 : 1)
}

// Parse test overrides before NSApplication starts. A malformed --pasteboard
// exits here instead of silently running against the live clipboard.
let testOptions = TestOptions(arguments: CommandLine.arguments)

let allowMulti = CommandLine.arguments.contains("--allow-multi")
if !allowMulti {
    // NSRunningApplication misses processes started by exec/launchd; flock is reliable.
    let lockPath = NSTemporaryDirectory() + "ai.onezion.phoneclip.mac.lock"
    let fd = open(lockPath, O_CREAT | O_RDWR, 0o600)
    if fd < 0 || flock(fd, LOCK_EX | LOCK_NB) != 0 {
        exit(0)
    }
    // fd stays open for the lifetime of the process
}

let app = NSApplication.shared
let delegate = AppDelegate()
delegate.testOptions = testOptions
app.delegate = delegate
app.setActivationPolicy(testOptions.isolated ? .prohibited : .accessory)
app.run()
