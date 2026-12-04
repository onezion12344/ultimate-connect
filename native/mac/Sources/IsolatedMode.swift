import Darwin
import Foundation

/// Fail-closed rules for `--isolated-root`. A process that opts into isolated
/// mode may only touch a private directory under the user's temporary
/// directory; any violation is a launch error, never a fallback to production
/// paths, the live config, the general pasteboard, or a wildcard listener.
enum IsolatedMode {
    /// Unprivileged ports only. The test harness picks a free ephemeral port.
    static let portRange = 1024...65535

    /// The port a normal launch falls back to. An isolated run must never bind
    /// it: that would either collide with the owner's live daemon or silently
    /// impersonate it.
    static let productionPort = 47411

    /// Absolute path with `.`/`..` removed and every symlink resolved, so
    /// prefix checks cannot be fooled by a symlinked component. Resolution is
    /// component-by-component because Foundation's `resolvingSymlinksInPath`
    /// leaves symlinks unresolved when the trailing components do not exist
    /// yet — exactly the case where a fixture dir would be created through a
    /// link that points outside the root. `standardizedFileURL` cannot be used
    /// here either: on macOS it resolves `/private/var` back to the `/var`
    /// symlink and would loop. Returns nil on a symlink loop so callers fail
    /// closed.
    static func canonical(_ path: String) -> String? {
        let abs = path.hasPrefix("/") ? path : URL(fileURLWithPath: path).path
        return resolve(normalize(abs), hops: 0)
    }

    /// Lexical `.`/`..` removal. No filesystem access, so it cannot reintroduce
    /// a symlink Foundation prefers.
    private static func normalize(_ path: String) -> String {
        var out: [String] = []
        for part in path.split(separator: "/") {
            switch part {
            case ".":
                continue
            case "..":
                if !out.isEmpty { out.removeLast() }
            default:
                out.append(String(part))
            }
        }
        return "/" + out.joined(separator: "/")
    }

    private static func resolve(_ std: String, hops: Int) -> String? {
        guard hops <= 40 else { return nil }
        guard std != "/" else { return "/" }
        let comps = std.split(separator: "/").map(String.init)
        var resolved = ""
        for (i, c) in comps.enumerated() {
            let next = resolved + "/" + c
            if let attrs = try? FileManager.default.attributesOfItem(atPath: next),
               (attrs[.type] as? FileAttributeType) == .typeSymbolicLink {
                guard let dest = try? FileManager.default.destinationOfSymbolicLink(atPath: next) else {
                    return nil
                }
                // Never build a leading "//": a double slash is
                // implementation-defined and can send resolution back to the
                // original link.
                let base: String
                if dest.hasPrefix("/") {
                    base = dest
                } else if resolved.isEmpty {
                    base = "/" + dest
                } else {
                    base = resolved + "/" + dest
                }
                let rest = comps[(i + 1)...].joined(separator: "/")
                let combined = rest.isEmpty ? base : base + "/" + rest
                return resolve(normalize(combined), hops: hops + 1)
            }
            resolved = next
        }
        return resolved.isEmpty ? "/" : resolved
    }

    /// A dedicated, owner-only directory strictly below NSTemporaryDirectory().
    static func isPrivateTempRoot(_ raw: String) -> Bool {
        guard raw.hasPrefix("/"),
              let root = canonical(raw),
              let temp = canonical(NSTemporaryDirectory()) else { return false }
        let tempPrefix = temp.hasSuffix("/") ? temp : temp + "/"
        guard root != temp, root.hasPrefix(tempPrefix) else { return false }
        guard let attrs = try? FileManager.default.attributesOfItem(atPath: root),
              (attrs[.type] as? FileAttributeType) == .typeDirectory,
              (attrs[.ownerAccountID] as? NSNumber)?.intValue == Int(getuid()),
              let perms = (attrs[.posixPermissions] as? NSNumber)?.intValue,
              perms & 0o077 == 0 else { return false }
        return true
    }

    /// True when `raw` is the root itself or a descendant after resolution.
    static func isInside(_ raw: String, root: String) -> Bool {
        guard raw.hasPrefix("/"), root.hasPrefix("/"),
              let r = canonical(root), let p = canonical(raw) else { return false }
        return p == r || p.hasPrefix(r.hasSuffix("/") ? r : r + "/")
    }

    static func isValidPort(_ p: Int) -> Bool {
        portRange.contains(p) && p != productionPort
    }

    static func validatedPort(_ raw: String?) -> Int? {
        guard let raw, !raw.isEmpty, let p = Int(raw), isValidPort(p) else { return nil }
        return p
    }

    /// Fixture destinations must be real children of the root: not the root
    /// itself (which aliases config.json and the cache), not config.json, and
    /// not another role's path. Anything else would let one fixture overwrite
    /// another or the instance's own config.
    static func fixturePathsAreDistinct(_ paths: [String], root: String) -> Bool {
        guard let r = canonical(root), let cfg = canonical(root + "/config.json") else {
            return false
        }
        var seen = Set<String>()
        for raw in paths {
            guard let p = canonical(raw) else { return false }
            guard p != r, p != cfg, isInside(p, root: r) else { return false }
            guard seen.insert(p).inserted else { return false }
        }
        return true
    }
}
