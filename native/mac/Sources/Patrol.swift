// DEPRECATED (2026-12-03): the Mac app no longer schedules Patrol or writes
// the personal wiki. The wiki reads `WikiFeed` (wiki/feed.jsonl plus
// heartbeat.json), and WikiFeed is the only wiki writer. This core is kept
// only for its host harness (tests/patrol_test.sh) until the next cleanup
// removes it; nothing in the app calls `run`.
import Foundation
import CryptoKit

/// One file candidate for the daily patrol digest.
struct PatrolItem {
    let path: String
    let name: String
    let hash: String
    let kind: String        // "photo" | "transcript"
    let excerpt: String
}

/// A source that cannot be read is an error, not an empty day: the caller must leave
/// the daily state untouched instead of marking the day done.
enum PatrolSourceError: Error {
    case unreadable(String)
}

/// Supplies candidate items modified at/after `cutoff`. The shipped source walks the
/// local folders that receive the phone's photos and transcripts. Collection sits
/// behind this seam so a future sidecar-backed source — the phone's `list` result
/// already carries name/size/mtime — can be injected without changing the dedupe,
/// render, or merge rules. Nothing in this file performs network I/O, which is what
/// keeps every rule branch host-testable.
protocol PatrolSource {
    func items(since cutoff: Date) throws -> [PatrolItem]
}

/// The shipped source: recursive photo scan plus a flat transcript scan over the Mac
/// folders that receive phone uploads. Both folders must exist and be listable; a
/// missing folder throws so a failed scan is never mistaken for an empty day.
struct DirectoryPatrolSource: PatrolSource {
    let photosDir: String
    let transcriptsDir: String

    func items(since cutoff: Date) throws -> [PatrolItem] {
        let photos = try Patrol.scanPhotos(photosDir, cutoff: cutoff)
        let trans = try Patrol.scanTranscripts(transcriptsDir, cutoff: cutoff)
        return photos + trans
    }
}

/// Scans received photos/transcripts, dedupes by content hash, and merges one managed
/// block into the personal wiki's inbox. Nothing is ever deleted from the wiki.
final class Patrol {
    private struct State: Codable {
        var seen: [String: Double] = [:]
        var lastRun: Double = 0
        var lastWritten: Int = 0
    }

    private let rootDir: String
    private let statePath: String
    private let lock = NSLock()

    private static let keywords = [
        "验证码", "校验码", "动态码", "确认码", "安全码",
        "verification code", "security code", "otp", "passcode",
    ]
    private static let photoExts: Set<String> = [
        "jpg", "jpeg", "png", "heic", "heif", "webp",
    ]
    private static let blockStart = "<!-- phoneclip:patrol:start -->"
    private static let blockEnd = "<!-- phoneclip:patrol:end -->"

    init(rootDir: String) {
        self.rootDir = rootDir
        let dir = rootDir + "/patrol"
        try? FileManager.default.createDirectory(atPath: dir, withIntermediateDirectories: true)
        self.statePath = dir + "/state.json"
    }

    // MARK: run

    /// Scan the local receive folders (the shipped source) and merge fresh items.
    func run(photosDir: String, transcriptsDir: String, wikiDir: String) -> [String: Any] {
        run(source: DirectoryPatrolSource(photosDir: photosDir,
                                          transcriptsDir: transcriptsDir),
            wikiDir: wikiDir)
    }

