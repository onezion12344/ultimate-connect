#!/bin/bash
# Host tests for the daily patrol core. Compiles native/mac/Sources/Patrol.swift and an
# embedded harness with swiftc only — no full Mac app build, no phone, no network, no
# GUI. Covers the 48 h scan window, dedupe/state, empty day, both error paths, the
# once-a-day schedule rule, redaction, the managed-block merge, filters, and caps.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(dirname "$HERE")"
SRC="$ROOT/../mac/Sources/Patrol.swift"
[ -f "$SRC" ] || { echo "FAIL  missing $SRC"; exit 1; }

T=$(mktemp -d)
trap 'rm -rf "$T"' EXIT

cat > "$T/main.swift" <<'SWIFT'
import Foundation

// A stand-in for a future sidecar-backed source: proves the injected-source path
// reaches the same dedupe/render/merge logic with no network.
struct FakeSource: PatrolSource {
    func items(since cutoff: Date) throws -> [PatrolItem] {
        [PatrolItem(path: "/phone/DCIM/x.jpg", name: "x.jpg", hash: "fakehash",
                    kind: "photo", excerpt: "")]
    }
}

var pass = 0
var fail = 0

func report(_ ok: Bool, _ name: String, _ detail: String = "") {
    if ok {
        pass += 1
        print("PASS  \(name)")
    } else {
        fail += 1
        print("FAIL  \(name)\(detail.isEmpty ? "" : "  [\(detail)]")")
    }
}

let fm = FileManager.default

func ensureDir(_ p: String) {
    try? fm.createDirectory(atPath: p, withIntermediateDirectories: true)
}

func writeFile(_ p: String, _ text: String) {
    try? Data(text.utf8).write(to: URL(fileURLWithPath: p))
}

func writeAged(_ p: String, _ text: String, hoursAgo: Double) {
    writeFile(p, text)
    let d = Date().addingTimeInterval(-hoursAgo * 3600)
    try? fm.setAttributes([.modificationDate: d], ofItemAtPath: p)
}

func readFile(_ p: String) -> String {
    (try? String(contentsOfFile: p, encoding: .utf8)) ?? ""
}

func occurrences(_ needle: String, _ haystack: String) -> Int {
    haystack.components(separatedBy: needle).count - 1
}

let base = CommandLine.arguments.count > 1
    ? CommandLine.arguments[1]
    : (NSTemporaryDirectory() + "/patrol-host-" + UUID().uuidString)
ensureDir(base)

// ---------------------------------------------------------------- case 1: scan,
// window, merge, redaction, filters
let c1 = base + "/case1"
let photos = c1 + "/photos/2026-11-29"
let trans = c1 + "/transcripts"
let wiki = c1 + "/wiki"
ensureDir(photos)
ensureDir(trans)
ensureDir(wiki)

writeAged(photos + "/new.jpg", "photo-new", hoursAgo: 1)
writeAged(photos + "/edge-in.jpg", "photo-edge", hoursAgo: 47)
writeAged(photos + "/old.jpg", "photo-old", hoursAgo: 49)
writeAged(photos + "/upper.JPG", "photo-upper", hoursAgo: 2)
writeAged(photos + "/anim.gif", "photo-gif", hoursAgo: 1)

writeAged(trans + "/t-fresh.txt", "会议记录：验证码 123456，订单号 987654321012。", hoursAgo: 1)
writeAged(trans + "/t-boundary.txt", "边界内容 1234 保留", hoursAgo: 47)
writeAged(trans + "/t-old.txt", "旧内容 999999", hoursAgo: 49)
writeAged(trans + "/pc-settings-backup-2026.txt", "backup 1", hoursAgo: 1)
writeAged(trans + "/gallery-probe.txt", "probe 1", hoursAgo: 1)
writeAged(trans + "/note.md", "markdown 1", hoursAgo: 1)

writeFile(wiki + "/inbox.md", "# Existing\n\nkeep me\n")

let p1 = Patrol(rootDir: c1 + "/state")
let r1 = p1.run(photosDir: c1 + "/photos", transcriptsDir: trans, wikiDir: wiki)
report((r1["ok"] as? Bool) == true && (r1["written"] as? Int) == 5,
       "first run writes the 5 fresh in-window items", "\(r1)")
report((r1["scanned"] as? Int) == 5,
       "scan window: 47 h counts, 49 h does not, wrong extensions skipped", "\(r1)")

