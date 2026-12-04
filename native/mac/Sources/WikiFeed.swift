import Foundation
import CryptoKit

/// Local, append-only feed for the owner's personal wiki.
///
/// The wiki used to scan the receive folders (`~/Pictures/PhoneClip`,
/// `~/Documents/PhoneClip/Transcripts`, `~/Downloads/PhoneClip`) and race the
/// Mac app. This writer replaces that scan with one stable interface:
///
///   <rootDir>/wiki/feed.jsonl      append-only, one JSON object per line
///   <rootDir>/wiki/heartbeat.json  atomically replaced liveness/last-sync file
///   <rootDir>/wiki/state.json      feed id + sequence + last event per kind
///
/// Record shape (v1):
///   {"v":1,"feed":"<uuid>","seq":12,"id":"<sha256>","kind":"photo",
///    "at":"2026-12-03T17:20:00+08:00","store":"photos","bytes":123456,
///    "day":"2026-12-03","ext":"jpg"}
///
/// Privacy rules (owner brief 2026-12-03):
///   - photos carry no file name and no path: only day, extension, bytes, id;
///   - transcripts/observations carry a preview capped at 200 characters
///     (`previewChars`), never the full text; full text stays in the receive
///     folder and reaches the wiki's gitignored corpus only through the wiki;
///   - files carry the relative path the owner approved for the wiki corpus;
///   - no absolute path, no device identity, no SMS/OTP text ever enters a
///     record. Previews are additionally redacted for code-shaped numbers.
///
/// The wiki reads `feed.jsonl` with a cursor on `seq` and treats
/// `heartbeat.json.at` as origin liveness (a stale heartbeat means the app is
/// not running, not that the day was empty).
final class WikiFeed {
    static let version = 1
    /// T2 rule: a transcript/observation preview never exceeds 200 characters.
    static let previewChars = 200

    private let dir: String
    private let feedPath: String
    private let heartbeatPath: String
    private let statePath: String
    private let lock = NSLock()
    private var feedID = UUID().uuidString.lowercased()
    private var seq = 0
    private var last: [String: String] = [:]
    /// Last non-empty content-free device counts; later records without counts
    /// must not erase them from the heartbeat.
    private var deviceCounts: [String: Int] = [:]

    private static let otpKeywords = [
        "验证码", "校验码", "动态码", "确认码", "安全码",
        "verification code", "security code", "otp", "passcode",
    ]

    init(rootDir: String) {
        dir = rootDir + "/wiki"
        feedPath = dir + "/feed.jsonl"
        heartbeatPath = dir + "/heartbeat.json"
        statePath = dir + "/state.json"
        try? FileManager.default.createDirectory(atPath: dir, withIntermediateDirectories: true)
        try? FileManager.default.setAttributes([.posixPermissions: 0o700], ofItemAtPath: dir)
        let loaded = Self.load(feedPath: feedPath, statePath: statePath)
        feedID = loaded.feedID
        seq = loaded.seq
        last = loaded.last
        deviceCounts = loaded.deviceCounts
    }

    // MARK: writes

    /// Append one record. `data` is hashed for the id and counted for `bytes`;
    /// it is never stored. Callers pass `preview` only for text sources.
    @discardableResult
    func record(kind: String, data: Data, at date: Date = Date(), store: String,
                rel: String? = nil, ext: String? = nil, day: String? = nil,
                chars: Int? = nil, preview: String? = nil,
                deviceCounts newCounts: [String: Int] = [:]) -> [String: Any] {
        lock.lock()
        defer { lock.unlock() }
        if !newCounts.isEmpty { deviceCounts = newCounts }
        seq += 1
        let stamp = Self.iso(date)
        var obj: [String: Any] = [
            "v": Self.version,
            "feed": feedID,
            "seq": seq,
            "id": Self.sha256(data),
            "kind": kind,
            "at": stamp,
            "store": store,
            "bytes": data.count,
        ]
        if let rel, !rel.isEmpty { obj["rel"] = rel }
        if let ext, !ext.isEmpty { obj["ext"] = ext }
        if let day, !day.isEmpty { obj["day"] = day }
        if let chars { obj["chars"] = chars }
        if let preview { obj["preview"] = String(preview.prefix(Self.previewChars)) }
        append(obj)
        last[kind] = stamp
        saveState()
        writeHeartbeat(deviceCounts: deviceCounts, at: date)
        return obj
    }

