import AppKit
import Foundation
import Network

struct PhoneClipConfig: Codable {
    var token: String
    var port: Int
    var listen_ip: String?
    var notify: Bool?
    var sound: Bool?
    var transcript_dir: String?
    /// Upstream for the phone's transcription relay. The owner's Magpie
    /// gateway listens on loopback only; the route re-validates this value on
    /// every request and refuses anything but loopback http or any https.
    var asr_upstream: String?
    // Retired (2026-12-03): Patrol no longer writes the wiki; the fields stay
    // decodable so an existing config.json keeps loading. The wiki reads
    // WikiFeed instead. WikiFeed has no owner-facing settings.
    var patrol_enabled: Bool?
    var patrol_hour: Int?
    var wiki_dir: String?
    var patrol_photos_dir: String?
}

struct HTTPRequest {
    let method: String
    let target: String
    let headers: [String: String]
    let body: Data

    var path: String {
        target.split(separator: "?", maxSplits: 1).first.map(String.init) ?? target
    }

    var query: [String: String] {
        var out: [String: String] = [:]
        guard let q = target.split(separator: "?", maxSplits: 1).dropFirst().first else { return out }
        for pair in q.split(separator: "&") {
            let kv = pair.split(separator: "=", maxSplits: 1)
            if kv.count == 2, let v = String(kv[1]).removingPercentEncoding {
                out[String(kv[0])] = v
            } else if kv.count == 1 {
                out[String(kv[0])] = ""
            }
        }
        return out
    }
}

enum HTTPParser {
    /// The largest body the shared reader will ever buffer. A declared
    /// Content-Length above this is treated as a malformed request.
    static let maxBodyBytes = 220 << 20

    struct Head {
        let method: String
        let target: String
        let headers: [String: String]
        /// Header names that arrived more than once with different values.
        let conflicting: Set<String>
    }

    enum BodyLength {
        case absent
        case value(Int)
        case invalid
    }

    /// Request line and headers as soon as the header block is complete, even
    /// when the body has not arrived. The ASR route uses this to refuse an
    /// oversized declared body before the shared reader buffers it.
    static func head(_ data: Data) -> Head? {
        guard let sep = data.range(of: Data("\r\n\r\n".utf8)) else { return nil }
        let text = String(decoding: data[..<sep.lowerBound], as: UTF8.self)
        var lines = text.components(separatedBy: "\r\n")
        guard !lines.isEmpty else { return nil }
        let first = lines.removeFirst().split(separator: " ")
        guard first.count >= 2 else { return nil }

        var headers: [String: String] = [:]
        var conflicting: Set<String> = []
        for line in lines {
            guard let idx = line.firstIndex(of: ":") else { continue }
            let key = line[..<idx].lowercased()
            let val = line[line.index(after: idx)...].trimmingCharacters(in: .whitespaces)
            if let existing = headers[key], existing != val {
                conflicting.insert(key)
            }
            headers[key] = val
        }
        return Head(method: String(first[0]), target: String(first[1]),
                    headers: headers, conflicting: conflicting)
    }

    /// Strict Content-Length. Only ASCII digits (no sign, no whitespace) that
    /// fit in Int and stay within `cap` are accepted; repeats must agree.
    /// Everything else is `invalid`, and the reader answers 400 instead of
    /// guessing at a body length (a negative value would trap prefix()).
    static func bodyLength(_ h: Head, cap: Int) -> BodyLength {
        guard let raw = h.headers["content-length"] else { return .absent }
        if h.conflicting.contains("content-length") { return .invalid }
        guard !raw.isEmpty else { return .invalid }
        for scalar in raw.unicodeScalars where !(scalar >= "0" && scalar <= "9") {
            return .invalid
        }
        guard let n = Int(raw), n >= 0, n <= cap else { return .invalid }
        return .value(n)
    }

    enum ParseOutcome {
        case request(HTTPRequest)
        /// The header block is complete but the body has not fully arrived.
        case incomplete
        /// The request is malformed; the reader answers 400 and closes.
        case invalid
    }

    static func parse(_ data: Data, head h: Head) -> ParseOutcome {
        guard let sep = data.range(of: Data("\r\n\r\n".utf8)) else { return .incomplete }
        let rest = data[sep.upperBound...]
        if let te = h.headers["transfer-encoding"], te.lowercased().contains("chunked") {
            switch decodeChunked(Data(rest)) {
            case .complete(let body):
                return .request(HTTPRequest(method: h.method, target: h.target,
                                            headers: h.headers, body: body))
            case .incomplete:
                return .incomplete
            case .invalid:
                return .invalid
            }
        }
        switch bodyLength(h, cap: maxBodyBytes) {
        case .absent:
            return .request(HTTPRequest(method: h.method, target: h.target,
                                        headers: h.headers, body: Data()))
        case .value(let len):
            guard rest.count >= len else { return .incomplete }
            return .request(HTTPRequest(method: h.method, target: h.target,
                                        headers: h.headers, body: Data(rest.prefix(len))))
        case .invalid:
            // The reader answers 400 before parse() is reached; .invalid keeps
            // a future caller from ever computing a bad prefix.
            return .invalid
        }
    }

    private enum ChunkedBody {
        case complete(Data)
        case incomplete
        case invalid
    }

    /// Strict chunked-body decoder. The size line must be ASCII hex digits
    /// (an optional `;ext` is ignored) terminated by CRLF; signs, whitespace
    /// and values that overflow Int are invalid. Each chunk's data must be
    /// followed by CRLF, and the decoded total must stay within the reader's
    /// body cap. `incomplete` means the bytes so far are a valid prefix and
    /// more may arrive; `invalid` is answered with 400. Nothing here traps.
    private static func decodeChunked(_ data: Data) -> ChunkedBody {
        var out = Data()
        var i = data.startIndex
        while true {
            guard let lf = data[i...].firstIndex(of: 0x0A) else { return .incomplete }
            guard lf > i, data[data.index(before: lf)] == 0x0D else { return .invalid }
            guard let size = chunkSize(data[i..<data.index(before: lf)]) else { return .invalid }
            i = data.index(after: lf)
            if size == 0 { return .complete(out) }
            guard size <= maxBodyBytes - out.count else { return .invalid }
            guard data.distance(from: i, to: data.endIndex) >= size else { return .incomplete }
            let end = data.index(i, offsetBy: size)
            out.append(data[i..<end])
            i = end
            // Every chunk's data is framed by a trailing CRLF; anything else
            // would desynchronize the next size line.
            guard data.distance(from: i, to: data.endIndex) >= 2 else { return .incomplete }
            guard data[i] == 0x0D,
                  data[data.index(after: i)] == 0x0A else { return .invalid }
            i = data.index(i, offsetBy: 2)
        }
    }

    /// Chunk-size line prefix: ASCII hex digits only, no sign, no whitespace.
    /// A `;` starts a chunk extension, which is ignored. Nil on any other
    /// byte (including non-ASCII) or on Int overflow.
    private static func chunkSize(_ line: Data.SubSequence) -> Int? {
        var value = 0
        var sawDigit = false
        for b in line {
            if b == 0x3B { break }  // ';' — chunk extension starts here
            let digit: Int
            switch b {
            case 0x30...0x39: digit = Int(b - 0x30)
            case 0x41...0x46: digit = Int(b - 0x41) + 10
            case 0x61...0x66: digit = Int(b - 0x61) + 10
            default: return nil
            }
            guard value <= (Int.max - digit) / 16 else { return nil }
            value = value * 16 + digit
            sawDigit = true
        }
        return sawDigit ? value : nil
    }
}

/// Refuses every ASR upstream redirect. URLSession's default would re-send the
/// phone's audio body to the Location host, which the allowlist never vetted;
/// answering nil here makes the 3xx the task's final response instead.
private final class AsrRedirectBlocker: NSObject, URLSessionTaskDelegate {
    func urlSession(_ session: URLSession, task: URLSessionTask,
                    willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest,
                    completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}

final class PhoneClipServer {
    let rootDir: String
    let photosDir: String
    let filesDir: String
    /// Where /v1/photo lands. A test run overrides it into its own fixture.
    let picturesDir: String
    let album: AlbumIndex
    /// Stable local feed for the personal wiki; the only wiki writer.
    let wikiFeed: WikiFeed
    let devices: DeviceRegistry
    let cacheDir: String
    /// Request log. Production keeps /tmp/phoneclip-requests.log; a test run
    /// points it inside its fixture so it cannot read or append to the real log.
    let logPath: String
    /// Non-nil only for `--isolated-root`: forces loopback-only binding, keeps
    /// every derived/config path under the root, and forbids notification UI.
    let isolatedRoot: String?
    let bridge: ClipboardBridge

    // MARK: asr relay

    /// Loopback-only default: the owner's Magpie gateway. Overridable with
    /// `asr_upstream` in config.json; the route re-validates it per request.
    private static let defaultAsrUpstream = "http://127.0.0.1:3425/v1/audio/transcriptions"
    /// Matches the phone's 60–90 s WAV chunks (~3 MB each); anything larger is
    /// refused before an upstream socket opens.
    private static let asrMaxBody = 25 << 20
    private static let asrMaxInFlight = 3
    /// One ephemeral session for upstream calls: no cookies or cache, no
    /// waiting for connectivity (a dead upstream must surface as a 502, not a
    /// hidden retry loop past the 120 s budget), and no redirect following.
    private static let asrSession: URLSession = {
        let cfg = URLSessionConfiguration.ephemeral
        cfg.timeoutIntervalForRequest = 120
        cfg.timeoutIntervalForResource = 125
        cfg.waitsForConnectivity = false
        cfg.requestCachePolicy = .reloadIgnoringLocalCacheData
        return URLSession(configuration: cfg, delegate: AsrRedirectBlocker(),
                          delegateQueue: nil)
    }()
    /// Relays currently waiting on an upstream reply. Touched only on `queue`,
    /// so the cap needs no extra lock and the 4th request is refused at once.
    private var asrInFlight = 0