    /// Core run: collect from an injected source, dedupe against state, render, merge.
    /// A missing/unset wiki is a normal error and never marks the day as done.
    func run(source: PatrolSource, wikiDir: String) -> [String: Any] {
        guard !wikiDir.isEmpty else { return ["ok": false, "error": "wiki_dir"] }
        var isDir: ObjCBool = false
        guard FileManager.default.fileExists(atPath: wikiDir, isDirectory: &isDir),
              isDir.boolValue else {
            return ["ok": false, "error": "wiki_missing"]
        }
        let inbox = wikiDir + "/inbox.md"

        let now = Date()
        let cutoff = now.addingTimeInterval(-48 * 3600)
        let items: [PatrolItem]
        do {
            items = try source.items(since: cutoff)
        } catch {
            // A failed scan must not mark the day as done: leave state untouched.
            return ["ok": false, "error": "source"]
        }

        lock.lock()
        let (loaded, recovered) = loadState()
        var state = loaded
        state.seen = state.seen.filter { now.timeIntervalSince1970 - $0.value < 30 * 86400 }
        let fresh = items.filter { state.seen[$0.hash] == nil }
        lock.unlock()

        if fresh.isEmpty {
            lock.lock()
            state.lastRun = now.timeIntervalSince1970
            state.lastWritten = 0
            saveState(state)
            lock.unlock()
            var res: [String: Any] = ["ok": true, "written": 0, "scanned": items.count]
            if recovered { res["state_recovered"] = true }
            return res
        }

        let block = render(fresh, now: now)
        do {
            try merge(block, into: inbox)
        } catch {
            var res: [String: Any] = ["ok": false, "error": "write"]
            if recovered { res["state_recovered"] = true }
            return res
        }

        lock.lock()
        for f in fresh { state.seen[f.hash] = now.timeIntervalSince1970 }
        state.lastRun = now.timeIntervalSince1970
        state.lastWritten = fresh.count
        saveState(state)
        lock.unlock()
        var res: [String: Any] = ["ok": true, "written": fresh.count,
                                  "scanned": items.count, "inbox": inbox]
        if recovered { res["state_recovered"] = true }
        return res
    }

    func stats() -> [String: Any] {
        lock.lock()
        defer { lock.unlock() }
        let (s, _) = loadState()
        return ["last_run": s.lastRun, "seen": s.seen.count, "last_written": s.lastWritten]
    }

    func lastRunDay() -> String {
        lock.lock()
        defer { lock.unlock() }
        let (s, _) = loadState()
        guard s.lastRun > 0 else { return "" }
        return Self.dayString(Date(timeIntervalSince1970: s.lastRun))
    }

    // MARK: schedule

    /// Daily-tick rule (plan Task 3): run at/after the configured local hour, at most
    /// once per local day. Kept as a pure function here so the boundaries are
    /// host-testable; the Server wiring belongs to the round that owns Server.swift.
    static func shouldRun(now: Date, hour: Int, lastRunDay: String) -> Bool {
        Calendar.current.component(.hour, from: now) >= hour
            && lastRunDay != dayString(now)
    }

    static func dayString(_ date: Date) -> String {
        let f = DateFormatter()
        f.dateFormat = "yyyy-MM-dd"
        return f.string(from: date)
    }

    // MARK: scanning

    fileprivate static func scanPhotos(_ dir: String, cutoff: Date) throws -> [PatrolItem] {
        var isDir: ObjCBool = false
        guard FileManager.default.fileExists(atPath: dir, isDirectory: &isDir), isDir.boolValue,
              let e = FileManager.default.enumerator(atPath: dir) else {
            throw PatrolSourceError.unreadable(dir)
        }
        var out: [PatrolItem] = []
        for case let rel as String in e {
            if out.count >= 200 { break }
            let ext = (rel as NSString).pathExtension.lowercased()
            guard photoExts.contains(ext) else { continue }
            let path = dir + "/" + rel
            guard let mtime = mtime(path), mtime >= cutoff else { continue }
            guard let h = sha256(path) else { continue }
            out.append(PatrolItem(path: path, name: rel, hash: h, kind: "photo", excerpt: ""))
        }
        return out.sorted { $0.name < $1.name }
    }

    fileprivate static func scanTranscripts(_ dir: String, cutoff: Date) throws -> [PatrolItem] {
        var isDir: ObjCBool = false
        guard FileManager.default.fileExists(atPath: dir, isDirectory: &isDir), isDir.boolValue,
              let names = try? FileManager.default.contentsOfDirectory(atPath: dir) else {
            throw PatrolSourceError.unreadable(dir)
        }
        var out: [PatrolItem] = []
        for name in names {
            if out.count >= 200 { break }
            if !name.lowercased().hasSuffix(".txt") { continue }
            if name.hasPrefix("pc-settings-backup") || name.contains("gallery-probe") { continue }
            let path = dir + "/" + name
            guard let mtime = mtime(path), mtime >= cutoff else { continue }
            guard let h = sha256(path) else { continue }
            let excerpt = excerpt(path)
            out.append(PatrolItem(path: path, name: name, hash: h, kind: "transcript",
                                  excerpt: excerpt))
        }
        return out.sorted { $0.name < $1.name }
    }