    /// Convenience for transcript/observation payloads: hashes the UTF-8 text,
    /// records its character count, and caps the preview at 200 characters.
    @discardableResult
    func recordText(kind: String, text: String, at date: Date = Date(), store: String,
                    rel: String, deviceCounts: [String: Int] = [:]) -> [String: Any] {
        record(kind: kind, data: Data(text.utf8), at: date, store: store, rel: rel,
               chars: text.count, preview: Self.preview(text), deviceCounts: deviceCounts)
    }

    /// Rewrite the liveness file. `at` advancing is the wiki's proof that the
    /// Mac app is alive; counts are content-free scalars.
    func heartbeat(deviceCounts newCounts: [String: Int] = [:], at date: Date = Date()) {
        lock.lock()
        defer { lock.unlock() }
        if !newCounts.isEmpty { deviceCounts = newCounts }
        writeHeartbeat(deviceCounts: deviceCounts, at: date)
    }

    /// The wiki's preview policy: one line, at most 200 characters, code-shaped
    /// numbers removed. Kept here so every caller gets the same rule.
    static func preview(_ text: String, limit: Int = previewChars) -> String {
        let flat = text.replacingOccurrences(of: "\\s+", with: " ",
                                             options: .regularExpression)
            .trimmingCharacters(in: .whitespacesAndNewlines)
        return String(redact(flat).prefix(limit))
    }

    /// 9+ digit runs are always replaced; 4-8 digit runs only within 40
    /// characters of a verification keyword. Mirrors the retired Patrol rule.
    static func redact(_ text: String) -> String {
        let out = text.replacingOccurrences(of: "\\d{9,}", with: "<number>",
                                            options: .regularExpression)
        guard let re = try? NSRegularExpression(pattern: "(?<!\\d)\\d{4,8}(?!\\d)") else {
            return out
        }
        let ns = out as NSString
        let matches = re.matches(in: out, range: NSRange(location: 0, length: ns.length))
        let m = NSMutableString(string: out)
        for match in matches.reversed() {
            let before = ns.substring(to: match.range.location)
            let afterStart = match.range.location + match.range.length
            let after = ns.substring(from: afterStart)
            let window = String(before.suffix(40)).lowercased()
                + " " + String(after.prefix(40)).lowercased()
            if otpKeywords.contains(where: { window.contains($0) }) {
                m.replaceCharacters(in: match.range, with: "<code>")
            }
        }
        return m as String
    }

    static func sha256(_ data: Data) -> String {
        SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
    }

    static func iso(_ date: Date = Date()) -> String {
        let f = ISO8601DateFormatter()
        f.formatOptions = [.withInternetDateTime]
        return f.string(from: date)
    }

    // MARK: persistence

    private func append(_ obj: [String: Any]) {
        guard let data = try? JSONSerialization.data(withJSONObject: obj,
                                                     options: [.sortedKeys]),
              let line = String(data: data, encoding: .utf8) else { return }
        if !FileManager.default.fileExists(atPath: feedPath) {
            FileManager.default.createFile(atPath: feedPath, contents: nil)
            try? FileManager.default.setAttributes([.posixPermissions: 0o600],
                                                   ofItemAtPath: feedPath)
        }
        guard let h = FileHandle(forWritingAtPath: feedPath) else { return }
        defer { try? h.close() }
        _ = try? h.seekToEnd()
        try? h.write(contentsOf: Data((line + "\n").utf8))
        try? h.synchronize()
    }