    private let queue = DispatchQueue(label: "ai.onezion.phoneclip.server")
    private var listener: NWListener?
    private var timer: DispatchSourceTimer?
    private let cfgLock = NSLock()
    private var _config = PhoneClipConfig(token: "", port: 47411)
    var config: PhoneClipConfig {
        get { cfgLock.lock(); defer { cfgLock.unlock() }; return _config }
        set { cfgLock.lock(); _config = newValue; cfgLock.unlock() }
    }
    private(set) var running = false
    private(set) var lastError = ""

    private var rev: Int64 = 0
    private var kind = ""
    private var text = ""
    private var imagePath = ""
    private var filePaths: [String] = []
    private var ignoreCount = 0
    private var lastCount = -1
    private var lastSig = ""

    private struct Batch {
        var paths: [String?]
        var total: Int
        var got: Int
    }
    private var batches: [String: Batch] = [:]

    private struct Waiter {
        let conn: NWConnection
        let since: Int64
        /// Poller identity from ?dev= on the long-poll; drives command targeting.
        let dev: String
        let timeout: DispatchWorkItem?
    }
    private var waiters: [UUID: Waiter] = [:]

    /// One parked `GET /v1/presence?wait=N` request.
    private struct PresenceWaiter {
        let conn: NWConnection
        /// Device whose presence the caller waits on.
        let dev: String
        /// State the caller wants to be woken from: "busy" waits for idle.
        let forState: String
        let start: DispatchTime
        let timeout: DispatchWorkItem
    }
    private var presenceWaiters: [UUID: PresenceWaiter] = [:]

    private struct PendingCommand {
        let id: String
        let op: String
        let path: String
        let argv: [String]?
        /// op=push: [{name,size,url}] the phone downloads from /v1/push/file.
        let files: [[String: Any]]?
        /// Device id this command is for; nil/empty = any poller may take it.
        let target: String?
        let completion: ([String: Any]) -> Void
        let timeout: DispatchWorkItem

        /// A command may be answered by a poller reporting this dev.
        func matches(dev: String) -> Bool {
            guard let t = target, !t.isEmpty else { return true }
            return dev == t
        }
    }
    private var commands: [PendingCommand] = []
    private var inFlight: [String: PendingCommand] = [:]

    var onStateChange: (() -> Void)?

    // MARK: sidecar

    /// Ask the phone to walk a folder and upload thumbnails for local indexing.
    func indexAlbum(path: String = "/sdcard/DCIM/Camera", dev: String? = nil) {
        listPhone(path: path, dev: dev) { _ in }
        enqueue(op: "album", path: path, target: dev) { [weak self] res in
            self?.logLine("album: index \(path) → \(res)")
        }
    }

    /// Sidecar probes must survive a cold phone: right after an APK reinstall the
    /// first polls are 15–30 s apart (app start + tunnel handshake), which is
    /// longer than the generic 5 s x 4 budget. list/get are read-only, so give
    /// them 15 s x 7 arms (~105 s). Side-effecting ops keep their own budgets.
    func listPhone(path: String, dev: String? = nil,
                   completion: @escaping ([String: Any]) -> Void) {
        queue.async { self.enqueue(op: "list", path: path, wait: 15, retries: 6,
                                   target: dev, completion: completion) }
    }

    func fetchPhone(path: String, dev: String? = nil,
                    completion: @escaping ([String: Any]) -> Void) {
        queue.async { self.enqueue(op: "get", path: path, wait: 15, retries: 6,
                                   target: dev, completion: completion) }
    }

    /// Run one allowlisted argv on the phone with its shell identity (Shizuku).
    /// No retries: exec can have side effects and must run at most once.
    func execPhone(_ argv: [String], timeout: TimeInterval = 25, dev: String? = nil,
                   completion: @escaping ([String: Any]) -> Void) {
        queue.async {
            self.enqueue(op: "exec", path: "", argv: argv, wait: timeout,
                         retries: 0, target: dev, completion: completion)
        }
    }

    /// Ask the phone to fetch the staged APK and submit the install session.
    /// No retries: a resend would download the same APK twice.
    func updatePhone(dev: String? = nil, completion: @escaping ([String: Any]) -> Void) {
        queue.async {
            self.enqueue(op: "update", path: "", wait: 600, retries: 0, target: dev) { res in
                DispatchQueue.main.async { completion(res) }
            }
        }
    }

    /// Stage Mac files and hand them to the phone (op=push). The phone saves them to
    /// its configured destination: clipboard, Download/ZionConnect or Documents/ZionConnect.
    /// Staging and copying run off the server queue; only the enqueue touches it.
    func pushFiles(_ paths: [String], dev: String? = nil,
                   completion: @escaping (Int, String) -> Void) {
        DispatchQueue.global(qos: .userInitiated).async {
            let id = UUID().uuidString
            let dir = self.rootDir + "/push/" + id
            var entries: [[String: Any]] = []
            var total: Int64 = 0
            do {
                try FileManager.default.createDirectory(atPath: dir,
                                                        withIntermediateDirectories: true)
                for (i, p) in paths.enumerated() {
                    let attrs = try FileManager.default.attributesOfItem(atPath: p)
                    let size = (attrs[.size] as? NSNumber)?.int64Value ?? 0
                    guard size > 0, size <= (200 << 20),
                          total + size <= (500 << 20) else { continue }
                    let name = (p as NSString).lastPathComponent
                    try FileManager.default.copyItem(atPath: p, toPath: dir + "/\(i)-" + name)
                    total += size
                    entries.append(["name": name, "size": size,
                                    "url": "/v1/push/file?id=\(id)&i=\(i)"])
                }
                guard !entries.isEmpty else {
                    try? FileManager.default.removeItem(atPath: dir)
                    DispatchQueue.main.async {
                        completion(0, "没有可发送的文件（单个 200 MB、整批 500 MB 上限）")
                    }
                    return
                }
                self.queue.async {
                    self.prunePushDirs()
                    // No retries: a resend would copy the same files twice.
                    self.enqueue(op: "push", path: "", files: entries,
                                 wait: 600, retries: 0, target: dev) { res in
                        try? FileManager.default.removeItem(atPath: dir)
                        let ok = res["ok"] as? Bool ?? false
                        let n = res["count"] as? Int ?? 0
                        let text = ok
                            ? "已发送 \(n) 个文件到手机"
                            : "发送失败：" + ((res["error"] as? String) ?? "timeout")
                        DispatchQueue.main.async { completion(ok ? n : 0, text) }
                    }
                }
            } catch {
                try? FileManager.default.removeItem(atPath: dir)
                DispatchQueue.main.async {
                    completion(0, "发送失败：" + error.localizedDescription)
                }
            }
        }
    }

    private func prunePushDirs() {
        let base = rootDir + "/push"
        guard let names = try? FileManager.default.contentsOfDirectory(atPath: base) else {
            return
        }
        let cutoff = Date().addingTimeInterval(-24 * 3600)
        for n in names {
            let p = base + "/" + n
            if let a = try? FileManager.default.attributesOfItem(atPath: p),
               let m = a[.modificationDate] as? Date, m < cutoff {
                try? FileManager.default.removeItem(atPath: p)
            }
        }
    }

    private func enqueue(op: String, path: String, argv: [String]? = nil,
                         files: [[String: Any]]? = nil,
                         wait: TimeInterval = 5, retries: Int = 3,
                         target targetIn: String? = nil,
                         completion: @escaping ([String: Any]) -> Void) {
        if commands.count + inFlight.count >= 16 {
            completion(["ok": false, "error": "busy"])
            return
        }
        // Commands default to the newest online phone so a second poller (say an
        // old build that would answer "unknown op") cannot hijack them. With no
        // phone online, keep the any-poller behavior.
        var target = (targetIn ?? "").trimmingCharacters(in: .whitespaces)
        if target.isEmpty {
            target = devices.newestOnlinePhoneID(
                now: Int64(Date().timeIntervalSince1970)) ?? ""
        }
        let id = UUID().uuidString
        // A poller can look "ready" while its peer is already gone, so a command may be
        // written into a dead socket; and right after an APK reinstall the phone can be
        // between polls, with no parked waiter at all. Keep the command queued for the
        // whole budget either way — if nobody is waiting at this arm, a poller that
        // arrives later takes it from `commands`. Side-effecting commands (exec, push,
        // update) pass 0 retries: a resend could run the same key press or copy twice.
        let attempts = retries
        func arm(_ n: Int) -> DispatchWorkItem {
            DispatchWorkItem { [weak self] in
                guard let self, let c = self.inFlight[id] else { return }
                if n < attempts {
                    self.inFlight.removeValue(forKey: id)
                    self.commands.removeAll { $0.id == id }
                    self.commands.insert(c, at: 0)
                    let next = arm(n + 1)
                    self.inFlight[id] = PendingCommand(id: id, op: op, path: path, argv: argv,
                                                       files: files, target: target,
                                                       completion: completion, timeout: next)
                    self.queue.asyncAfter(deadline: .now() + wait, execute: next)
                    self.logLine("sidecar: retry \(n + 1)/\(attempts) \(op) \(id.prefix(8))")
                    self.serveWaiting()
                    return
                }
                self.inFlight.removeValue(forKey: id)
                self.commands.removeAll { $0.id == id }
                c.completion(["ok": false, "error": "timeout"])
            }
        }
        let timeout = arm(0)
        inFlight[id] = PendingCommand(id: id, op: op, path: path, argv: argv, files: files,
                                      target: target.isEmpty ? nil : target,
                                      completion: completion, timeout: timeout)
        commands.append(inFlight[id]!)
        queue.asyncAfter(deadline: .now() + wait, execute: timeout)
        logLine("sidecar: queue \(op) \(id.prefix(8)) waiters=\(waiters.count)"
            + (target.isEmpty ? "" : " target=\(target)"))
        serveWaiting()
    }