    private static func mtime(_ path: String) -> Date? {
        (try? FileManager.default.attributesOfItem(atPath: path))?[.modificationDate] as? Date
    }

    private static func sha256(_ path: String) -> String? {
        guard let h = FileHandle(forReadingAtPath: path) else { return nil }
        defer { try? h.close() }
        var hasher = SHA256()
        while true {
            let d = h.readData(ofLength: 1 << 20)
            if d.isEmpty { break }
            hasher.update(data: d)
        }
        return hasher.finalize().map { String(format: "%02x", $0) }.joined()
    }

    private static func excerpt(_ path: String) -> String {
        let data = (try? Data(contentsOf: URL(fileURLWithPath: path),
                              options: .mappedIfSafe)) ?? Data()
        let text = String(decoding: data.prefix(4000), as: UTF8.self)
        let flat = text.replacingOccurrences(of: "\\s+", with: " ",
                                             options: .regularExpression)
            .trimmingCharacters(in: .whitespaces)
        return String(redact(flat).prefix(160))
    }

    // MARK: redaction

    /// Redact 9+ digit runs always, and 4–8 digit runs when a verification keyword is
    /// within 40 characters on either side. Both directions are needed: "验证码 123456"
    /// and "123456 是您的验证码" are equally common phrasings.
    static func redact(_ text: String) -> String {
        let out = text.replacingOccurrences(of: "\\d{9,}", with: "<号码>",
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
            if keywords.contains(where: { window.contains($0) }) {
                m.replaceCharacters(in: match.range, with: "<数字>")
            }
        }
        return m as String
    }

    // MARK: rendering and merging

    private func render(_ items: [PatrolItem], now: Date) -> String {
        var lines = [Self.blockStart,
                     "### OneZion Connect 巡逻 · \(Self.dayString(now))", ""]
        let photos = items.filter { $0.kind == "photo" }
        let trans = items.filter { $0.kind == "transcript" }
        if !photos.isEmpty {
            lines.append("- 照片 \(photos.count) 张")
            for p in photos.prefix(20) {
                lines.append("  - `\(Self.withoutManagedMarkers(p.name))`")
            }
        }
        if !trans.isEmpty {
            lines.append("- 转录 \(trans.count) 条")
            for t in trans.prefix(20) {
                lines.append("  - `\(Self.withoutManagedMarkers(t.name))`："
                    + Self.withoutManagedMarkers(t.excerpt))
            }
        }
        lines.append(Self.blockEnd)
        return lines.joined(separator: "\n")
    }

    /// Item names and excerpts are untrusted text; a literal managed marker inside one
    /// would otherwise create a second boundary and corrupt the block.
    private static func withoutManagedMarkers(_ text: String) -> String {
        text.replacingOccurrences(of: blockStart, with: "")
            .replacingOccurrences(of: blockEnd, with: "")
    }

    private enum MergeError: Error {
        case unreadable
    }

    /// Merge the new block at the position of the first complete managed block. Every
    /// other managed block or stray marker outside it is stripped, so duplicated or
    /// malformed input converges back to exactly one block instead of growing. A
    /// missing inbox is created; an unreadable one aborts the run without writing.
    private func merge(_ block: String, into file: String) throws {
        var existing: String
        if FileManager.default.fileExists(atPath: file) {
            guard let text = try? String(contentsOfFile: file, encoding: .utf8) else {
                throw MergeError.unreadable
            }
            existing = text
        } else {
            existing = ""
        }

        if let s = existing.range(of: Self.blockStart) {
            let prefix = Self.stripManagedArtifacts(String(existing[..<s.lowerBound]))
            if let e = existing.range(of: Self.blockEnd,
                                      range: s.upperBound..<existing.endIndex) {
                let suffix = Self.stripManagedArtifacts(String(existing[e.upperBound...]))
                existing = prefix + block + suffix
            } else {
                // Unterminated managed block: replace it through end of file.
                existing = prefix + block
            }
        } else {
            var body = Self.stripManagedArtifacts(existing)
            if !body.isEmpty && !body.hasSuffix("\n") { body += "\n" }
            if !body.isEmpty { body += "\n" }
            existing = body + block + "\n"
        }
        try existing.write(toFile: file, atomically: true, encoding: .utf8)
    }

