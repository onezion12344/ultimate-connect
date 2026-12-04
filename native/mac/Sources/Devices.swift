import Foundation

/// The device list every endpoint reads. Phones report identity, capabilities and
/// runtime on every heartbeat; the Mac is synthesised from its own host and is
/// always present while the server is running.
final class DeviceRegistry {
    /// A phone that misses two 4-minute long-poll cycles is offline.
    static let onlineWindow: Int64 = 8 * 60

    private struct Entry {
        var id: String
        var kind: String
        /// Last name the device reported for itself.
        var name: String
        /// Explicit rename from another device; wins until reset to the reported name.
        var custom: String?
        var addr: String
        var caps: [String]
        var runtime: [String: Any]
        var lastSeen: Int64
        /// Owner presence reported by the phone: "busy" | "idle" | nil (unknown).
        var presence: String?
        /// Epoch seconds when the device says the current state began.
        var presenceSince: Int64
    }

    private let path: String
    private let lock = NSLock()
    private var entries: [String: Entry] = [:]
    private var lastSave: Int64 = 0

    /// Set by the server whenever its address or port changes. Read from both
    /// the server queue and the menu; guard it with the registry lock.
    private var macAddrValue = "127.0.0.1:47411"
    var macAddr: String {
        get { lock.lock(); defer { lock.unlock() }; return macAddrValue }
        set { lock.lock(); macAddrValue = newValue; lock.unlock() }
    }

    init(rootDir: String) {
        path = rootDir + "/devices.json"
        load()
    }

    // MARK: identity

    /// Hasher is seeded per process, so use FNV-1a for a stable machine id.
    static func macID() -> String {
        var h: UInt64 = 0xcbf29ce484222325
        for b in ProcessInfo.processInfo.hostName.utf8 {
            h ^= UInt64(b)
            h = h &* 0x100000001b3
        }
        return "mac-" + String(String(format: "%016llx", h).prefix(8))
    }

    static func macName() -> String {
        var n = ProcessInfo.processInfo.hostName
        if n.hasSuffix(".local") { n = String(n.dropLast(6)) }
        return n.isEmpty ? "Mac" : n
    }

    // MARK: mutation

    /// Read one device's presence without the lock held by the caller.
    func presence(id: String) -> (state: String, since: Int64) {
        lock.lock()
        defer { lock.unlock() }
        guard let e = entries[id] else { return ("unknown", 0) }
        return (e.presence ?? "unknown", e.presenceSince)
    }

    func touch(id: String, kind: String, name: String, addr: String,
               caps: [String], runtime: [String: Any],
               presence: String? = nil, presenceSince: Int64 = 0) {
        let id = id.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !id.isEmpty, id.count <= 80 else { return }
        let now = Int64(Date().timeIntervalSince1970)
        lock.lock()
        let prev = entries[id]
        var e = prev ?? Entry(id: id, kind: kind, name: name, custom: nil,
                              addr: addr, caps: caps, runtime: runtime,
                              lastSeen: now, presence: nil, presenceSince: 0)
        if !kind.isEmpty { e.kind = kind }
        // A reported name that differs from last time means the device renamed
        // itself; that rename overrides an earlier Mac-side one.
        if !name.isEmpty && name != e.name {
            e.name = name
            e.custom = nil
        }
        if !addr.isEmpty { e.addr = addr }
        if !caps.isEmpty { e.caps = caps }
        if !runtime.isEmpty { e.runtime = runtime }
        if let p = presence, (p == "busy" || p == "idle") {
            if p != e.presence {
                // Trust the phone's own transition stamp; fall back to receipt
                // time when it did not send one.
                e.presence = p
                e.presenceSince = presenceSince > 0 ? presenceSince : now
            } else if e.presenceSince == 0 && presenceSince > 0 {
                e.presenceSince = presenceSince
            }
        }
        e.lastSeen = now
        entries[id] = e
        lock.unlock()
        let structural = prev == nil || prev!.kind != e.kind || prev!.name != e.name
            || prev!.custom != e.custom || prev!.addr != e.addr
            || prev!.caps != e.caps
            || prev!.presence != e.presence
            || prev!.presenceSince != e.presenceSince
            || !(prev!.runtime as NSDictionary).isEqual(e.runtime)
        // A heartbeat only moves lastSeen; do not rewrite the file every cycle.
        // A structural change is written now — deferring it could let a later
        // lastSeen-only touch swallow it behind the long interval.
        save(minInterval: structural ? 0 : 300)
    }

    @discardableResult
    func rename(id: String, name: String) -> Bool {
        let name = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard id != Self.macID(), !name.isEmpty, name.count <= 60 else { return false }
        lock.lock()
        guard var e = entries[id] else { lock.unlock(); return false }
        // Renaming back to the name the device reports clears the override, so the
        // device's own future renames take effect again.
        e.custom = name == e.name ? nil : name
        entries[id] = e
        lock.unlock()
        save(minInterval: 0)
        return true
    }