    private func serveWaiting() {
        guard !commands.isEmpty else { return }
        // Deliver only to a poller whose dev matches the command's target; a
        // command aimed at another device must not be hijacked by this waiter.
        guard let (wid, w) = waiters.first(where: { w in
            w.value.conn.state == .ready
                && commands.contains { $0.matches(dev: w.value.dev) }
        }) else {
            logLine("sidecar: no waiter for \(commands.count) queued")
            return
        }
        waiters[wid] = nil
        w.timeout?.cancel()
        respondStateOrCommand(w.conn, since: w.since, dev: w.dev)
    }

    init?(rootDir: String, portOverride: Int? = nil,
          pasteboard: NSPasteboard = .general,
          filesDirOverride: String? = nil,
          picturesDirOverride: String? = nil,
          logPathOverride: String? = nil,
          isolatedRoot: String? = nil) {
        let isolated = isolatedRoot.flatMap { IsolatedMode.canonical($0) }
        var resolvedFiles = filesDirOverride ?? NSHomeDirectory() + "/Downloads/PhoneClip"
        var resolvedPictures = picturesDirOverride ?? NSHomeDirectory() + "/Pictures/PhoneClip"
        var resolvedLog = logPathOverride ?? "/tmp/phoneclip-requests.log"
        var resolvedPhotos = (rootDir as NSString).deletingLastPathComponent
        if let iso = isolated {
            // Re-check the caller's decision here as well: a future caller must
            // not be able to construct an isolated server that writes outside
            // its private root or reads the live config.
            guard IsolatedMode.isPrivateTempRoot(iso),
                  IsolatedMode.canonical(rootDir) == iso else { return nil }
            resolvedFiles = filesDirOverride ?? iso + "/files"
            resolvedPictures = picturesDirOverride ?? iso + "/pictures"
            resolvedLog = logPathOverride ?? iso + "/requests.log"
            resolvedPhotos = iso
            guard IsolatedMode.fixturePathsAreDistinct(
                [resolvedFiles, resolvedPictures, resolvedLog], root: iso) else { return nil }
        }
        self.rootDir = rootDir
        self.photosDir = resolvedPhotos
        self.filesDir = resolvedFiles
        self.picturesDir = resolvedPictures
        self.logPath = resolvedLog
        self.cacheDir = rootDir + "/cache"
        self.isolatedRoot = isolated
        self.bridge = ClipboardBridge(pasteboard: pasteboard)
        if let iso = isolated {
            // A pre-existing config symlink must not let loadConfig()/saveConfig()
            // write outside the fixture.
            guard IsolatedMode.isInside(rootDir + "/config.json", root: iso) else { return nil }
        }
        for d in [rootDir, cacheDir, photosDir, filesDir, picturesDir] {
            try? FileManager.default.createDirectory(atPath: d, withIntermediateDirectories: true)
        }
        album = AlbumIndex(rootDir: rootDir)
        wikiFeed = WikiFeed(rootDir: rootDir)
        devices = DeviceRegistry(rootDir: rootDir)
        loadConfig()
        if let iso = self.isolatedRoot {
            // Config-supplied destinations are part of the fixture too; a stale
            // or hand-edited path outside the root fails the launch instead of
            // writing to the owner's Documents/Pictures. Patrol's old wiki and
            // photo paths are decoded but unused.
            let transcript = config.transcript_dir ?? ""
            guard transcript.isEmpty || IsolatedMode.isInside(transcript, root: iso) else {
                return nil
            }
        }
        if let p = portOverride, p > 0 {
            var c = config
            c.port = p
            config = c
            saveConfig()
        }
        devices.macAddr = advertisedAddress() + ":" + String(config.port)
        // The heartbeat is the wiki's origin liveness: a stale `at` means the
        // Mac app is not running, never that the source produced nothing.
        wikiFeed.heartbeat(deviceCounts: deviceCounts())
        queue.asyncAfter(deadline: .now() + 300) { [weak self] in self?.heartbeatTick() }
    }

    private func deviceCounts() -> [String: Int] {
        let c = devices.counts()
        return ["devices": c.devices, "phones": c.phones, "phones_online": c.phonesOnline]
    }

    private func heartbeatTick() {
        queue.asyncAfter(deadline: .now() + 300) { [weak self] in self?.heartbeatTick() }
        wikiFeed.heartbeat(deviceCounts: deviceCounts())
    }

    // MARK: config

    private var configPath: String { rootDir + "/config.json" }

    private func loadConfig() {
        if let data = FileManager.default.contents(atPath: configPath),
           let c = try? JSONDecoder().decode(PhoneClipConfig.self, from: data) {
            config = c
        } else {
            let token = UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased()
            config = PhoneClipConfig(token: token, port: 47411,
                                     listen_ip: nil, notify: true, sound: false)
        }
        if config.token.isEmpty {
            var c = config
            c.token = UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased()
            config = c
        }
        saveConfig()
    }

    func saveConfig() {
        let enc = JSONEncoder()
        enc.outputFormatting = [.prettyPrinted, .sortedKeys]
        if let data = try? enc.encode(config) {
            try? data.write(to: URL(fileURLWithPath: configPath))
        }
    }

    func update(port: Int, token: String) {
        var c = config
        c.port = port
        c.token = token
        config = c
        saveConfig()
        stop()
        start()
        notifyState()
    }

    var transcriptDir: String {
        let custom = config.transcript_dir ?? ""
        if let iso = isolatedRoot {
            let candidate = custom.isEmpty ? iso + "/transcripts" : custom
            // Init already rejected an outside path; keep the fallback so a
            // runtime edit can never redirect a transcript outside the fixture.
            return IsolatedMode.isInside(candidate, root: iso) ? candidate : iso + "/transcripts"
        }
        return custom.isEmpty
            ? NSHomeDirectory() + "/Documents/PhoneClip/Transcripts"
            : custom
    }

    func setTranscriptDir(_ path: String) {
        if let iso = isolatedRoot, !path.isEmpty, !IsolatedMode.isInside(path, root: iso) {
            logLine("transcript: refused path outside isolated root")
            return
        }
        var c = config
        c.transcript_dir = path.isEmpty ? nil : path
        config = c
        saveConfig()
    }

    // MARK: patrol

    /// Deprecated 2026-12-03: retained only so the old settings window still
    /// compiles. The menu no longer exposes it; Patrol is not scheduled and its
    /// run method is retired. The wiki reads WikiFeed.
    /// Persist the patrol preferences. An empty wiki disables runs without
    /// deleting anything: opt-in means the user names the folder first.
    func updatePatrol(enabled: Bool, hour: Int, wikiDir: String, photosDir: String) {
        let wiki = wikiDir.trimmingCharacters(in: .whitespaces)
        let photos = photosDir.trimmingCharacters(in: .whitespaces)
        if let iso = isolatedRoot {
            guard (wiki.isEmpty || IsolatedMode.isInside(wiki, root: iso)),
                  (photos.isEmpty || IsolatedMode.isInside(photos, root: iso)) else {
                logLine("patrol: refused path outside isolated root")
                return
            }
        }
        var c = config
        c.patrol_enabled = enabled
        c.patrol_hour = min(max(hour, 0), 23)
        c.wiki_dir = wiki.isEmpty ? nil : wiki
        c.patrol_photos_dir = photos.isEmpty ? nil : photos
        config = c
        saveConfig()
    }

    /// Retired 2026-12-03. Patrol no longer scans or writes the wiki: the wiki
    /// reads WikiFeed, and this app is the feed's only writer. The method stays
    /// only to answer old callers honestly; it reads nothing and writes nothing.
    func runPatrol(completion: (([String: Any]) -> Void)? = nil) {
        logLine("patrol: retired (wiki reads the feed)")
        completion?(["ok": false, "error": "retired"])
    }

    func addressList() -> [String] {
        var addrs: [String] = []
        var ifaddr: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&ifaddr) == 0, let first = ifaddr else { return addrs }
        defer { freeifaddrs(ifaddr) }
        var ptr = first
        while true {
            let ifa = ptr.pointee
            if let addr = ifa.ifa_addr, addr.pointee.sa_family == UInt8(AF_INET) {
                var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
                if getnameinfo(addr, socklen_t(addr.pointee.sa_len),
                               &host, socklen_t(host.count), nil, 0, NI_NUMERICHOST) == 0 {
                    let ip = String(cString: host)
                    if ip != "127.0.0.1" && !ip.hasPrefix("169.254") {
                        addrs.append(ip)
                    }
                }
            }
            guard let next = ifa.ifa_next else { break }
            ptr = next
        }
        return addrs
    }