    /// Remove every managed block and any stray managed marker from `text`. Applied
    /// to the parts of inbox.md outside the block being replaced.
    private static func stripManagedArtifacts(_ text: String) -> String {
        var out = text
        while let s = out.range(of: blockStart) {
            if let e = out.range(of: blockEnd, range: s.upperBound..<out.endIndex) {
                out = String(out[..<s.lowerBound]) + String(out[e.upperBound...])
            } else {
                out = String(out[..<s.lowerBound])
            }
        }
        out = out.replacingOccurrences(of: blockStart, with: "")
        out = out.replacingOccurrences(of: blockEnd, with: "")
        return out
    }

    // MARK: state

    /// Returns the state plus whether a corrupt file had to be moved aside. A missing
    /// file is a normal first run; a corrupt one is preserved as
    /// `state.json.corrupt-<epoch>-<id>` (never silently overwritten) and reported so
    /// the caller can surface the recovery.
    private func loadState() -> (State, Bool) {
        guard FileManager.default.fileExists(atPath: statePath) else {
            return (State(), false)
        }
        if let d = FileManager.default.contents(atPath: statePath),
           let s = try? JSONDecoder().decode(State.self, from: d) {
            return (s, false)
        }
        let backup = statePath + ".corrupt-"
            + String(Int(Date().timeIntervalSince1970)) + "-"
            + String(UUID().uuidString.prefix(8))
        let moved = (try? FileManager.default.moveItem(atPath: statePath,
                                                       toPath: backup)) != nil
        return (State(), moved)
    }

    private func saveState(_ s: State) {
        let enc = JSONEncoder()
        enc.outputFormatting = [.prettyPrinted, .sortedKeys]
        guard let d = try? enc.encode(s) else { return }
        // .atomic writes a temp file and renames it over the old state, so a crash
        // mid-write can never leave truncated JSON behind.
        try? d.write(to: URL(fileURLWithPath: statePath), options: .atomic)
    }

    // MARK: self-test

    static func selftest(dir: String) -> Bool {
        let fm = FileManager.default
        try? fm.removeItem(atPath: dir)
        let photos = dir + "/photos/2026-11-29"
        let trans = dir + "/transcripts"
        let wiki = dir + "/wiki"
        for d in [photos, trans, wiki] {
            try? fm.createDirectory(atPath: d, withIntermediateDirectories: true)
        }
        _ = fm.createFile(atPath: photos + "/a.jpg", contents: Data("photo-bytes".utf8))
        let text = "会议记录：验证码 123456，订单号 987654321012。"
        try? Data(text.utf8).write(to: URL(fileURLWithPath: trans + "/t.txt"))
        try? "# Existing\n\nkeep me\n".write(toFile: wiki + "/inbox.md",
                                             atomically: true, encoding: .utf8)

        let p = Patrol(rootDir: dir)
        let r1 = p.run(photosDir: dir + "/photos", transcriptsDir: trans, wikiDir: wiki)
        guard (r1["ok"] as? Bool) == true, (r1["written"] as? Int) == 2 else {
            print("FAIL first run: \(r1)")
            return false
        }
        let inbox = (try? String(contentsOfFile: wiki + "/inbox.md",
                                 encoding: .utf8)) ?? ""
        guard inbox.contains("phoneclip:patrol:start"), inbox.contains("keep me") else {
            print("FAIL block or merge")
            return false
        }
        guard !inbox.contains("123456"), !inbox.contains("987654321012") else {
            print("FAIL redaction")
            return false
        }
        guard inbox.contains("a.jpg") else {
            print("FAIL photo name")
            return false
        }
        let r2 = p.run(photosDir: dir + "/photos", transcriptsDir: trans, wikiDir: wiki)
        guard (r2["ok"] as? Bool) == true, (r2["written"] as? Int) == 0 else {
            print("FAIL dedupe: \(r2)")
            return false
        }
        let missing = p.run(photosDir: dir + "/photos", transcriptsDir: trans, wikiDir: "")
        guard (missing["ok"] as? Bool) == false,
              (missing["error"] as? String) == "wiki_dir" else {
            print("FAIL wiki_dir guard: \(missing)")
            return false
        }
        print("patrol_test: 5/5 passed")
        return true
    }
}