    @discardableResult
    func remove(id: String) -> Bool {
        guard id != Self.macID() else { return false }
        lock.lock()
        let had = entries.removeValue(forKey: id) != nil
        lock.unlock()
        if had { save(minInterval: 0) }
        return had
    }

    // MARK: read

    /// Newest still-online phone, or nil when none is online. The default target
    /// for sidecar commands so a stray second poller cannot take them.
    func newestOnlinePhoneID(now: Int64) -> String? {
        lock.lock()
        defer { lock.unlock() }
        return entries.values
            .filter { $0.kind == "phone" && now - $0.lastSeen <= Self.onlineWindow }
            .max { $0.lastSeen < $1.lastSeen }?
            .id
    }

    /// Content-free counts for the wiki heartbeat. No id, name, address,
    /// capability or runtime payload leaves this call. The Mac is always
    /// counted, matching /v1/devices.
    func counts() -> (devices: Int, phones: Int, phonesOnline: Int) {
        let now = Int64(Date().timeIntervalSince1970)
        lock.lock()
        defer { lock.unlock() }
        let phones = entries.values.filter { $0.kind == "phone" }
        let online = phones.filter { now - $0.lastSeen <= Self.onlineWindow }.count
        return (entries.count + 1, phones.count, online)
    }

    func list() -> [[String: Any]] {
        let now = Int64(Date().timeIntervalSince1970)
        var rows: [[String: Any]] = []
        rows.append([
            "id": Self.macID(),
            "kind": "mac",
            "name": Self.macName(),
            "online": true,
            "last_seen": now,
            "addr": macAddr,
            "caps": ["clipboard", "files", "index", "album"],
            "runtime": [String: Any](),
        ])
        lock.lock()
        let snapshot = Array(entries.values)
        lock.unlock()
        for e in snapshot {
            rows.append([
                "id": e.id,
                "kind": e.kind,
                "name": e.custom ?? e.name,
                "online": now - e.lastSeen <= Self.onlineWindow,
                "last_seen": e.lastSeen,
                "addr": e.addr,
                "caps": e.caps,
                "runtime": e.runtime,
                "presence": [
                    "state": e.presence ?? "unknown",
                    "since": e.presenceSince,
                ],
            ])
        }
        rows.sort { a, b in
            let am = (a["kind"] as? String) == "mac"
            let bm = (b["kind"] as? String) == "mac"
            if am != bm { return am }
            let ao = a["online"] as? Bool ?? false
            let bo = b["online"] as? Bool ?? false
            if ao != bo { return ao }
            return (a["last_seen"] as? Int64 ?? 0) > (b["last_seen"] as? Int64 ?? 0)
        }
        return rows
    }

    // MARK: persistence

    private func load() {
        guard let data = FileManager.default.contents(atPath: path),
              let arr = try? JSONSerialization.jsonObject(with: data) as? [[String: Any]] else {
            return
        }
        for o in arr {
            guard let id = o["id"] as? String, !id.isEmpty else { continue }
            let caps = (o["caps"] as? [Any])?.compactMap { $0 as? String } ?? []
            let runtime = o["runtime"] as? [String: Any] ?? [:]
            let pr = o["presence"] as? [String: Any]
            let pState = pr?["state"] as? String
            entries[id] = Entry(
                id: id,
                kind: o["kind"] as? String ?? "phone",
                name: o["name"] as? String ?? id,
                custom: o["custom"] as? String,
                addr: o["addr"] as? String ?? "",
                caps: caps,
                runtime: runtime,
                lastSeen: o["last_seen"] as? Int64 ?? 0,
                presence: (pState == "busy" || pState == "idle") ? pState : nil,
                presenceSince: pr?["since"] as? Int64 ?? 0)
        }
    }

    private func save(minInterval: Int64) {
        let now = Int64(Date().timeIntervalSince1970)
        lock.lock()
        if now - lastSave < minInterval {
            lock.unlock()
            return
        }
        lastSave = now
        let snapshot = Array(entries.values)
        lock.unlock()
        let arr: [[String: Any]] = snapshot.map { e in
            var o: [String: Any] = ["id": e.id, "kind": e.kind, "name": e.name,
                                    "addr": e.addr, "caps": e.caps,
                                    "runtime": e.runtime, "last_seen": e.lastSeen]
            if let custom = e.custom { o["custom"] = custom }
            if e.presence != nil || e.presenceSince > 0 {
                o["presence"] = ["state": e.presence ?? "unknown",
                                 "since": e.presenceSince]
            }
            return o
        }
        guard let data = try? JSONSerialization.data(withJSONObject: arr,
                                                     options: [.prettyPrinted, .sortedKeys]) else {
            return
        }
        try? data.write(to: URL(fileURLWithPath: path), options: .atomic)
        try? FileManager.default.setAttributes([.posixPermissions: 0o600],
                                               ofItemAtPath: path)
    }
}