    func primaryAddress() -> String {
        let list = addressList()
        if let ts = list.first(where: { $0.hasPrefix("100.") }) { return ts }
        return list.first ?? "127.0.0.1"
    }

    /// The isolated instance never advertises a LAN/Tailscale address: its
    /// listener exists only on 127.0.0.1.
    private func advertisedAddress() -> String {
        isolatedRoot == nil ? primaryAddress() : "127.0.0.1"
    }

    /// Snapshot for the menu and /v1/devices.
    func deviceList() -> [[String: Any]] {
        devices.macAddr = advertisedAddress() + ":" + String(config.port)
        return devices.list()
    }

    // MARK: presence

    /// `GET /v1/presence?dev=<id>&wait=<seconds>` — owner presence of one device.
    /// With wait>0 and the current state matching `forState` (busy by default),
    /// the response parks on the server queue until a heartbeat reports the
    /// opposite state or the wait expires (`timed_out:true`). No new threads:
    /// wakeups ride the same queue that runs recordHeartbeat.
    private func handlePresenceGet(_ req: HTTPRequest, _ conn: NWConnection) {
        var dev = (req.query["dev"] ?? "").trimmingCharacters(in: .whitespaces)
        if dev.isEmpty {
            dev = devices.newestOnlinePhoneID(now: Int64(Date().timeIntervalSince1970)) ?? ""
        }
        guard !dev.isEmpty else {
            respondJSON(conn, ["ok": false, "error": "no device"]); return
        }
        var wait = Int(req.query["wait"] ?? "0") ?? 0
        if wait > 300 { wait = 300 }
        let forState = (req.query["state"] ?? "busy") == "idle" ? "idle" : "busy"
        let cur = devices.presence(id: dev)
        if wait <= 0 || cur.state != forState {
            respondPresence(conn, dev: dev, waitedMs: 0, timedOut: false)
            return
        }
        if presenceWaiters.count >= 32 {
            respond(conn, status: 429, body: Data("too many waiters".utf8)); return
        }
        let id = UUID()
        let timeout = DispatchWorkItem { [weak self] in
            guard let self, let w = self.presenceWaiters[id] else { return }
            self.presenceWaiters[id] = nil
            self.respondPresence(w.conn, dev: w.dev, waitedMs: self.elapsedMs(since: w.start),
                                 timedOut: true)
        }
        presenceWaiters[id] = PresenceWaiter(conn: conn, dev: dev, forState: forState,
                                             start: DispatchTime.now(), timeout: timeout)
        queue.asyncAfter(deadline: .now() + .seconds(wait), execute: timeout)
    }

    private func respondPresence(_ conn: NWConnection, dev: String,
                                 waitedMs: Int, timedOut: Bool) {
        let p = devices.presence(id: dev)
        respondJSON(conn, ["ok": true, "dev": dev, "state": p.state,
                           "since": p.since, "waited_ms": waitedMs,
                           "timed_out": timedOut])
    }

    /// Wake every parked presence waiter whose device now reports the state it
    /// is NOT waiting for (a busy-waiter wakes on idle, and vice versa).
    private func signalPresenceWaiters() {
        guard !presenceWaiters.isEmpty else { return }
        for (id, w) in Array(presenceWaiters) {
            let p = devices.presence(id: w.dev)
            if p.state != w.forState {
                w.timeout.cancel()
                presenceWaiters[id] = nil
                let ms = elapsedMs(since: w.start)
                respondPresence(w.conn, dev: w.dev, waitedMs: ms, timedOut: false)
            }
        }
    }

    private func elapsedMs(since: DispatchTime) -> Int {
        let ns = DispatchTime.now().uptimeNanoseconds
            &- since.uptimeNanoseconds
        return max(0, Int(ns) / 1_000_000)
    }

    /// Phones attach identity + capabilities to every heartbeat request.
    private func recordHeartbeat(_ req: HTTPRequest, _ conn: NWConnection) {
        // Registry heartbeats originate only from real device clients: phone
        // heartbeatParams always carries devkind=phone, while Mac-side probes
        // (/v1/presence?dev=, /v1/sidecar/*?dev=) name a TARGET device. Without
        // this gate a probe would touch the target's row with the prober's
        // address and a fresh last_seen — ghosting a dead phone online for the
        // 8-minute window and misrouting untargeted commands to it.
        guard let devkind = req.query["devkind"], !devkind.isEmpty else { return }
        let id = (req.query["dev"] ?? "").trimmingCharacters(in: .whitespaces)
        guard !id.isEmpty else { return }
        let kind = devkind
        let name = req.query["devname"] ?? ""
        let caps = (req.query["caps"] ?? "").split(separator: ",").map(String.init)
        var runtime: [String: Any] = [:]
        if let raw = req.query["runtime"], let d = raw.data(using: .utf8),
           let o = try? JSONSerialization.jsonObject(with: d) as? [String: Any] {
            runtime = o
        }
        var addr = req.query["addr"] ?? ""
        if addr.isEmpty { addr = peerHost(conn) }
        let presence = req.query["presence"]
        let presenceSince = Int64(req.query["presence_since"] ?? "0") ?? 0
        devices.touch(id: id, kind: kind, name: name, addr: addr,
                      caps: caps, runtime: runtime,
                      presence: presence, presenceSince: presenceSince)
        // A presence long-poll parked on this device wakes as soon as its state
        // changes; the waiter set lives on the server queue like /v1/clip's.
        if !presenceWaiters.isEmpty { signalPresenceWaiters() }
    }

    private func peerHost(_ conn: NWConnection) -> String {
        let s = "\(conn.endpoint)"
        if s.hasPrefix("["), let end = s.firstIndex(of: "]") {
            return String(s[s.index(after: s.startIndex)..<end])
        }
        if let colon = s.lastIndex(of: ":") { return String(s[..<colon]) }
        return s
    }

    // MARK: lifecycle

    /// Isolated runs have no menu, so a listener failure would otherwise be
    /// silent. Print it on stderr — never a token, and no path outside the
    /// fixture — so the protocol harness can report the cause.
    private func isolatedFailure(_ message: String) {
        guard isolatedRoot != nil else { return }
        FileHandle.standardError.write(Data(("PhoneClip: " + message + "\n").utf8))
    }

    func start() {
        stop()
        queue.async { [weak self] in
            guard let self else { return }
            let safePort: Int
            if self.isolatedRoot != nil {
                // No clamp and no 47411 fallback here: an isolated run must
                // fail visibly rather than bind the production port or an
                // unexpected one.
                guard IsolatedMode.isValidPort(self.config.port) else {
                    self.isolatedFailure(
                        "port \(self.config.port) is outside 1024...65535 "
                            + "or equals \(IsolatedMode.productionPort)")
                    self.lastError = "isolated port \(self.config.port) is outside "
                        + "1024...65535 or equals \(IsolatedMode.productionPort)"
                    self.running = false
                    self.notifyState()
                    return
                }
                safePort = self.config.port
            } else {
                safePort = min(max(self.config.port, 1), 65535)
            }
            guard let port = NWEndpoint.Port(rawValue: UInt16(safePort)) else {
                self.lastError = "invalid port \(safePort)"
                self.running = false
                self.notifyState()
                return
            }
            do {
                let params = NWParameters.tcp
                // Reuse can mask a collision with another listener; isolated
                // runs must own their port outright.
                params.allowLocalEndpointReuse = self.isolatedRoot == nil
                if self.isolatedRoot != nil {
                    // Bind the loopback interface only, never 0.0.0.0/::.
                    params.requiredLocalEndpoint = .hostPort(
                        host: NWEndpoint.Host("127.0.0.1"), port: port)
                }
                self.devices.macAddr = self.advertisedAddress() + ":" + String(safePort)
                // `NWListener(using:on:)` rejects parameters that already carry
                // a local endpoint with a port (EINVAL), so in isolated mode the
                // required endpoint supplies the port and no `on:` is passed.
                // Production keeps its previous wildcard construction.
                let listener: NWListener
                if self.isolatedRoot != nil {
                    listener = try NWListener(using: params)
                } else {
                    listener = try NWListener(using: params, on: port)
                }
                listener.newConnectionHandler = { [weak self] conn in
                    self?.accept(conn)
                }
                listener.stateUpdateHandler = { [weak self, weak listener] state in
                    guard let self else { return }
                    if case .ready = state, self.isolatedRoot != nil {
                        // The required endpoint must win; if it did not, the
                        // listener picked another port and the harness would
                        // probe the wrong one. Fail loudly instead.
                        guard listener?.port == port else {
                            self.isolatedFailure(
                                "listener bound \(String(describing: listener?.port)) "
                                    + "instead of \(safePort)")
                            listener?.cancel()
                            self.running = false
                            self.notifyState()
                            return
                        }
                    }
                    if case .failed(let error) = state {
                        self.isolatedFailure("listener failed: \(error)")
                        self.lastError = "端口 \(self.config.port) 无法监听：\(error.localizedDescription)"
                        self.running = false
                        self.notifyState()
                    }
                }
                listener.start(queue: self.queue)
                self.listener = listener
                self.running = true
                self.startWatch()
                self.notifyState()
            } catch {
                self.isolatedFailure("listener creation failed: \(error)")
                self.lastError = error.localizedDescription
                self.running = false
                self.notifyState()
            }
        }
    }