let inbox1 = readFile(wiki + "/inbox.md")
report(inbox1.hasPrefix("# Existing\n\nkeep me\n"),
       "existing wiki text is preserved above the block")
report(occurrences("<!-- phoneclip:patrol:start -->", inbox1) == 1
       && occurrences("<!-- phoneclip:patrol:end -->", inbox1) == 1,
       "exactly one managed block")
report(inbox1.contains("- 照片 3 张") && inbox1.contains("- 转录 2 条"),
       "digest counts match the scanned groups")
report(inbox1.contains("new.jpg") && inbox1.contains("edge-in.jpg")
       && inbox1.contains("upper.JPG"),
       "in-window photos are listed by name")
report(!inbox1.contains("old.jpg") && !inbox1.contains("anim.gif"),
       "out-of-window and non-photo files are excluded")
report(inbox1.contains("t-fresh.txt") && inbox1.contains("t-boundary.txt"),
       "in-window transcripts are listed")
report(!inbox1.contains("t-old.txt") && !inbox1.contains("pc-settings-backup")
       && !inbox1.contains("gallery-probe") && !inbox1.contains("note.md"),
       "old transcripts, settings backups, probes, and non-txt are excluded")
report(!inbox1.contains("123456") && inbox1.contains("<数字>"),
       "4-8 digit run near a keyword is redacted")
report(!inbox1.contains("987654321012") && inbox1.contains("<号码>"),
       "9+ digit run is always redacted")
report(inbox1.contains("1234"), "4 digits far from a keyword survive")

// ---------------------------------------------------------------- case 2: dedupe
let before2 = readFile(wiki + "/inbox.md")
let r2 = p1.run(photosDir: c1 + "/photos", transcriptsDir: trans, wikiDir: wiki)
report((r2["ok"] as? Bool) == true && (r2["written"] as? Int) == 0
       && (r2["scanned"] as? Int) == 5,
       "second run dedupes by content hash", "\(r2)")
report(readFile(wiki + "/inbox.md") == before2,
       "dedupe leaves the wiki byte-identical")
let s2 = p1.stats()
report((s2["seen"] as? Int) == 5 && (s2["last_written"] as? Int) == 0,
       "state records five seen hashes and zero written", "\(s2)")
report(p1.lastRunDay() == Patrol.dayString(Date()),
       "a run marks the local day as done")

// ------------------------------------------------- case 3: block replacement
writeAged(photos + "/new2.jpg", "photo-new-2", hoursAgo: 1)
let r3 = p1.run(photosDir: c1 + "/photos", transcriptsDir: trans, wikiDir: wiki)
report((r3["ok"] as? Bool) == true && (r3["written"] as? Int) == 1
       && (r3["scanned"] as? Int) == 6,
       "only the new file is written on the next run", "\(r3)")
let inbox3 = readFile(wiki + "/inbox.md")
report(occurrences("<!-- phoneclip:patrol:start -->", inbox3) == 1
       && inbox3.contains("new2.jpg") && inbox3.contains("keep me"),
       "the managed block is replaced in place, existing text kept")
report(!inbox3.contains("t-fresh.txt"),
       "the block lists the latest run's fresh items only")
report((p1.stats()["seen"] as? Int) == 6, "state accumulates seen hashes")

// ---------------------------------------------------------------- case 4: empty day
let c4 = base + "/case4"
ensureDir(c4 + "/photos")
ensureDir(c4 + "/transcripts")
ensureDir(c4 + "/wiki")
writeFile(c4 + "/wiki/inbox.md", "keep me\n")
let p4 = Patrol(rootDir: c4 + "/state")
let r4 = p4.run(photosDir: c4 + "/photos", transcriptsDir: c4 + "/transcripts",
                wikiDir: c4 + "/wiki")
report((r4["ok"] as? Bool) == true && (r4["written"] as? Int) == 0
       && (r4["scanned"] as? Int) == 0,
       "empty day is ok with zero written and zero scanned", "\(r4)")
report(readFile(c4 + "/wiki/inbox.md") == "keep me\n",
       "empty day does not touch the wiki")
report((p4.stats()["last_written"] as? Int) == 0
       && p4.lastRunDay() == Patrol.dayString(Date()),
       "empty day still counts as done for the daily tick")