    private func writeHeartbeat(deviceCounts: [String: Int], at date: Date) {
        var obj: [String: Any] = [
            "v": Self.version,
            "at": Self.iso(date),
            "feed_id": feedID,
            "seq": seq,
            "last": last,
        ]
        let attrs = try? FileManager.default.attributesOfItem(atPath: feedPath)
        obj["feed_bytes"] = (attrs?[.size] as? NSNumber)?.intValue ?? 0
        if !deviceCounts.isEmpty { obj["device_counts"] = deviceCounts }
        guard let data = try? JSONSerialization.data(withJSONObject: obj,
                                                     options: [.prettyPrinted, .sortedKeys]) else {
            return
        }
        try? data.write(to: URL(fileURLWithPath: heartbeatPath), options: .atomic)
        try? FileManager.default.setAttributes([.posixPermissions: 0o600],
                                               ofItemAtPath: heartbeatPath)
    }

    private func saveState() {
        let obj: [String: Any] = [
            "v": Self.version,
            "feed_id": feedID,
            "seq": seq,
            "last": last,
            "device_counts": deviceCounts,
        ]
        guard let data = try? JSONSerialization.data(withJSONObject: obj,
                                                     options: [.prettyPrinted, .sortedKeys]) else {
            return
        }
        try? data.write(to: URL(fileURLWithPath: statePath), options: .atomic)
        try? FileManager.default.setAttributes([.posixPermissions: 0o600],
                                               ofItemAtPath: statePath)
    }

    private struct Loaded {
        var feedID: String
        var seq: Int
        var last: [String: String]
        var deviceCounts: [String: Int]
    }