    func stop() {
        queue.async { [weak self] in
            guard let self else { return }
            self.listener?.cancel()
            listener = nil
            timer?.cancel()
            timer = nil
            running = false
            for (id, w) in Array(waiters) {
                w.timeout?.cancel()
                respond(w.conn, status: 204, body: Data())
                waiters[id] = nil
            }
            for (id, w) in Array(presenceWaiters) {
                w.timeout.cancel()
                respondPresence(w.conn, dev: w.dev,
                                waitedMs: elapsedMs(since: w.start), timedOut: true)
                presenceWaiters[id] = nil
            }
            for (id, c) in Array(inFlight) {
                c.timeout.cancel()
                c.completion(["ok": false, "error": "stopped"])
                inFlight[id] = nil
            }
            commands.removeAll()
        }
    }

    private func notifyState() {
        DispatchQueue.main.async { [weak self] in self?.onStateChange?() }
    }

    // MARK: clipboard watch

    private func startWatch() {
        let t = DispatchSource.makeTimerSource(queue: queue)
        t.schedule(deadline: .now() + 0.5, repeating: .milliseconds(900))
        t.setEventHandler { [weak self] in self?.tick() }
        t.resume()
        timer = t
    }

    private func tick() {
        let count = DispatchQueue.main.sync { bridge.count() }
        if count == lastCount { return }
        lastCount = count
        if count == ignoreCount { return }
        let m = DispatchQueue.main.sync { bridge.read(pngPath: cacheDir + "/macclip.png") }
        let sig = ClipboardBridge.signature(m)
        if sig.isEmpty || sig == lastSig { return }
        lastSig = sig
        rev += 1
        kind = m.kind
        text = m.text
        imagePath = m.pngPath
        filePaths = m.files
        signalWaiters()
    }

    private func noteOwnWrite(kind: String, text: String, image: String,
                              files: [String] = []) {
        self.kind = kind
        self.text = text
        self.imagePath = image
        self.filePaths = files
    }

    private func signalWaiters() {
        for (id, w) in Array(waiters) where w.since < rev {
            w.timeout?.cancel()
            waiters[id] = nil
            respondStateOrCommand(w.conn, since: w.since, dev: w.dev)
        }
        serveWaiting()
    }

    // MARK: HTTP

    private func accept(_ conn: NWConnection) {
        conn.start(queue: queue)
        read(conn, buffer: Data())
    }

    private func read(_ conn: NWConnection, buffer: Data) {
        conn.receive(minimumIncompleteLength: 1, maximumLength: 1 << 20) { [weak self] data, _, complete, error in
            guard let self else { return }
            var buf = buffer
            if let data { buf.append(data) }
            if buf.count > HTTPParser.maxBodyBytes {
                self.respond(conn, status: 413, body: Data())
                return
            }
            var bodyIncomplete = false
            if let head = HTTPParser.head(buf) {
                // A malformed declared length is refused before any body work;
                // a negative or overflowing value must never reach prefix().
                if case .invalid = HTTPParser.bodyLength(head, cap: HTTPParser.maxBodyBytes) {
                    self.logLine("http: refused invalid content-length")
                    self.respond(conn, status: 400, body: Data("bad content-length".utf8))
                    return
                }
                // A declared body over the relay cap is refused from the
                // headers alone; the shared reader must not buffer what it
                // already knows it will reject.
                if self.rejectOversizedAsrEarly(conn, head) { return }
                switch HTTPParser.parse(buf, head: head) {
                case .request(let req):
                    self.dispatch(req, conn)
                    return
                case .invalid:
                    // A malformed chunked body (bad size line, missing CRLF,
                    // over-cap total) is refused like a bad Content-Length:
                    // before any body handling or dispatch.
                    self.logLine("http: refused invalid chunked body")
                    self.respond(conn, status: 400, body: Data("bad chunked body".utf8))
                    return
                case .incomplete:
                    bodyIncomplete = true
                }
            }
            if complete || error != nil {
                // The peer closed before the body finished. Answer 400 rather
                // than dropping the connection silently, so a truncated
                // upload is diagnosable; a complete request never reaches
                // this branch.
                if complete && bodyIncomplete {
                    self.logLine("http: refused truncated body")
                    self.respond(conn, status: 400, body: Data("truncated body".utf8))
                    return
                }
                conn.cancel()
                return
            }
            self.read(conn, buffer: buf)
        }
    }

    /// Header-only rejection for the ASR route: once the request line and
    /// headers are in, a declared Content-Length over the cap is answered
    /// without reading (or buffering) the body. Peer and token rules run first
    /// so an unauthenticated caller still sees exactly what dispatch sends.
    /// Returns true when a response was written.
    private func rejectOversizedAsrEarly(_ conn: NWConnection,
                                         _ head: HTTPParser.Head) -> Bool {
        guard head.method == "POST" else { return false }
        let path = head.target.split(separator: "?", maxSplits: 1).first.map(String.init)
            ?? head.target
        guard path == "/v1/asr/transcriptions" else { return false }
        guard case .value(let declared) = HTTPParser.bodyLength(
                  head, cap: HTTPParser.maxBodyBytes),
              declared > Self.asrMaxBody else { return false }
        let req = HTTPRequest(method: head.method, target: head.target,
                              headers: head.headers, body: Data())
        guard peerAllowed(conn) else {
            respond(conn, status: 403, body: Data("forbidden network".utf8))
            return true
        }
        guard authorized(req) else {
            respond(conn, status: 403, body: Data("forbidden".utf8))
            return true
        }
        logLine("asr: early 413 content-length=\(declared)")
        respondJSON(conn, ["ok": false, "error": "asr body too large"], status: 413)
        return true
    }

    private func logLine(_ line: String) {
        let path = logPath
        guard let data = (line + "\n").data(using: .utf8) else { return }
        if let attrs = try? FileManager.default.attributesOfItem(atPath: path),
           let size = attrs[.size] as? Int, size > (5 << 20) {
            try? FileManager.default.removeItem(atPath: path)
        }
        if let h = FileHandle(forWritingAtPath: path) {
            h.seekToEndOfFile()
            h.write(data)
            h.closeFile()
        } else {
            try? data.write(to: URL(fileURLWithPath: path))
        }
    }

    /// Production allows loopback, Tailscale (100.64/10, fd7a:115c:a1e0::/48)
    /// and RFC1918 peers. An isolated instance accepts loopback only.
    private func peerAllowed(_ conn: NWConnection) -> Bool {
        if isolatedRoot != nil { return Self.isLoopbackHost(peerHost(conn)) }
        guard case let .hostPort(host: h, port: _) = conn.endpoint else { return true }
        switch h {
        case .ipv4(let a): return Self.isPrivatePeer("\(a)")
        case .ipv6(let a): return Self.isPrivatePeer("\(a)")
        case .name(let n, _): return Self.isPrivatePeer(n)
        @unknown default: return false
        }
    }

    static func isLoopbackHost(_ raw: String) -> Bool {
        var ip = raw.lowercased()
        if ip.hasPrefix("::ffff:") { ip = String(ip.dropFirst(7)) }
        if let pct = ip.firstIndex(of: "%") { ip = String(ip[ip.startIndex..<pct]) }
        return ip == "::1" || ip == "localhost" || ip.hasPrefix("127.")
    }

    static func isPrivatePeer(_ raw: String) -> Bool {
        var ip = raw.lowercased()
        if ip.hasPrefix("::ffff:") { ip = String(ip.dropFirst(7)) }
        if let pct = ip.firstIndex(of: "%") { ip = String(ip[ip.startIndex..<pct]) }
        if ip == "::1" || ip.hasPrefix("127.") { return true }
        let o = ip.split(separator: ".").compactMap { Int($0) }
        if o.count == 4 {
            if o[0] == 10 { return true }
            if o[0] == 192 && o[1] == 168 { return true }
            if o[0] == 172 && (16...31).contains(o[1]) { return true }
            if o[0] == 100 && (64...127).contains(o[1]) { return true }
            return false
        }
        if ip.hasPrefix("fe80:") || ip.hasPrefix("fd7a:115c:a1e0:") { return true }
        return false
    }

    private func authorized(_ req: HTTPRequest) -> Bool {
        let h = req.headers["x-phoneclip-token"] ?? ""
        let q = req.query["token"] ?? ""
        return h == config.token || q == config.token
    }