// ---------------------------------------------------------------- case 5: errors
let c5 = base + "/case5"
ensureDir(c5 + "/photos")
ensureDir(c5 + "/transcripts")
writeAged(c5 + "/photos/p.jpg", "photo-p", hoursAgo: 1)
let p5 = Patrol(rootDir: c5 + "/state")
let e1 = p5.run(photosDir: c5 + "/photos", transcriptsDir: c5 + "/transcripts", wikiDir: "")
report((e1["ok"] as? Bool) == false && (e1["error"] as? String) == "wiki_dir",
       "unset wiki_dir returns the normal error", "\(e1)")
report(p5.lastRunDay() == "", "wiki_dir error does not mark the day as done")
let e2 = p5.run(photosDir: c5 + "/photos", transcriptsDir: c5 + "/transcripts",
                wikiDir: c5 + "/no-such-wiki")
report((e2["ok"] as? Bool) == false && (e2["error"] as? String) == "wiki_missing",
       "missing wiki directory returns wiki_missing", "\(e2)")
report(p5.lastRunDay() == "", "wiki_missing does not mark the day as done")
ensureDir(c5 + "/wiki-write/inbox.md")   // inbox.md is a directory: writes must fail
let e3 = p5.run(photosDir: c5 + "/photos", transcriptsDir: c5 + "/transcripts",
                wikiDir: c5 + "/wiki-write")
report((e3["ok"] as? Bool) == false && (e3["error"] as? String) == "write",
       "unwritable inbox returns the write error", "\(e3)")
report(p5.lastRunDay() == "", "write error does not mark the day as done")

// ---------------------------------------------------------------- case 6: schedule
func at(_ hour: Int, _ minute: Int) -> Date {
    var c = DateComponents()
    c.year = 2026; c.month = 11; c.day = 29
    c.hour = hour; c.minute = minute
    return Calendar.current.date(from: c)!
}
let thatDay = Patrol.dayString(at(22, 0))
report(thatDay == "2026-11-29", "dayString formats yyyy-MM-dd", thatDay)
report(!Patrol.shouldRun(now: at(21, 59), hour: 22, lastRunDay: ""),
       "schedule: before the configured hour does not run")
report(Patrol.shouldRun(now: at(22, 0), hour: 22, lastRunDay: ""),
       "schedule: at the configured hour runs")
report(!Patrol.shouldRun(now: at(23, 0), hour: 22, lastRunDay: thatDay),
       "schedule: runs at most once per local day")
report(Patrol.shouldRun(now: at(23, 0), hour: 22, lastRunDay: "2026-11-28"),
       "schedule: a new local day runs again")
report(Patrol.shouldRun(now: at(0, 5), hour: 0, lastRunDay: "2026-11-28"),
       "schedule: midnight hour boundary")

// ---------------------------------------------------------------- case 7: prune
let c7 = base + "/case7"
ensureDir(c7 + "/photos")
ensureDir(c7 + "/transcripts")
ensureDir(c7 + "/wiki")
ensureDir(c7 + "/state/patrol")
let nowEpoch = Date().timeIntervalSince1970
let oldEpoch = nowEpoch - 31 * 86400
let recentEpoch = nowEpoch - 29 * 86400
writeFile(c7 + "/state/patrol/state.json",
          "{\"seen\":{\"oldhash\":\(oldEpoch),\"recenthash\":\(recentEpoch)},"
          + "\"lastRun\":0,\"lastWritten\":0}")
let p7 = Patrol(rootDir: c7 + "/state")
_ = p7.run(photosDir: c7 + "/photos", transcriptsDir: c7 + "/transcripts",
           wikiDir: c7 + "/wiki")
report((p7.stats()["seen"] as? Int) == 1,
       "state prunes seen entries older than 30 days", "\(p7.stats())")
let stateData = fm.contents(atPath: c7 + "/state/patrol/state.json") ?? Data()
let stateObj = (try? JSONSerialization.jsonObject(with: stateData)) as? [String: Any] ?? [:]
let seenObj = stateObj["seen"] as? [String: Any] ?? [:]
report(seenObj["recenthash"] != nil && seenObj["oldhash"] == nil,
       "prune keeps the recent hash and drops the old one")

// ---------------------------------------------------------------- case 8: selftest
report(Patrol.selftest(dir: base + "/selftest"), "Patrol.selftest returns true")