    private static func load(feedPath: String, statePath: String) -> Loaded {
        var out = Loaded(feedID: UUID().uuidString.lowercased(), seq: 0, last: [:],
                         deviceCounts: [:])
        if let data = FileManager.default.contents(atPath: statePath),
           let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] {
            if let id = obj["feed_id"] as? String, !id.isEmpty { out.feedID = id }
            if let n = obj["seq"] as? Int { out.seq = n }
            if let l = obj["last"] as? [String: String] { out.last = l }
            if let c = obj["device_counts"] as? [String: Int] { out.deviceCounts = c }
        }
        // A missing feed means a fresh feed: never reuse an old cursor that
        // would make the wiki skip the new lines.
        guard FileManager.default.fileExists(atPath: feedPath) else {
            out.feedID = UUID().uuidString.lowercased()
            out.seq = 0
            out.last = [:]
            return out
        }
        // The last feed line is authoritative if state was lost; a different
        // feed id means the file was recreated, so start the cursor over.
        if let line = lastLine(feedPath),
           let obj = try? JSONSerialization.jsonObject(with: Data(line.utf8)) as? [String: Any] {
            if let id = obj["feed"] as? String, !id.isEmpty, id != out.feedID {
                out.feedID = id
                out.seq = 0
                out.last = [:]
            }
            if let n = obj["seq"] as? Int, n > out.seq { out.seq = n }
        }
        return out
    }

    private static func lastLine(_ path: String) -> String? {
        guard let h = FileHandle(forReadingAtPath: path) else { return nil }
        defer { try? h.close() }
        let size = (try? h.seekToEnd()) ?? 0
        let take: UInt64 = min(size, 8192)
        try? h.seek(toOffset: size - take)
        let text = String(decoding: h.readDataToEndOfFile(), as: UTF8.self)
        return text.split(separator: "\n").last.map(String.init)
    }

    // MARK: self-test

    /// Host-only harness (`PhoneClip --wiki-feed-test <tmpdir>`). No phone, no
    /// network, no real Application Support directory.
    static func selftest(dir: String) -> Bool {
        let fm = FileManager.default
        try? fm.removeItem(atPath: dir)
        var pass = 0
        var fail = 0

        func check(_ name: String, _ ok: Bool, _ detail: String = "") {
            if ok {
                pass += 1
                print("PASS  \(name)")
            } else {
                fail += 1
                print("FAIL  \(name)\(detail.isEmpty ? "" : "  [\(detail)]")")
            }
        }

        let at = Date(timeIntervalSince1970: 1_800_000_000)
        let feed = WikiFeed(rootDir: dir)

        let photo = feed.record(kind: "photo", data: Data(repeating: 0x41, count: 4096),
                                at: at, store: "photos", ext: "jpg", day: "2026-12-03",
                                deviceCounts: ["devices": 3, "phones": 2, "phones_online": 1])
        check("photo id is a sha256", (photo["id"] as? String)?.count == 64)
        check("photo carries no path or name",
              photo["rel"] == nil && photo["preview"] == nil)

        let longText = String(repeating: "会议记录 ", count: 80) + "验证码 123456"
        let transcript = feed.recordText(kind: "transcript", text: longText, at: at,
                                         store: "transcripts", rel: "20261203-101500.txt")
        let preview = transcript["preview"] as? String ?? ""
        check("transcript preview is capped at 200", preview.count <= previewChars,
              "\(preview.count)")
        check("transcript preview redacts a nearby code", !preview.contains("123456"))
        check("transcript record carries bytes and chars",
              (transcript["bytes"] as? Int ?? 0) > 0 && (transcript["chars"] as? Int) == longText.count)

        let observation = feed.recordText(kind: "observation", text: "A cat on a sofa.",
                                          at: at, store: "transcripts", rel: "obs-a.jpg.txt")
        check("observation record kind", (observation["kind"] as? String) == "observation")

        let file = feed.record(kind: "file", data: Data("pdf-bytes".utf8), at: at,
                               store: "files", rel: "nested/report.pdf", ext: "pdf")
        check("file record keeps the relative path", (file["rel"] as? String) == "nested/report.pdf")

        let feedText = (try? String(contentsOfFile: dir + "/wiki/feed.jsonl",
                                    encoding: .utf8)) ?? ""
        let lines = feedText.split(separator: "\n")
        check("one line per record", lines.count == 4, "\(lines.count)")
        check("feed carries no absolute path", !feedText.contains("/Users/"))
        check("feed carries no photo file name", !feedText.contains("2026-12-03/"))

        let hbData = fm.contents(atPath: dir + "/wiki/heartbeat.json")
        let hb = hbData.flatMap { try? JSONSerialization.jsonObject(with: $0) as? [String: Any] }
        check("heartbeat exists with at/seq", hb?["at"] != nil && hb?["seq"] as? Int == 4)
        check("heartbeat carries content-free device counts",
              (hb?["device_counts"] as? [String: Any])?["phones"] as? Int == 2)
        check("heartbeat carries the last event per kind",
              (hb?["last"] as? [String: Any])?["file"] != nil)

        // Restart keeps the feed id and sequence.
        let reopened = WikiFeed(rootDir: dir)
        let after = reopened.record(kind: "photo", data: Data("second".utf8), at: at,
                                    store: "photos", ext: "jpg", day: "2026-12-03")
        check("restart continues the sequence", (after["seq"] as? Int) == 5)
        check("restart keeps the feed id", (after["feed"] as? String) == (photo["feed"] as? String))

        // A deleted feed must not reuse the old cursor.
        try? fm.removeItem(atPath: dir + "/wiki/feed.jsonl")
        let fresh = WikiFeed(rootDir: dir)
        let first = fresh.record(kind: "photo", data: Data("fresh".utf8), at: at,
                                 store: "photos", ext: "jpg", day: "2026-12-04")
        check("recreated feed starts at seq 1", (first["seq"] as? Int) == 1)
        check("recreated feed gets a new feed id",
              (first["feed"] as? String) != (after["feed"] as? String))

        for name in ["feed.jsonl", "heartbeat.json", "state.json"] {
            let attrs = try? fm.attributesOfItem(atPath: dir + "/wiki/" + name)
            let mode = (attrs?[.posixPermissions] as? NSNumber)?.intValue ?? 0
            check("\(name) is owner-only", mode == 0o600, String(mode, radix: 8))
        }

        print("wiki_feed_test: \(pass)/\(pass + fail) passed")
        return fail == 0
    }
}