    private func dispatch(_ req: HTTPRequest, _ conn: NWConnection) {
        let stamp = ISO8601DateFormatter().string(from: Date())
        logLine("\(stamp) \(req.method) \(req.path) from \(conn.endpoint)")
        guard peerAllowed(conn) else {
            respond(conn, status: 403, body: Data("forbidden network".utf8))
            return
        }
        guard authorized(req) else {
            respond(conn, status: 403, body: Data("forbidden".utf8))
            return
        }
        recordHeartbeat(req, conn)
        switch (req.method, req.path) {
        case ("GET", "/v1/ping"):
            respondJSON(conn, ["ok": true])
        case ("GET", "/v1/devices"):
            respondJSON(conn, ["ok": true,
                               "now": Int64(Date().timeIntervalSince1970),
                               "devices": deviceList()])
        case ("GET", "/v1/presence"):
            handlePresenceGet(req, conn)
        case ("POST", "/v1/devices/update"):
            let renamed = devices.rename(id: req.query["id"] ?? "",
                                         name: req.query["name"] ?? "")
            respondJSON(conn, ["ok": renamed])
        case ("POST", "/v1/devices/remove"):
            let removed = devices.remove(id: req.query["id"] ?? "")
            respondJSON(conn, ["ok": removed])
        case ("POST", "/v1/photo"):
            handlePhoto(req, conn)
        case ("POST", "/v1/file"):
            handleFile(req, conn)
        case ("POST", "/v1/asr/transcriptions"):
            handleAsrTranscriptions(req, conn)
        case ("POST", "/v1/clip"):
            handleClipPost(req, conn)
        case ("GET", "/v1/clip"):
            handleClipGet(req, conn)
        case ("GET", "/v1/clip/image"):
            handleClipImage(conn)
        case ("GET", "/v1/clip/file"):
            handleClipFile(req, conn)
        case ("GET", "/v1/push/file"):
            handlePushFile(req, conn)
        case ("GET", "/v1/update"):
            handleUpdateInfo(conn)
        case ("GET", "/v1/update/apk"):
            handleUpdateApk(conn)
        case ("POST", "/v1/sidecar/result"):
            handleSidecarResult(req, conn)
        case ("GET", "/v1/album/search"):
            let q = req.query["q"] ?? ""
            let limit = min(Int(req.query["limit"] ?? "40") ?? 40, 200)
            let hits = album.search(q, limit: limit)
            respondJSON(conn, ["ok": true, "query": q, "count": hits.count,
                               "results": hits.map { e -> [String: Any] in
                ["path": e.path, "name": e.name, "text": e.text,
                 "labels": e.labels, "faces": e.faces,
                 "width": e.width, "height": e.height]
            }])
        case ("POST", "/v1/patrol/run"):
            // Retired: the wiki reads WikiFeed. 410 tells an old caller the
            // capability is gone instead of pretending a run happened; the
            // method still logs the retirement and returns the honest error.
            runPatrol { [weak self] res in
                guard let self else { return }
                let body = (try? JSONSerialization.data(withJSONObject: res))
                    ?? Data("{}".utf8)
                self.respond(conn, status: 410, contentType: "application/json", body: body)
            }
        case ("GET", "/v1/patrol/stats"):
            respondJSON(conn, ["ok": true, "retired": true, "enabled": false,
                               "wiki_configured": false])
        case ("GET", "/v1/album/stats"):
            respondJSON(conn, ["ok": true, "indexed": album.count])
        case ("POST", "/v1/album/index"):
            let path = req.query["path"] ?? "/sdcard/DCIM/Camera"
            let dev = (req.query["dev"] ?? "").trimmingCharacters(in: .whitespaces)
            listPhone(path: path, dev: dev) { _ in }
            enqueue(op: "album", path: path, target: dev.isEmpty ? nil : dev) { [weak self] res in
                self?.logLine("album: index \(path) → \(res)")
            }
            respondJSON(conn, ["ok": true, "started": true])
        case ("GET", "/v1/sidecar/probe"):
            let path = req.query["path"] ?? "/sdcard"
            let dev = (req.query["dev"] ?? "").trimmingCharacters(in: .whitespaces)
            listPhone(path: path, dev: dev.isEmpty ? nil : dev) { [weak self] res in
                self?.respondJSON(conn, res)
            }
        case ("GET", "/v1/sidecar/get"):
            let path = req.query["path"] ?? ""
            let dev = (req.query["dev"] ?? "").trimmingCharacters(in: .whitespaces)
            fetchPhone(path: path, dev: dev.isEmpty ? nil : dev) { [weak self] res in
                self?.respondJSON(conn, res)
            }
        case ("POST", "/v1/sidecar/exec"):
            // Body: {"argv": ["id"], "timeoutMs": 15000}
            // Runs on the phone with its shell identity (Shizuku). The phone
            // re-checks the allowlist; this side only shapes the request.
            let body = (try? JSONSerialization.jsonObject(with: req.body)) as? [String: Any]
            let argv = (body?["argv"] as? [Any])?.compactMap { $0 as? String } ?? []
            guard !argv.isEmpty else {
                respondJSON(conn, ["ok": false, "code": -1, "err": "missing argv"])
                return
            }
            let ms = min(max((body?["timeoutMs"] as? Int) ?? 15000, 1000), 30000)
            let dev = (req.query["dev"] ?? "").trimmingCharacters(in: .whitespaces)
            execPhone(argv, timeout: Double(ms) / 1000 + 10,
                      dev: dev.isEmpty ? nil : dev) { [weak self] res in
                self?.respondJSON(conn, res)
            }
        default:
            respond(conn, status: 404, body: Data())
        }
    }

    private func handlePhoto(_ req: HTTPRequest, _ conn: NWConnection) {
        guard !req.body.isEmpty else { respond(conn, status: 400, body: Data()); return }
        var name = saneName(req.query["name"] ?? "")
        if name.isEmpty { name = "photo.jpg" }
        let day = dateString("yyyy-MM-dd")
        let dir = picturesDir + "/" + day
        try? FileManager.default.createDirectory(atPath: dir, withIntermediateDirectories: true)
        let path = uniquePath(dir + "/" + dateString("HHmmss") + "-" + name)
        guard (try? req.body.write(to: URL(fileURLWithPath: path))) != nil else {
            respond(conn, status: 500, body: Data()); return
        }
        // Wiki feed: metadata only. The record carries no file name and no path.
        wikiFeed.record(kind: "photo", data: req.body, store: "photos",
                        ext: (name as NSString).pathExtension.lowercased(),
                        day: day, deviceCounts: deviceCounts())
        let count = DispatchQueue.main.sync { bridge.writeImage(path: path) }
        if let count {
            ignoreCount = count
            noteOwnWrite(kind: "image", text: "", image: path)
            Notifier.show("照片已从手机复制", "\(name) · \(req.body.count / 1024) KB", category: "clip")
            respond(conn, status: 200, body: Data("ok".utf8))
        } else {
            respond(conn, status: 500, body: Data("clipboard".utf8))
        }
    }

    private func handleFile(_ req: HTTPRequest, _ conn: NWConnection) {
        guard !req.body.isEmpty else { respond(conn, status: 400, body: Data()); return }
        var name = saneName(req.query["name"] ?? "")
        if name.isEmpty { name = "file" }
        let bucket = req.query["dir"] ?? ""
        let destDir = bucket == "transcripts" ? transcriptDir
            : (bucket == "album" ? rootDir + "/album/thumbs" : filesDir)
        try? FileManager.default.createDirectory(atPath: destDir, withIntermediateDirectories: true)
        let path = uniquePath(destDir + "/" + name)
        guard (try? req.body.write(to: URL(fileURLWithPath: path))) != nil else {
            respond(conn, status: 500, body: Data()); return
        }

        let batch = req.query["batch"] ?? ""
        let total = Int(req.query["n"] ?? "0") ?? 0
        let idx = Int(req.query["i"] ?? "0") ?? 0
        if total > 200 || idx < 0 || (total > 0 && idx >= total) {
            respond(conn, status: 400, body: Data("bad batch".utf8))
            return
        }
        // Wiki feed. Album thumbnails are derived index data, not personal
        // items, so they stay out. Transcript/observation records carry a
        // <=200-char preview; file records carry the relative path the owner
        // already approved for the wiki corpus. No absolute path is written.
        if bucket != "album" {
            let rel = String(path.dropFirst(destDir.count + 1))
            if bucket == "transcripts" {
                let text = String(decoding: req.body, as: UTF8.self)
                let isObservation = name.lowercased().hasPrefix("obs-")
                wikiFeed.recordText(kind: isObservation ? "observation" : "transcript",
                                    text: text, store: "transcripts", rel: rel,
                                    deviceCounts: deviceCounts())
            } else {
                wikiFeed.record(kind: "file", data: req.body, store: "files", rel: rel,
                                ext: (name as NSString).pathExtension.lowercased(),
                                deviceCounts: deviceCounts())
            }
        }
        if bucket == "album" {
            let src = req.query["src"] ?? ""
            if !src.isEmpty {
                album.ingest(thumbPath: path, src: src)
            }
            respond(conn, status: 200, body: Data("ok".utf8))
            return
        }
        if (req.query["silent"] ?? "") == "1" {
            respond(conn, status: 200, body: Data("ok".utf8))
            return
        }
        if batch.isEmpty || total <= 1 {
            if let count = DispatchQueue.main.sync { bridge.writeFiles([path]) } {
                ignoreCount = count
                noteOwnWrite(kind: "file", text: "", image: "", files: [path])
                Notifier.show("文件已从手机复制", name, category: "clip")
            }
            respond(conn, status: 200, body: Data("ok".utf8))
            return
        }

        var b = batches[batch] ?? Batch(paths: Array(repeating: nil, count: max(total, idx + 1)),
                                        total: total, got: 0)
        while b.paths.count <= idx { b.paths.append(nil) }
        b.paths[idx] = path
        b.got += 1
        if b.got >= b.total {
            let paths = b.paths.compactMap { $0 }
            batches[batch] = nil
            if let count = DispatchQueue.main.sync { bridge.writeFiles(paths) } {
                ignoreCount = count
                noteOwnWrite(kind: "file", text: "", image: "", files: paths)
                Notifier.show("文件已从手机复制", "\(paths.count) 个", category: "clip")
            }
        } else {
            batches[batch] = b
        }
        respond(conn, status: 200, body: Data("ok".utf8))
    }

    // MARK: asr relay

    /// `POST /v1/asr/transcriptions` — the phone cannot reach the owner's
    /// loopback-only Magpie gateway, so this forwards the multipart body
    /// byte-for-byte and passes the upstream reply through unchanged. The
    /// upstream call runs on a global queue: the server queue must stay free
    /// for long-polls and clipboard traffic.
    private var asrUpstream: String {
        let v = (config.asr_upstream ?? "").trimmingCharacters(in: .whitespaces)
        return v.isEmpty ? Self.defaultAsrUpstream : v
    }