// ---------------------------------------------------------------- case 9: caps
let c9 = base + "/cap"
ensureDir(c9 + "/photos")
ensureDir(c9 + "/transcripts")
ensureDir(c9 + "/wiki")
for i in 0..<205 {
    writeFile(c9 + "/photos/p\(i).jpg", "photo-\(i)")
}
let p9 = Patrol(rootDir: c9 + "/state")
let r9 = p9.run(photosDir: c9 + "/photos", transcriptsDir: c9 + "/transcripts",
                wikiDir: c9 + "/wiki")
report((r9["scanned"] as? Int) == 200, "photo scan caps at 200", "\(r9)")
let inbox9 = readFile(c9 + "/wiki/inbox.md")
let listed9 = inbox9.components(separatedBy: "\n")
    .filter { $0.hasPrefix("  - `p") && $0.hasSuffix(".jpg`") }.count
report(listed9 == 20, "digest lists at most 20 photo names", "listed=\(listed9)")
report(inbox9.contains("- 照片 200 张"), "digest count reflects the capped scan")

// ---------------------------------------------------------------- case 10: excerpt
let c10 = base + "/excerpt"
ensureDir(c10 + "/photos")
ensureDir(c10 + "/transcripts")
ensureDir(c10 + "/wiki")
writeAged(c10 + "/transcripts/long.txt",
          "第一行\n第二行 " + String(repeating: "内容", count: 300), hoursAgo: 0.5)
let p10 = Patrol(rootDir: c10 + "/state")
_ = p10.run(photosDir: c10 + "/photos", transcriptsDir: c10 + "/transcripts",
            wikiDir: c10 + "/wiki")
let inbox10 = readFile(c10 + "/wiki/inbox.md")
let excerptLine = inbox10.components(separatedBy: "\n")
    .first { $0.contains("long.txt") } ?? ""
report(!excerptLine.isEmpty, "transcript excerpt is rendered")
report(excerptLine.contains("第一行 第二行"),
       "excerpt whitespace is flattened onto one line", excerptLine)
let afterColon = excerptLine.components(separatedBy: "：").dropFirst()
    .joined(separator: "：")
report(afterColon.count <= 160, "excerpt is capped at 160 characters",
       "\(afterColon.count)")

// ---------------------------------------------------------------- redact edges
report(Patrol.redact("验证码 445566") == "验证码 <数字>",
       "redact: keyword immediately before a code")
let near40 = "验证码" + String(repeating: "a", count: 37) + "123456"
report(Patrol.redact(near40) == "验证码" + String(repeating: "a", count: 37) + "<数字>",
       "redact: keyword fully inside the preceding 40-character window")
let far41 = "验证码" + String(repeating: "a", count: 38) + "123456"
report(Patrol.redact(far41) == far41,
       "redact: keyword outside the preceding 40-character window is ignored")
report(Patrol.redact("OTP 7788") == "OTP <数字>",
       "redact: English keywords are case-insensitive")
report(Patrol.redact("订单 445566") == "订单 445566",
       "redact: a 6-digit run with no keyword survives")
report(Patrol.redact("987654321012") == "<号码>",
       "redact: bare 9+ digit run is always replaced")
report(Patrol.redact("123456 是您的验证码") == "<数字> 是您的验证码",
       "redact: code-first Chinese phrasing is redacted")
report(Patrol.redact("123456 is your verification code")
       == "<数字> is your verification code",
       "redact: code-first English phrasing is redacted")
let after37 = "123456" + String(repeating: "a", count: 37) + "验证码"
report(Patrol.redact(after37) == "<数字>" + String(repeating: "a", count: 37) + "验证码",
       "redact: keyword fully inside the following 40-character window")
let after38 = "123456" + String(repeating: "a", count: 38) + "验证码"
report(Patrol.redact(after38) == after38,
       "redact: keyword outside the following 40-character window is ignored")

// ------------------------------------------------- case 11: injected source seam
let c11 = base + "/injected"
ensureDir(c11 + "/wiki")
let p11 = Patrol(rootDir: c11 + "/state")
let r11 = p11.run(source: FakeSource(), wikiDir: c11 + "/wiki")
report((r11["ok"] as? Bool) == true && (r11["written"] as? Int) == 1,
       "an injected source drives the same run path", "\(r11)")
report(readFile(c11 + "/wiki/inbox.md").contains("x.jpg"),
       "injected items are rendered into the managed block")

// ------------------------------------------------ case 12: unreadable inbox
let c12 = base + "/unreadable-inbox"
ensureDir(c12 + "/photos")
ensureDir(c12 + "/transcripts")
ensureDir(c12 + "/wiki")
writeAged(c12 + "/photos/u.jpg", "photo-u", hoursAgo: 1)
let badBytes = Data([0xFF, 0xFE, 0x41, 0x42])
try? badBytes.write(to: URL(fileURLWithPath: c12 + "/wiki/inbox.md"))
let p12 = Patrol(rootDir: c12 + "/state")
let r12 = p12.run(photosDir: c12 + "/photos", transcriptsDir: c12 + "/transcripts",
                  wikiDir: c12 + "/wiki")
report((r12["ok"] as? Bool) == false && (r12["error"] as? String) == "write",
       "unreadable inbox aborts the run", "\(r12)")
report((fm.contents(atPath: c12 + "/wiki/inbox.md") ?? Data()) == badBytes,
       "unreadable inbox bytes are preserved, not replaced")
report(p12.lastRunDay() == "", "unreadable inbox does not mark the day as done")

// ------------------------------------------------ case 13: source failure
let c13 = base + "/source-failure"
ensureDir(c13 + "/wiki")
writeFile(c13 + "/wiki/inbox.md", "keep me\n")
let p13 = Patrol(rootDir: c13 + "/state")
let r13 = p13.run(photosDir: c13 + "/absent-photos",
                  transcriptsDir: c13 + "/absent-transcripts",
                  wikiDir: c13 + "/wiki")
report((r13["ok"] as? Bool) == false && (r13["error"] as? String) == "source",
       "absent source folders report a source error", "\(r13)")
report(p13.lastRunDay() == "" && (p13.stats()["seen"] as? Int) == 0,
       "source failure leaves lastRunDay and seen untouched")
report(readFile(c13 + "/wiki/inbox.md") == "keep me\n",
       "source failure writes nothing")
ensureDir(c13 + "/photos")
writeAged(c13 + "/photos/ok.jpg", "photo-ok", hoursAgo: 1)
let r13b = p13.run(photosDir: c13 + "/photos",
                   transcriptsDir: c13 + "/absent-transcripts",
                   wikiDir: c13 + "/wiki")
report((r13b["ok"] as? Bool) == false && (r13b["error"] as? String) == "source",
       "one absent source folder is still a failure", "\(r13b)")
ensureDir(c13 + "/transcripts")
let r13c = p13.run(photosDir: c13 + "/photos", transcriptsDir: c13 + "/transcripts",
                   wikiDir: c13 + "/wiki")
report((r13c["ok"] as? Bool) == true && (r13c["written"] as? Int) == 1,
       "source succeeds once both folders exist", "\(r13c)")
report(p13.lastRunDay() == Patrol.dayString(Date()),
       "successful retry marks the day as done")

// -------------------------------------- case 14: stray-marker convergence
let c14 = base + "/stray-marker"
ensureDir(c14 + "/photos")
ensureDir(c14 + "/transcripts")
ensureDir(c14 + "/wiki")
let markStart = "<!-- phoneclip:patrol:start -->"
let markEnd = "<!-- phoneclip:patrol:end -->"
writeFile(c14 + "/wiki/inbox.md", "top\n" + markEnd + "\n")
let p14 = Patrol(rootDir: c14 + "/state")
writeAged(c14 + "/photos/a.jpg", "photo-a", hoursAgo: 1)
let r14a = p14.run(photosDir: c14 + "/photos", transcriptsDir: c14 + "/transcripts",
                   wikiDir: c14 + "/wiki")
writeAged(c14 + "/photos/b.jpg", "photo-b", hoursAgo: 1)
let r14b = p14.run(photosDir: c14 + "/photos", transcriptsDir: c14 + "/transcripts",
                   wikiDir: c14 + "/wiki")
let inbox14 = readFile(c14 + "/wiki/inbox.md")
report((r14a["written"] as? Int) == 1 && (r14b["written"] as? Int) == 1,
       "stray-marker fixture writes one item per run", "\(r14a) / \(r14b)")
report(occurrences(markStart, inbox14) == 1 && occurrences(markEnd, inbox14) == 1,
       "stray end marker converges to exactly one block",
       "starts=\(occurrences(markStart, inbox14)) ends=\(occurrences(markEnd, inbox14))")
report(inbox14.contains("top") && inbox14.contains("b.jpg") && !inbox14.contains("a.jpg"),
       "converged block keeps user text and the latest item")