    /// Only loopback over plain http (Magpie) or any host over https. Userinfo
    /// is refused so no credential can ride a URL into the upstream request.
    static func allowedAsrUpstream(_ raw: String) -> URL? {
        guard let c = URLComponents(string: raw.trimmingCharacters(in: .whitespaces)),
              let scheme = c.scheme?.lowercased(),
              let host = c.host?.lowercased(), !host.isEmpty,
              c.user == nil, c.password == nil,
              let url = c.url else { return nil }
        if scheme == "http" {
            return (host == "127.0.0.1" || host == "localhost") ? url : nil
        }
        return scheme == "https" ? url : nil
    }

    private struct AsrReply {
        let status: Int
        let contentType: String
        let body: Data
        /// Rate-limit signals for the phone: Groq allows 20 requests/min and
        /// the client should back off with the upstream's own numbers.
        let extraHeaders: [String]
    }

    private func handleAsrTranscriptions(_ req: HTTPRequest, _ conn: NWConnection) {
        guard req.body.count <= Self.asrMaxBody else {
            respondJSON(conn, ["ok": false, "error": "asr body too large"], status: 413)
            return
        }
        guard let upstream = Self.allowedAsrUpstream(asrUpstream) else {
            logLine("asr: refused upstream")
            respondJSON(conn, ["ok": false, "error": "asr upstream not allowed"], status: 503)
            return
        }
        guard asrInFlight < Self.asrMaxInFlight else {
            respondJSON(conn, ["ok": false, "error": "asr busy"], status: 429)
            return
        }
        asrInFlight += 1
        let contentType = req.headers["content-type"] ?? "application/octet-stream"
        let body = req.body
        let bytes = body.count
        let started = DispatchTime.now()
        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            let reply = Self.postAsr(upstream: upstream, contentType: contentType, body: body)
            guard let self else { return }
            self.queue.async {
                self.asrInFlight -= 1
                let ms = self.elapsedMs(since: started)
                // Byte count, upstream status and duration only: never the
                // token, the body, or the transcript text.
                if let r = reply {
                    self.logLine("asr: relay \(bytes) bytes upstream=\(r.status) \(ms)ms")
                    self.respond(conn, status: r.status, contentType: r.contentType,
                                 body: r.body, extraHeaders: r.extraHeaders)
                } else {
                    self.logLine("asr: relay \(bytes) bytes upstream=error \(ms)ms")
                    self.respondJSON(conn, ["ok": false, "error": "asr upstream unavailable"],
                                     status: 502)
                }
            }
        }
    }

    /// Blocking by design: the caller runs on a global queue, never on the
    /// server queue. Returns nil for connection failure, timeout and any
    /// non-HTTP reply.
    private static func postAsr(upstream: URL, contentType: String,
                                body: Data) -> AsrReply? {
        var request = URLRequest(url: upstream)
        request.httpMethod = "POST"
        request.timeoutInterval = 120
        request.setValue(contentType, forHTTPHeaderField: "Content-Type")
        request.httpBody = body
        let sem = DispatchSemaphore(value: 0)
        let lock = NSLock()
        var reply: AsrReply?
        let task = asrSession.dataTask(with: request) { data, response, error in
            defer { sem.signal() }
            guard error == nil, let http = response as? HTTPURLResponse else { return }
            var extra: [String] = []
            for name in ["Retry-After", "x-ratelimit-reset-requests"] {
                guard let value = http.value(forHTTPHeaderField: name) else { continue }
                let clean = value
                    .replacingOccurrences(of: "\r", with: "")
                    .replacingOccurrences(of: "\n", with: "")
                extra.append(name + ": " + clean)
            }
            let r = AsrReply(
                status: http.statusCode,
                contentType: http.value(forHTTPHeaderField: "Content-Type")
                    ?? "application/json",
                body: data ?? Data(),
                extraHeaders: extra)
            lock.lock()
            reply = r
            lock.unlock()
        }
        task.resume()
        // The request timeout is 120 s; keep a margin so a session that never
        // calls back still ends in a 502 instead of wedging the counter.
        if sem.wait(timeout: .now() + 125) == .timedOut {
            task.cancel()
            return nil
        }
        lock.lock()
        defer { lock.unlock() }
        return reply
    }

    private func handleClipPost(_ req: HTTPRequest, _ conn: NWConnection) {
        switch req.query["kind"] ?? "" {
        case "text":
            let s = String(decoding: req.body, as: UTF8.self)
            let count = DispatchQueue.main.sync { bridge.writeText(s) }
            ignoreCount = count
            noteOwnWrite(kind: "text", text: s, image: "")
            Notifier.show("文字已从手机复制", "\(s.count) 字", category: "clip")
            respond(conn, status: 200, body: Data("ok".utf8))
        case "image":
            let tmp = cacheDir + "/fromphone"
            guard (try? req.body.write(to: URL(fileURLWithPath: tmp))) != nil else {
                respond(conn, status: 500, body: Data()); return
            }
            if let count = DispatchQueue.main.sync { bridge.writeImage(path: tmp) } {
                ignoreCount = count
                noteOwnWrite(kind: "image", text: "", image: tmp)
                Notifier.show("图片已从手机复制", "\(req.body.count / 1024) KB", category: "clip")
                respond(conn, status: 200, body: Data("ok".utf8))
            } else {
                respond(conn, status: 500, body: Data("clipboard".utf8))
            }
        default:
            respond(conn, status: 400, body: Data())
        }
    }

    private func handleClipGet(_ req: HTTPRequest, _ conn: NWConnection) {
        let since = Int64(req.query["rev"] ?? "-1") ?? -1
        var wait = Int(req.query["wait"] ?? "0") ?? 0
        if wait > 300 { wait = 300 }
        let dev = (req.query["dev"] ?? "").trimmingCharacters(in: .whitespaces)
        // Park only when nothing queued can be handed to THIS poller; a targeted
        // command for another device must not turn this long-poll into a 204 loop.
        let hasMine = commands.contains { $0.matches(dev: dev) }
        if wait > 0 && since >= rev && !hasMine {
            if waiters.count >= 32 {
                respond(conn, status: 429, body: Data("too many pollers".utf8))
                return
            }
            let id = UUID()
            let timeout = DispatchWorkItem { [weak self] in
                guard let self, let w = self.waiters[id] else { return }
                self.waiters[id] = nil
                self.respond(w.conn, status: 204, body: Data())
            }
            waiters[id] = Waiter(conn: conn, since: since, dev: dev, timeout: timeout)
            queue.asyncAfter(deadline: .now() + .seconds(wait), execute: timeout)
            return
        }
        respondStateOrCommand(conn, since: since, dev: dev)
    }

    private func respondStateOrCommand(_ conn: NWConnection, since: Int64 = -1,
                                       dev: String = "") {
        var obj: [String: Any] = ["rev": rev, "kind": kind]
        let stale = since > rev
        let fresh = !stale && since < rev && kind != ""
        if fresh {
            if kind == "text" { obj["text"] = text }
            if kind == "image" { obj["url"] = "/v1/clip/image?rev=\(rev)" }
            if kind == "file" {
                let files = fileEntries()
                if files.isEmpty { obj["kind"] = "" } else { obj["files"] = files }
            }
        } else {
            obj["kind"] = ""
        }
        if stale {
            // the client's rev came from a previous process; make it reset
            obj["reset"] = true
        }
        var sent: PendingCommand?
        // Only hand out a command this poller may take: a targeted command waits
        // for its own device and never rides another poller's answer.
        if let i = commands.firstIndex(where: { $0.matches(dev: dev) }) {
            let c = commands.remove(at: i)
            sent = c
            var cmdObj: [String: Any] = ["id": c.id, "op": c.op, "path": c.path]
            if let argv = c.argv { cmdObj["argv"] = argv }
            if let files = c.files { cmdObj["files"] = files }
            obj["cmd"] = cmdObj
            logLine("sidecar: send \(c.op) \(c.id.prefix(8)) to \(conn.endpoint)"
                + (dev.isEmpty ? "" : " dev=\(dev)"))
        }
        obj["devices"] = devices.list()
        if !fresh && !stale && obj["cmd"] == nil {
            respond(conn, status: 204, body: Data())
            return
        }
        respondJSON(conn, obj) { [weak self] in
            guard let self else { return }
            self.queue.async {
                // the socket died before the command could be written: keep it queued
                // and hand it to the next poller instead of waiting for the 25 s timeout
                if let c = sent { self.commands.insert(c, at: 0) }
                self.serveWaiting()
            }
        }
    }

    private func handleSidecarResult(_ req: HTTPRequest, _ conn: NWConnection) {
        let id = req.query["id"] ?? ""
        guard let cmd = inFlight.removeValue(forKey: id) else {
            respond(conn, status: 404, body: Data()); return
        }
        cmd.timeout.cancel()
        let obj = (try? JSONSerialization.jsonObject(with: req.body)) as? [String: Any] ?? [:]
        cmd.completion(obj)
        respond(conn, status: 200, body: Data("ok".utf8))
    }

    private func handleClipImage(_ conn: NWConnection) {
        guard !imagePath.isEmpty,
              let a = try? FileManager.default.attributesOfItem(atPath: imagePath),
              let size = (a[.size] as? NSNumber)?.int64Value, size > 0 else {
            respond(conn, status: 404, body: Data()); return
        }
        let type = imagePath.lowercased().hasSuffix(".jpg") || imagePath.lowercased().hasSuffix(".jpeg")
            ? "image/jpeg" : "image/png"
        respondFile(conn, path: imagePath, contentType: type, size: size)
    }

    /// The file list for the current clipboard revision. Missing files are dropped.
    private func fileEntries() -> [[String: Any]] {
        var out: [[String: Any]] = []
        for (i, p) in filePaths.enumerated() {
            guard let a = try? FileManager.default.attributesOfItem(atPath: p),
                  let size = (a[.size] as? NSNumber)?.int64Value else { continue }
            out.append(["name": (p as NSString).lastPathComponent,
                        "size": size,
                        "url": "/v1/clip/file?rev=\(rev)&i=\(i)"])
        }
        return out
    }

    private func handleClipFile(_ req: HTTPRequest, _ conn: NWConnection) {
        let since = Int64(req.query["rev"] ?? "-1") ?? -1
        guard since == rev,
              let i = Int(req.query["i"] ?? ""), i >= 0, i < filePaths.count else {
            respond(conn, status: 404, body: Data()); return
        }
        let path = filePaths[i]
        guard let a = try? FileManager.default.attributesOfItem(atPath: path),
              let size = (a[.size] as? NSNumber)?.int64Value else {
            respond(conn, status: 404, body: Data()); return
        }
        guard size <= (150 << 20) else {
            respond(conn, status: 413, body: Data()); return
        }
        guard FileManager.default.fileExists(atPath: path) else {
            respond(conn, status: 404, body: Data()); return
        }
        respondFile(conn, path: path, contentType: mimeType(path), size: size)
    }

    /// The APK pulled from the latest CI run by `ci-pull.sh`.
    private func updateApkPath() -> String { rootDir + "/update/PhoneClip.apk" }

    private func handleUpdateInfo(_ conn: NWConnection) {
        let apk = updateApkPath()
        guard let a = try? FileManager.default.attributesOfItem(atPath: apk),
              let size = (a[.size] as? NSNumber)?.int64Value else {
            respondJSON(conn, ["ok": false]); return
        }
        let version = (try? String(contentsOfFile: rootDir + "/update/PhoneClip.version",
                                   encoding: .utf8))?
            .trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        respondJSON(conn, ["ok": true, "version": version, "size": size,
                           "url": "/v1/update/apk"])
    }

    private func handleUpdateApk(_ conn: NWConnection) {
        let apk = updateApkPath()
        guard let a = try? FileManager.default.attributesOfItem(atPath: apk),
              let size = (a[.size] as? NSNumber)?.int64Value, size > 0 else {
            respond(conn, status: 404, body: Data()); return
        }
        respondFile(conn, path: apk, contentType: mimeType(apk), size: size)
    }

    /// Serve a staged push file. The body streams in 512 KB chunks, so a 200 MB
    /// transfer neither balloons memory nor blocks the serial queue on a file read.
    private func handlePushFile(_ req: HTTPRequest, _ conn: NWConnection) {
        let id = req.query["id"] ?? ""
        let index = Int(req.query["i"] ?? "") ?? -1
        // alphanumerics and dashes only: no slashes or dots, so the id cannot traverse
        guard index >= 0,
              id.range(of: "^[A-Za-z0-9-]{8,64}$", options: .regularExpression) != nil else {
            respond(conn, status: 404, body: Data()); return
        }
        let dir = rootDir + "/push/" + id
        guard let names = try? FileManager.default.contentsOfDirectory(atPath: dir),
              let name = names.first(where: { $0.hasPrefix("\(index)-") }) else {
            respond(conn, status: 404, body: Data()); return
        }
        let path = dir + "/" + name
        guard let a = try? FileManager.default.attributesOfItem(atPath: path),
              let size = (a[.size] as? NSNumber)?.int64Value, size > 0 else {
            respond(conn, status: 404, body: Data()); return
        }
        respondFile(conn, path: path, contentType: mimeType(path), size: size)
    }

    /// Streams a file body in 512 KB chunks: no full-file read into memory and no
    /// head+body copy. Safe to call on the serial queue — the reads happen in
    /// send completions, not synchronously.
    private func respondFile(_ conn: NWConnection, path: String, contentType: String,
                             size: Int64) {
        let head = "HTTP/1.1 200 OK\r\nContent-Type: \(contentType)\r\n"
            + "Content-Length: \(size)\r\nConnection: close\r\n\r\n"
        guard let fh = FileHandle(forReadingAtPath: path) else {
            respond(conn, status: 404, body: Data()); return
        }
        conn.send(content: Data(head.utf8), completion: .contentProcessed { [weak self] error in
            if error != nil { fh.closeFile(); conn.cancel(); return }
            self?.sendFileChunk(conn, fh, remaining: size)
        })
    }

    private func sendFileChunk(_ conn: NWConnection, _ fh: FileHandle, remaining: Int64) {
        if remaining <= 0 { fh.closeFile(); conn.cancel(); return }
        let data = fh.readData(ofLength: Int(min(remaining, 512 * 1024)))
        if data.isEmpty { fh.closeFile(); conn.cancel(); return }
        conn.send(content: data, completion: .contentProcessed { [weak self] error in
            if error != nil { fh.closeFile(); conn.cancel(); return }
            self?.sendFileChunk(conn, fh, remaining: remaining - Int64(data.count))
        })
    }

    private func mimeType(_ path: String) -> String {
        switch (path as NSString).pathExtension.lowercased() {
        case "jpg", "jpeg": return "image/jpeg"
        case "png": return "image/png"
        case "gif": return "image/gif"
        case "webp": return "image/webp"
        case "heic": return "image/heic"
        case "mp4", "m4v": return "video/mp4"
        case "mov": return "video/quicktime"
        case "m4a": return "audio/mp4"
        case "mp3": return "audio/mpeg"
        case "wav": return "audio/wav"
        case "pdf": return "application/pdf"
        case "apk": return "application/vnd.android.package-archive"
        case "txt": return "text/plain; charset=utf-8"
        case "zip": return "application/zip"
        default: return "application/octet-stream"
        }
    }

    private func respondJSON(_ conn: NWConnection, _ obj: [String: Any],
                             status: Int = 200,
                             onSendError: (() -> Void)? = nil) {
        let data = (try? JSONSerialization.data(withJSONObject: obj)) ?? Data("{}".utf8)
        respond(conn, status: status, contentType: "application/json", body: data,
                onSendError: onSendError)
    }

    private func respond(_ conn: NWConnection, status: Int, contentType: String = "text/plain",
                         body: Data, extraHeaders: [String] = [],
                         onSendError: (() -> Void)? = nil) {
        let reason: String
        switch status {
        case 200: reason = "OK"
        case 201: reason = "Created"
        case 202: reason = "Accepted"
        case 204: reason = "No Content"
        case 301: reason = "Moved Permanently"
        case 302: reason = "Found"
        case 303: reason = "See Other"
        case 304: reason = "Not Modified"
        case 307: reason = "Temporary Redirect"
        case 308: reason = "Permanent Redirect"
        case 400: reason = "Bad Request"
        case 401: reason = "Unauthorized"
        case 402: reason = "Payment Required"
        case 403: reason = "Forbidden"
        case 404: reason = "Not Found"
        case 405: reason = "Method Not Allowed"
        case 408: reason = "Request Timeout"
        case 409: reason = "Conflict"
        case 410: reason = "Gone"
        case 413: reason = "Payload Too Large"
        case 415: reason = "Unsupported Media Type"
        case 422: reason = "Unprocessable Entity"
        case 429: reason = "Too Many Requests"
        case 500: reason = "Internal Server Error"
        case 501: reason = "Not Implemented"
        case 502: reason = "Bad Gateway"
        case 503: reason = "Service Unavailable"
        case 504: reason = "Gateway Timeout"
        // Passed-through upstream statuses outside this list get a neutral
        // phrase instead of mislabelling them "OK"; the code is authoritative.
        default: reason = "Status"
        }
        var head = "HTTP/1.1 \(status) \(reason)\r\n"
        if status != 204 {
            head += "Content-Type: \(contentType)\r\nContent-Length: \(body.count)\r\n"
        }
        for line in extraHeaders { head += line + "\r\n" }
        head += "Connection: close\r\n\r\n"
        var payload = Data(head.utf8)
        if status != 204 { payload.append(body) }
        conn.send(content: payload, completion: .contentProcessed { error in
            if error != nil { onSendError?() }
            conn.cancel()
        })
    }

    // MARK: helpers

    private func saneName(_ raw: String) -> String {
        var s = (raw as NSString).lastPathComponent
        s = s.replacingOccurrences(of: "\0", with: "")
        if s == "." || s == ".." { return "" }
        return s
    }

    private func uniquePath(_ path: String) -> String {
        if !FileManager.default.fileExists(atPath: path) { return path }
        let url = URL(fileURLWithPath: path)
        let ext = url.pathExtension
        let base = url.deletingPathExtension().path
        for i in 1..<1000 {
            let p = ext.isEmpty ? "\(base)-\(i)" : "\(base)-\(i).\(ext)"
            if !FileManager.default.fileExists(atPath: p) { return p }
        }
        return path
    }

    private func dateString(_ format: String) -> String {
        let f = DateFormatter()
        f.dateFormat = format
        return f.string(from: Date())
    }
}