// ------------------------------------ case 15: markers inside item content
let c15 = base + "/content-marker"
ensureDir(c15 + "/photos")
ensureDir(c15 + "/transcripts")
ensureDir(c15 + "/wiki")
writeAged(c15 + "/photos/evil" + markStart + ".jpg", "photo-evil", hoursAgo: 1)
writeAged(c15 + "/transcripts/m.txt", "正文 " + markEnd + " 尾巴", hoursAgo: 1)
let p15 = Patrol(rootDir: c15 + "/state")
let r15 = p15.run(photosDir: c15 + "/photos", transcriptsDir: c15 + "/transcripts",
                  wikiDir: c15 + "/wiki")
let inbox15 = readFile(c15 + "/wiki/inbox.md")
report((r15["written"] as? Int) == 2,
       "marker-bearing items are still collected", "\(r15)")
report(occurrences(markStart, inbox15) == 1 && occurrences(markEnd, inbox15) == 1,
       "markers inside names/excerpts cannot corrupt the block",
       "starts=\(occurrences(markStart, inbox15)) ends=\(occurrences(markEnd, inbox15))")
report(inbox15.contains("evil") && inbox15.contains("正文") && inbox15.contains("尾巴"),
       "sanitized names and excerpts are still rendered")
writeAged(c15 + "/photos/later.jpg", "photo-later", hoursAgo: 1)
let r15b = p15.run(photosDir: c15 + "/photos", transcriptsDir: c15 + "/transcripts",
                   wikiDir: c15 + "/wiki")
let inbox15b = readFile(c15 + "/wiki/inbox.md")
report((r15b["written"] as? Int) == 1
       && occurrences(markStart, inbox15b) == 1 && occurrences(markEnd, inbox15b) == 1,
       "a later rewrite still converges to one block")

// -------------------------------------- case 16: corrupt state recovery
let c16 = base + "/corrupt-state"
ensureDir(c16 + "/photos")
ensureDir(c16 + "/transcripts")
ensureDir(c16 + "/wiki")
ensureDir(c16 + "/state/patrol")
let corruptState = Data("{not json".utf8)
try? corruptState.write(to: URL(fileURLWithPath: c16 + "/state/patrol/state.json"))
writeAged(c16 + "/photos/s.jpg", "photo-s", hoursAgo: 1)
let p16 = Patrol(rootDir: c16 + "/state")
let r16 = p16.run(photosDir: c16 + "/photos", transcriptsDir: c16 + "/transcripts",
                  wikiDir: c16 + "/wiki")
report((r16["ok"] as? Bool) == true && (r16["written"] as? Int) == 1
       && (r16["state_recovered"] as? Bool) == true,
       "corrupt state is recovered and reported, not silently empty", "\(r16)")
let backups = (try? fm.contentsOfDirectory(atPath: c16 + "/state/patrol"))?
    .filter { $0.hasPrefix("state.json.corrupt-") } ?? []
report(backups.count == 1, "the corrupt state file is preserved", "\(backups)")
let backupBytes = backups.first.flatMap {
    fm.contents(atPath: c16 + "/state/patrol/" + $0)
}
report((backupBytes ?? Data()) == corruptState,
       "preserved state bytes match the original")
let stateNow = (try? JSONSerialization.jsonObject(
    with: fm.contents(atPath: c16 + "/state/patrol/state.json") ?? Data()))
    as? [String: Any]
report(stateNow != nil, "state.json is rewritten as valid JSON")
report(!fm.fileExists(atPath: c16 + "/state/patrol/state.json.tmp"),
       "atomic state write leaves no temp file")
let r16b = p16.run(photosDir: c16 + "/photos", transcriptsDir: c16 + "/transcripts",
                   wikiDir: c16 + "/wiki")
report((r16b["written"] as? Int) == 0, "recovered state still dedupes", "\(r16b)")

print("RESULT: \(pass) passed, \(fail) failed")
if fail > 0 { exit(1) }
SWIFT

if ! swiftc -O -o "$T/patrol_host_test" "$SRC" "$T/main.swift" 2>"$T/compile.log"; then
  echo "FAIL  swiftc could not compile Patrol.swift + harness"
  cat "$T/compile.log"
  exit 1
fi

if ! "$T/patrol_host_test" "$T/work" >"$T/out.log" 2>&1; then
  cat "$T/out.log"
  echo "FAIL  patrol host tests"
  exit 1
fi
cat "$T/out.log"
grep -q '^patrol_test: 5/5 passed$' "$T/out.log" || {
  echo "FAIL  Patrol.selftest banner missing"
  exit 1
}
