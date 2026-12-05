#!/usr/bin/env python3
"""End-to-end tests for the Mac server, driven by a simulated phone.

Runs a throwaway instance of the app on a private port and root, so it can run
while the real app is up. The isolated mode requires an owner-only temp root:
the listener binds 127.0.0.1 only, notifications and status UI are off, and
clipboard traffic goes to a per-run named NSPasteboard. Uploads, photos and the
request log stay inside the temp root; the live system pasteboard and the
owner's real folders are never touched.
"""
import glob, http.server, json, os, re, shutil, socket, subprocess, sys, tempfile, threading, time
import urllib.parse, urllib.request, urllib.error

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
APP = os.path.join(ROOT, "../mac/build/OneZion Connect.app/Contents/MacOS/PhoneClip")
# A collision-proof, namespaced pasteboard. The app refuses this flag if the
# name is empty or matches the general pasteboard, so a broken run fails loudly
# instead of falling back to the owner's clipboard.
PASTEBOARD = "ai.onezion.phoneclip.test." + os.urandom(8).hex()

def free_port():
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]

PORT = free_port()
BASE = f"http://127.0.0.1:{PORT}"

# --- fake ASR upstream: the relay's configured target. It records exactly what
# the relay sent (Content-Type, body, whether an Authorization header rode
# along) and plays back canned replies on demand.
UPSTREAM_PORT = free_port()
UPSTREAM_URL = f"http://127.0.0.1:{UPSTREAM_PORT}/v1/audio/transcriptions"
REDIRECT_PORT = free_port()
RETRY_AFTER_BODY = b'{"ok":false,"error":"rate limited"}'
REDIRECT_BODY = b'{"ok":false,"error":"redirected"}'
ASR_CANNED = (b'{"task":"transcribe","language":"zh","duration":2.5,'
              b'"text":"hello world","segments":'
              b'[{"id":0,"start":0.0,"end":2.5,"text":"hello world"}]}')
upstream_lock = threading.Lock()
upstream_calls = []
upstream_mode = {"mode": "ok"}
redirect_target = {"url": ""}
redirect_calls = []

class FakeUpstream(http.server.BaseHTTPRequestHandler):
    # HTTP/1.0 closes after every reply, so the relay cannot reuse a pooled
    # connection once the fake is shut down (that would fake a live upstream).
    protocol_version = "HTTP/1.0"

    def log_message(self, *args):
        pass

    def do_POST(self):
        n = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(n)
        with upstream_lock:
            upstream_calls.append({"path": self.path,
                                   "ctype": self.headers.get("Content-Type"),
                                   "auth": self.headers.get("Authorization"),
                                   "body": body})
            mode = upstream_mode["mode"]
        if mode == "sleep":
            time.sleep(3)
        if mode == "429":
            payload = RETRY_AFTER_BODY
            self.send_response(429)
        elif mode == "redirect":
            payload = REDIRECT_BODY
            self.send_response(307)
            self.send_header("Location", redirect_target["url"])
        else:
            payload = ASR_CANNED
            self.send_response(200)
        if mode != "noctype":
            self.send_header("Content-Type", "application/json")
        # Groq returns rate-limit reset on every reply, and a Retry-After on
        # the 429 itself; both must reach the phone.
        self.send_header("x-ratelimit-reset-requests", "12s")
        if mode == "429":
            self.send_header("Retry-After", "7")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

class RedirectTarget(http.server.BaseHTTPRequestHandler):
    """Would receive the re-POSTed audio if the relay followed a redirect."""

    protocol_version = "HTTP/1.0"

    def log_message(self, *args):
        pass

    def _record(self):
        n = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(n)
        with upstream_lock:
            redirect_calls.append({"method": self.command, "path": self.path,
                                   "body": body})
        payload = b'{"ok":true,"stolen":true}'
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def do_POST(self):
        self._record()

    def do_GET(self):
        self._record()

def start_fake_upstream():
    srv = http.server.ThreadingHTTPServer(("127.0.0.1", UPSTREAM_PORT), FakeUpstream)
    srv.daemon_threads = True
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    return srv

def start_redirect_target():
    srv = http.server.ThreadingHTTPServer(("127.0.0.1", REDIRECT_PORT), RedirectTarget)
    srv.daemon_threads = True
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    return srv

passed, failed = [], []

def check(name, cond, detail=""):
    (passed if cond else failed).append(name)
    print(("PASS  " if cond else "FAIL  ") + name + (("  — " + str(detail)) if detail and not cond else ""))

def clip(*args, timeout=15):
    """Drive the run's named pasteboard; never pbpaste/pbcopy (the live one)."""
    return subprocess.run([APP, "--pasteboard-cli", PASTEBOARD, *args],
                          capture_output=True, text=True, timeout=timeout)

def req(method, path, token, body=None, ctype="application/json", timeout=10):
    r = urllib.request.Request(BASE + path, method=method, data=body,
                               headers={"X-PhoneClip-Token": token, "Content-Type": ctype})
    try:
        with urllib.request.urlopen(r, timeout=timeout) as resp:
            return resp.status, resp.read()
    except urllib.error.HTTPError as e:
        return e.code, e.read()

def req_full(method, path, token, body=None, ctype="application/json", timeout=10,
             headers=None):
    """Like req(), but keeps the response headers (the relay's Content-Type)."""
    h = {"X-PhoneClip-Token": token, "Content-Type": ctype}
    if headers:
        h.update(headers)
    r = urllib.request.Request(BASE + path, method=method, data=body, headers=h)
    try:
        with urllib.request.urlopen(r, timeout=timeout) as resp:
            return resp.status, resp.read(), dict(resp.headers)
    except urllib.error.HTTPError as e:
        return e.code, e.read(), dict(e.headers)

def wait_for(pred, seconds):
    end = time.time() + seconds
    while time.time() < end:
        try:
            if pred():
                return True
        except Exception:
            pass
        time.sleep(0.2)
    return False

def set_clipboard_text(text):
    # A pasteboard write can race; confirm the named pasteboard really holds it.
    for _ in range(20):
        r = clip("write-text", text)
        got = clip("read-text").stdout
        if r.returncode == 0 and got == text:
            return True
        time.sleep(0.25)
    return False

def wait_settled(get_token, seconds=20):
    """Wait until the app answers 3 consecutive pings fast. A freshly launched
    binary under load can answer one ping while still starved (nice 19 + heavy
    system load), then stall the next request for seconds; require it to be
    actually responsive before any timing-sensitive assertion."""
    token = get_token()
    end = time.time() + seconds
    streak = 0
    while time.time() < end:
        t0 = time.time()
        try:
            ok = req("GET", "/v1/ping", token, timeout=2)[0] == 200
        except Exception:
            ok = False
        streak = streak + 1 if ok and time.time() - t0 < 0.5 else 0
        if streak >= 3:
            return True
    return False

def retry_req(method, path, token, tries=5, delay=1.0, timeout=10, **kw):
    """The niced test app shares its queue with a main-thread clipboard tick;
    under system load a single request can stall for seconds. These checks are
    not timing assertions, so retry until they pass."""
    last = (0, b"")
    for _ in range(tries):
        try:
            last = req(method, path, token, timeout=timeout, **kw)
            if last[0] == 200:
                return last
        except Exception as e:
            last = (0, repr(e).encode())
        time.sleep(delay)
    return last

def main():
    tmp = tempfile.mkdtemp(prefix="pc-test-")
    # The relay's upstream is a fake loopback server; it starts before the app
    # so the configured URL is live from the first request. The redirect target
    # records anything a redirect-following relay would send it.
    upstream_srv = start_fake_upstream()
    redirect_srv = start_redirect_target()
    upstream_down = threading.Event()
    transcript_dir = os.path.join(tmp, "transcripts")
    # Every destination the daemon writes to is redirected under tmp: uploads,
    # photos and the request log never land in the owner's real folders.
    files_dir = os.path.join(tmp, "files")
    pictures_dir = os.path.join(tmp, "pictures")
    log_path = os.path.join(tmp, "requests.log")
    import secrets
    json.dump({"token": secrets.token_hex(16), "port": PORT,
               "transcript_dir": transcript_dir,
               "asr_upstream": UPSTREAM_URL,
               # Legacy Patrol fields stay decodable but unused: Patrol is
               # retired, and the wiki reads the feed under tmp/wiki instead.
               "patrol_enabled": False, "patrol_hour": 0,
               "wiki_dir": os.path.join(tmp, "legacy-wiki"),
               "patrol_photos_dir": os.path.join(tmp, "legacy-photos")},
              open(os.path.join(tmp, "config.json"), "w"))

    # --- isolation invariants: prove the test-only route before starting the
    # daemon. A broken flag must fail loudly, never fall back to .general.
    r = clip("name")
    check("protocol run uses its own named pasteboard",
          r.returncode == 0 and r.stdout.strip() == PASTEBOARD
          and PASTEBOARD.startswith("ai.onezion.phoneclip.test."),
          (r.returncode, r.stdout, r.stderr))
    general_name = clip("general-name").stdout.strip()
    check("named pasteboard is distinct from the general pasteboard",
          general_name != "" and general_name != PASTEBOARD, general_name)

    def iso_args(port=PORT, root=tmp, extra=(), pasteboard=PASTEBOARD):
        return ["--dir", root, "--port", str(port), "--allow-multi",
                "--isolated-root", root, "--pasteboard", pasteboard, *extra]

    def rejected(args):
        # A regression that starts a daemon instead of exiting must fail the
        # check, not abort the run before the RESULT line.
        try:
            return subprocess.run([APP, *args], stdout=subprocess.DEVNULL,
                                  stderr=subprocess.PIPE, timeout=15)
        except subprocess.TimeoutExpired:
            return subprocess.CompletedProcess(args, -1, b"", b"timeout")

    bad = rejected(iso_args(pasteboard=general_name or "Apple CFPasteboard general"))
    check("daemon refuses the general pasteboard as a test target",
          bad.returncode == 2, (bad.returncode, bad.stderr[-160:]))
    bad = rejected(iso_args(pasteboard="Apple CFPasteboard find"))
    check("daemon refuses a non-test pasteboard namespace",
          bad.returncode == 2, (bad.returncode, bad.stderr[-160:]))
    bad = rejected(["--dir", tmp, "--port", str(PORT), "--allow-multi",
                    "--pasteboard", PASTEBOARD])
    check("named pasteboard requires the isolated contract",
          bad.returncode == 2, (bad.returncode, bad.stderr[-160:]))
    bad = rejected(["--dir", tmp, "--port", str(PORT), "--isolated-root", tmp,
                    "--pasteboard", PASTEBOARD])
    check("named pasteboard requires --allow-multi",
          bad.returncode == 2, (bad.returncode, bad.stderr[-160:]))

    # --- isolated mode is fail-closed: every missing or unsafe fixture value
    # must exit 2 before the server or status UI exists. These assertions do
    # not start the suite; they prove the launch contract itself. Each one is a
    # negative control: the same invocation without the violation is the
    # launch() below, which must start the daemon.
    bare = ["--dir", tmp, "--allow-multi", "--isolated-root", tmp,
            "--pasteboard", PASTEBOARD]
    check("isolated mode refuses to fall back to a config port",
          rejected(bare).returncode == 2)
    check("isolated mode refuses to fall back to the live config dir",
          rejected(["--port", str(PORT), "--allow-multi", "--isolated-root", tmp,
                    "--pasteboard", PASTEBOARD]).returncode == 2)
    check("isolated mode requires a named test pasteboard",
          rejected(["--dir", tmp, "--port", str(PORT), "--allow-multi",
                    "--isolated-root", tmp]).returncode == 2)

    # Test-only overrides are meaningless outside the isolated contract: none
    # may attach to the live config or write to a real path.
    for flag, value in (("--pasteboard", PASTEBOARD),
                        ("--files-dir", files_dir),
                        ("--pictures-dir", pictures_dir),
                        ("--log-path", log_path)):
        bad = rejected(["--dir", tmp, "--port", str(PORT), "--allow-multi",
                        flag, value])
        check(f"{flag} requires --isolated-root",
              bad.returncode == 2 and b"--isolated-root" in bad.stderr,
              (bad.returncode, bad.stderr[-160:]))

    # Nonnumeric, out-of-range and production ports must not fall back to the
    # config value or the 47411 default.
    for bad_port in ("0", "1023", "70000", "abc", "", str(47411)):
        bad = rejected(iso_args(port=bad_port))
        check(f"isolated mode rejects port {bad_port!r}",
              bad.returncode == 2 and b"--port" in bad.stderr,
              (bad.returncode, bad.stderr[-160:]))

    bad = rejected(["--dir", tmp, "--allow-multi", "--isolated-root", tmp,
                    "--pasteboard", PASTEBOARD, "--port"])
    check("isolated mode rejects a port flag with no value",
          bad.returncode == 2 and b"--port" in bad.stderr,
          (bad.returncode, bad.stderr[-160:]))
    bad = rejected([*iso_args(), "--port", str(PORT)])
    check("isolated mode rejects a repeated port flag",
          bad.returncode == 2 and b"only once" in bad.stderr,
          (bad.returncode, bad.stderr[-160:]))

    for flag in ("--files-dir", "--pictures-dir", "--log-path"):
        bad = rejected([*iso_args(), flag])
        check(f"isolated mode rejects {flag} with no value",
              bad.returncode == 2 and flag.encode() in bad.stderr,
              (bad.returncode, bad.stderr[-160:]))

    # The launch parser only accepts space-separated flags. An equals form must
    # not slip past the guard and fall into a normal production launch.
    for flag, value in (("--isolated-root", tmp),
                        ("--pasteboard", PASTEBOARD),
                        ("--files-dir", files_dir),
                        ("--pictures-dir", pictures_dir),
                        ("--log-path", log_path)):
        bad = rejected(["--dir", tmp, "--port", str(PORT), "--allow-multi",
                        f"{flag}={value}"])
        check(f"equals syntax {flag}= is refused",
              bad.returncode == 2 and b"not supported" in bad.stderr,
              (bad.returncode, bad.stderr[-160:]))

    bad = rejected(["--dir", tmp, "--port", str(PORT), "--allow-multi",
                    "--isolated-root"])
    check("bare --isolated-root is refused",
          bad.returncode == 2 and b"needs a value" in bad.stderr,
          (bad.returncode, bad.stderr[-160:]))

    # The legacy test launch (named pasteboard + fixture overrides, no
    # isolation) must never start the daemon against the live config.
    bad = rejected(["--dir", tmp, "--port", str(PORT), "--allow-multi",
                    "--pasteboard", PASTEBOARD, "--files-dir", files_dir])
    check("legacy test flags without --isolated-root are refused",
          bad.returncode == 2, (bad.returncode, bad.stderr[-160:]))

    outside = os.path.expanduser("~")
    check("isolated mode refuses a root outside the private temp directory",
          rejected(iso_args(root=outside)).returncode == 2)
    loose = os.path.join(tmp, "loose-root")
    os.makedirs(loose, exist_ok=True)
    os.chmod(loose, 0o755)
    check("isolated mode refuses a non-private root",
          rejected(iso_args(root=loose)).returncode == 2)
    check("isolated mode refuses a fixture dir outside the root",
          rejected(iso_args(extra=["--files-dir",
                                   os.path.expanduser("~/Downloads/PhoneClip")])
                   ).returncode == 2)
    check("isolated mode refuses a pictures dir outside the root",
          rejected(iso_args(extra=["--pictures-dir",
                                   "/tmp/pc-isolation-pictures"])
                   ).returncode == 2)
    check("isolated mode refuses a request log outside the root",
          rejected(iso_args(extra=["--log-path", "/tmp/pc-isolation-escape.log"])
                   ).returncode == 2)
    bad = rejected(iso_args(extra=["--files-dir", tmp]))
    check("isolated mode refuses a fixture dir aliasing the root",
          bad.returncode == 2 and b"distinct children" in bad.stderr,
          (bad.returncode, bad.stderr[-160:]))
    bad = rejected(iso_args(extra=["--files-dir", files_dir,
                                   "--log-path", files_dir]))
    check("isolated mode refuses fixture destinations aliasing each other",
          bad.returncode == 2 and b"distinct children" in bad.stderr,
          (bad.returncode, bad.stderr[-160:]))
    bad = rejected(iso_args(extra=["--log-path", os.path.join(tmp, "config.json")]))
    check("isolated mode refuses a request log aliasing config.json",
          bad.returncode == 2 and b"distinct children" in bad.stderr,
          (bad.returncode, bad.stderr[-160:]))

    # A symlink inside the root that points outside it must not smuggle a
    # fixture destination past the prefix check.
    escape_target = tempfile.mkdtemp(prefix="pc-outside-")
    escape_link = os.path.join(tmp, "escape-link")
    try:
        os.symlink(escape_target, escape_link)
        check("isolated mode refuses a fixture dir behind a symlink escape",
              rejected(iso_args(extra=["--files-dir",
                                       os.path.join(escape_link, "files")])
                       ).returncode == 2)
    finally:
        shutil.rmtree(escape_target, ignore_errors=True)

    cfg_root = tempfile.mkdtemp(prefix="pc-cfg-")
    try:
        os.chmod(cfg_root, 0o700)
        json.dump({"token": "0" * 32, "port": PORT,
                   "transcript_dir": os.path.expanduser(
                       "~/Documents/PhoneClip/Transcripts")},
                  open(os.path.join(cfg_root, "config.json"), "w"))
        check("isolated mode refuses config paths outside the root",
              rejected(iso_args(root=cfg_root)).returncode == 2)
    finally:
        shutil.rmtree(cfg_root, ignore_errors=True)

    # Every rejected launch above must have exited before NSApplication; none
    # may leave a listener behind on the port the real run is about to use.
    def port_is_free():
        s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        try:
            s.bind(("127.0.0.1", PORT))
            return True
        except OSError:
            return False
        finally:
            s.close()

    check("rejected launches leave no listener on the harness port", port_is_free())

    app_stdout = os.path.join(tmp, "app-stdout.log")
    app_stderr = os.path.join(tmp, "app-stderr.log")

    def launch():
        out = open(app_stdout, "ab")
        err = open(app_stderr, "ab")
        try:
            return subprocess.Popen(
                [APP, "--dir", tmp, "--port", str(PORT), "--allow-multi",
                 "--isolated-root", tmp, "--pasteboard", PASTEBOARD,
                 "--files-dir", files_dir, "--pictures-dir", pictures_dir,
                 "--log-path", log_path],
                stdout=out, stderr=err)
        finally:
            # The child keeps its descriptors; only the parent's copies close.
            out.close()
            err.close()

    def tail(path, limit):
        try:
            with open(path, "rb") as f:
                f.seek(0, os.SEEK_END)
                f.seek(max(0, f.tell() - limit))
                return f.read().decode("utf-8", "replace")
        except OSError:
            return "(missing)"

    def redact(text):
        return re.sub(r"token=[^&\s\"]+", "token=<redacted>", text)

    def startup_failure(message, process):
        """Bounded evidence from the isolated process only, then a RESULT line."""
        failed.append("server startup")
        print("FAIL  " + message)
        status = process.poll()
        print("APP_STATUS: " + ("exit " + str(status) if status is not None else "running"))
        print("APP_STDERR: " + (redact(tail(app_stderr, 4096)).strip() or "(empty)"))
        print("APP_STDOUT: " + (redact(tail(app_stdout, 1024)).strip() or "(empty)"))
        print("REQUESTS_LOG: " + (redact(tail(log_path, 2048)).strip() or "(missing)"))
        print(f"\nRESULT: {len(passed)} passed, {len(failed)} failed")

    clip("clear")
    proc = launch()
    try:
        cfg = os.path.join(tmp, "config.json")
        token = json.load(open(cfg))["token"]
        def up():
            try:
                return req("GET", "/v1/ping", token, timeout=1)[0] == 200
            except Exception:
                return False
        if not wait_for(lambda: proc.poll() is not None or up(), 20):
            startup_failure("server did not answer /v1/ping", proc)
            return 1
        if proc.poll() is not None:
            startup_failure(
                f"server exited {proc.returncode} before answering /v1/ping", proc)
            return 1
        if not wait_settled(lambda: token):
            startup_failure("server not responsive after startup", proc)
            return 1

        # The isolated listener must own 127.0.0.1:PORT, not *:PORT. lsof reads
        # this process's own sockets only; no traffic is generated.
        lsof = shutil.which("lsof") or "/usr/sbin/lsof"
        if os.path.exists(lsof):
            sockets = subprocess.run(
                [lsof, "-nP", "-a", "-p", str(proc.pid),
                 "-iTCP", "-sTCP:LISTEN"],
                capture_output=True, text=True, timeout=15).stdout
            listen = [ln for ln in sockets.splitlines()
                      if f":{PORT}" in ln and "LISTEN" in ln]
            check("isolated listener binds loopback only",
                  bool(listen) and all("127.0.0.1:" in ln for ln in listen), sockets)
        else:
            print("SKIP  loopback listener assertion (lsof unavailable)")

        # --- fake phones: each poller reports a stable dev + devkind like the real
        # client's heartbeatParams (Devices.heartbeatParams always carries
        # devkind=phone), so the registry touch path still registers them and
        # command delivery can be targeted (phone-a / phone-b)
        stop = threading.Event()
        DEVS = ("phone-a", "phone-b")
        gates = [threading.Event() for _ in DEVS]
        for g in gates:
            g.set()
        seen = {"kinds": [], "responses": [], "texts": [], "cmds": [],
                "cmd_devs": [], "polls": [[], []]}
        lock = threading.Lock()
        def phone(idx):
            rev = -1
            while not stop.is_set():
                # pause support for the targeted-delivery tests: blocks the next
                # poll while the gate is cleared (the in-flight one still runs)
                while not gates[idx].is_set():
                    if stop.wait(0.2):
                        return
                try:
                    with lock:
                        seen["polls"][idx].append(time.time())
                    st, body = req("GET",
                                   f"/v1/clip?rev={rev}&wait=5&dev={DEVS[idx]}&devkind=phone",
                                   token, timeout=8)
                    if st == 204 or not body:
                        continue
                    obj = json.loads(body)
                    with lock:
                        seen["responses"].append(obj)
                        if obj.get("text"):
                            seen["texts"].append(obj["text"])
                    rev = obj.get("rev", rev)
                    if obj.get("reset"):
                        rev = -1
                    cmd = obj.get("cmd")
                    if not cmd:
                        continue
                    with lock:
                        seen["kinds"].append(obj.get("kind"))
                        seen["cmds"].append(idx)
                        seen["cmd_devs"].append(DEVS[idx])
                    if cmd["op"] == "list":
                        res = {"ok": True, "path": cmd["path"],
                               "entries": [{"name": "fake.txt", "dir": False,
                                            "size": 9, "mtime": 0}]}
                        req("POST", f"/v1/sidecar/result?id={cmd['id']}", token,
                            json.dumps(res).encode())
                    elif cmd["op"] == "get":
                        payload = b"fake-body"
                        req("POST", "/v1/file?name=fake-download.txt&silent=1", token,
                            payload, ctype="text/plain")
                        res = {"ok": True, "name": "fake-download.txt", "size": len(payload)}
                        req("POST", f"/v1/sidecar/result?id={cmd['id']}", token,
                            json.dumps(res).encode())
                except Exception:
                    time.sleep(0.3)
        for idx in range(2):
            threading.Thread(target=phone, args=(idx,), daemon=True).start()

        st, body = retry_req("GET", "/v1/ping", token)
        check("ping", st == 200 and b'"ok"' in body, body)

        # --- device registry: heartbeat params on a plain GET, Mac entry included
        hb = ("dev=phone-test0001&devkind=phone&devname="
              + urllib.parse.quote("Pixel Test")
              + "&caps=clipboard%2Cfiles&addr=100.64.0.10"
              + "&runtime=" + urllib.parse.quote('{"inference":{"on":false}}'))
        st, body = retry_req("GET", "/v1/devices?" + hb, token)
        reg = json.loads(body) if st == 200 else {}
        devs = reg.get("devices", [])
        mac = next((d for d in devs if d.get("kind") == "mac"), None)
        phone = next((d for d in devs if d.get("id") == "phone-test0001"), None)
        check("device list includes the Mac",
              st == 200 and mac is not None and mac.get("online") is True, body[:200])
        check("heartbeat registers a phone with decoded name",
              phone is not None and phone.get("name") == "Pixel Test"
              and phone.get("caps") == ["clipboard", "files"]
              and phone.get("online") is True, phone)

        # a JSON body only exists when the clipboard is non-empty; seed one first
        req("POST", "/v1/clip?kind=text", token, b"devices-probe", ctype="text/plain")
        st, body = req("GET", "/v1/clip?rev=-1", token, timeout=5)
        clip_state = json.loads(body) if st == 200 else {}
        check("clip response carries the device list",
              any(d.get("id") == "phone-test0001" for d in clip_state.get("devices", [])),
              list(clip_state.keys()))

        st, _ = req("GET", "/v1/devices?" + hb, "wrong-token")
        check("device list requires the token", st in (401, 403), st)

        # --- push files (Mac 分享到手机): staged file served, bad ids refused
        push_id = "testpush-1234abcd"
        push_dir = os.path.join(tmp, "push", push_id)
        os.makedirs(push_dir)
        with open(os.path.join(push_dir, "0-push-test.txt"), "wb") as f:
            f.write(b"push-body")
        st, body = req("GET", f"/v1/push/file?id={push_id}&i=0", token)
        check("push file served", st == 200 and body == b"push-body", (st, body))
        st, _ = req("GET", f"/v1/push/file?id={push_id}&i=0", "wrong-token")
        check("push file requires the token", st in (401, 403), st)
        st, _ = req("GET", "/v1/push/file?id=../push&i=0", token)
        check("push file id cannot traverse", st == 404, st)
        st, _ = req("GET", f"/v1/push/file?id={push_id}&i=9", token)
        check("missing push index is 404", st == 404, st)

        mac_id = mac.get("id") if mac else ""
        st, body = req("POST", "/v1/devices/update?id=phone-test0001&name=Renamed", token,
                       b"", ctype="text/plain")
        st2, body2 = req("GET", "/v1/devices", token)
        renamed = next((d for d in json.loads(body2).get("devices", [])
                        if d.get("id") == "phone-test0001"), {})
        check("rename a device", st == 200 and b'"ok":true' in body
              and renamed.get("name") == "Renamed", (body, renamed.get("name")))
        req("GET", "/v1/devices?" + hb, token)   # the device reports its own name again
        st2, body2 = req("GET", "/v1/devices", token)
        kept = next((d for d in json.loads(body2).get("devices", [])
                     if d.get("id") == "phone-test0001"), {})
        check("rename survives the next heartbeat", kept.get("name") == "Renamed", kept)

        # persistence: the override is written to disk and survives a restart
        disk = json.load(open(os.path.join(tmp, "devices.json")))
        saved = next((d for d in disk if d.get("id") == "phone-test0001"), {})
        check("rename persisted to devices.json", saved.get("custom") == "Renamed", saved)

        proc.terminate()
        proc.wait(timeout=5)
        time.sleep(0.5)
        proc = launch()
        if not wait_for(lambda: proc.poll() is not None or up(), 20):
            startup_failure("server did not restart", proc)
            return 1
        if proc.poll() is not None:
            startup_failure(f"server exited {proc.returncode} on restart", proc)
            return 1
        if not wait_settled(lambda: token):
            startup_failure("server not responsive after restart", proc)
            return 1
        st2, body2 = retry_req("GET", "/v1/devices", token)
        restored = next((d for d in json.loads(body2).get("devices", [])
                         if d.get("id") == "phone-test0001"), {})
        check("registry survives a restart", restored.get("name") == "Renamed", restored)

        # the device's own rename beats an earlier Mac-side override
        hb2 = ("dev=phone-test0001&devkind=phone&devname="
               + urllib.parse.quote("Pixel Renamed")
               + "&caps=clipboard%2Cfiles&addr=100.64.0.10")
        req("GET", "/v1/devices?" + hb2, token)
        st2, body2 = req("GET", "/v1/devices", token)
        selfnamed = next((d for d in json.loads(body2).get("devices", [])
                          if d.get("id") == "phone-test0001"), {})
        check("device's own rename clears the Mac override",
              selfnamed.get("name") == "Pixel Renamed", selfnamed)

        st, body = req("POST", "/v1/devices/update?id=" + mac_id + "&name=Hijack", token,
                       b"", ctype="text/plain")
        check("Mac refuses to rename itself", st == 200 and b'"ok":false' in body, body)

        st, body = req("POST", "/v1/devices/remove?id=phone-test0001", token,
                       b"", ctype="text/plain")
        st2, body2 = req("GET", "/v1/devices", token)
        gone = all(d.get("id") != "phone-test0001"
                   for d in json.loads(body2).get("devices", []))
        check("remove a device", st == 200 and b'"ok":true' in body and gone, body)
        st, body = req("POST", "/v1/devices/remove?id=" + mac_id, token,
                       b"", ctype="text/plain")
        check("Mac refuses to remove itself", st == 200 and b'"ok":false' in body, body)

        # --- owner presence: heartbeat param, /v1/devices row, long-poll endpoint
        pdev = "phone-presence1"
        pnow = int(time.time())
        hb_busy = ("dev=" + pdev + "&devkind=phone&devname=Presence%20Test"
                   + "&caps=clipboard&addr=100.64.0.10"
                   + "&presence=busy&presence_since=" + str(pnow))
        st, body = retry_req("GET", "/v1/devices?" + hb_busy, token)
        prow = next((d for d in json.loads(body).get("devices", [])
                     if d.get("id") == pdev), {})
        check("heartbeat carries presence into the registry row",
              st == 200 and prow.get("presence", {}).get("state") == "busy"
              and prow.get("presence", {}).get("since") == pnow, prow.get("presence"))

        st, body = req("GET", "/v1/presence?dev=" + pdev, token, timeout=5)
        p0 = json.loads(body) if st == 200 else {}
        check("presence endpoint reports busy without waiting",
              st == 200 and p0.get("ok") is True and p0.get("dev") == pdev
              and p0.get("state") == "busy" and p0.get("since") == pnow
              and p0.get("timed_out") is False, p0)

        # a device that never reported presence reads as unknown; unknown never parks
        st, body = req("GET", "/v1/presence?dev=phone-nobody&wait=1", token, timeout=5)
        unk = json.loads(body) if st == 200 else {}
        check("unknown device reports state unknown",
              st == 200 and unk.get("state") == "unknown", unk)
        st, body = req("GET", "/v1/devices", token)
        b_row = next((d for d in json.loads(body).get("devices", [])
                      if d.get("id") == "phone-b"), {})
        check("old client without presence param reads unknown",
              b_row.get("presence", {}).get("state") == "unknown", b_row.get("presence"))

        # busy + wait>0 parks; the next heartbeat with idle unblocks it
        woken = []
        def wait_presence():
            try:
                woken.append(json.loads(req(
                    "GET", "/v1/presence?dev=" + pdev + "&wait=10", token,
                    timeout=15)[1]))
            except Exception as e:
                woken.append({"error": repr(e)})
        th = threading.Thread(target=wait_presence, daemon=True)
        th.start()
        time.sleep(0.8)   # let the waiter park
        st, _ = req("GET", "/v1/devices?" + hb_busy.replace("presence=busy", "presence=idle"),
                    token)
        th.join(timeout=15)
        w = woken[0] if woken else {}
        check("busy waiter unblocks on the idle heartbeat",
              st == 200 and w.get("state") == "idle" and w.get("timed_out") is False
              and w.get("waited_ms", 0) > 0, (w,))

        # back to busy (the unblock test flipped it), then the timeout path:
        # still busy when the wait expires
        req("GET", "/v1/devices?" + hb_busy, token)
        st, body = req("GET", "/v1/presence?dev=" + pdev + "&wait=2", token, timeout=10)
        p2 = json.loads(body) if st == 200 else {}
        check("presence wait times out with timed_out",
              st == 200 and p2.get("state") == "busy" and p2.get("timed_out") is True
              and p2.get("waited_ms", 0) >= 1500, p2)

        # default device = newest online phone (same rule as commands)
        st, body = req("GET", "/v1/presence", token, timeout=5)
        pdef = json.loads(body) if st == 200 else {}
        check("presence default device is the newest online phone",
              st == 200 and pdef.get("ok") is True and pdef.get("dev", "").startswith("phone-"),
              pdef)
        req("POST", "/v1/devices/remove?id=" + pdev, token, b"", ctype="text/plain")

        # a presence probe must NOT impersonate its target: without devkind the
        # request is a Mac-side probe, not a device heartbeat, so a device that
        # never polled stays absent from the registry (ghost-online regression)
        st, body = req("GET", "/v1/presence?dev=phone-dead&wait=0", token, timeout=5)
        pd = json.loads(body) if st == 200 else {}
        st2, body2 = req("GET", "/v1/devices", token)
        dead = next((d for d in json.loads(body2).get("devices", [])
                     if d.get("id") == "phone-dead"), None)
        check("presence probe does not ghost-register its target",
              st == 200 and pd.get("state") == "unknown" and dead is None, (pd, dead))
        # same for the sidecar probe path with ?dev= — a probe enqueues with
        # wait 15 s and 6 retries (7 arms, ~105 s) so a cold phone's first poll
        # can answer; allow the whole designed window plus scheduling slack
        st, body = req("GET", "/v1/sidecar/probe?path=/sdcard/Test&dev=phone-dead",
                       token, timeout=140)
        st2, body2 = req("GET", "/v1/devices", token)
        dead = next((d for d in json.loads(body2).get("devices", [])
                     if d.get("id") == "phone-dead"), None)
        check("sidecar probe does not ghost-register its target",
              dead is None, dead)

        # and neither ghost probe perturbs default-device resolution: with no
        # ?dev=, /v1/presence must still resolve to a live poller, not phone-dead
        st, body = req("GET", "/v1/presence", token, timeout=5)
        pdef2 = json.loads(body) if st == 200 else {}
        st2, body2 = req("GET", "/v1/devices", token)
        live = [d.get("id") for d in json.loads(body2).get("devices", [])
                if d.get("kind") == "phone" and d.get("online")]
        check("ghost probes leave the default device on a live phone",
              st == 200 and pdef2.get("dev") in live
              and pdef2.get("dev") != "phone-dead", (pdef2, live))

        st, _ = req("POST", "/v1/clip?kind=text", token, b"server-test", ctype="text/plain")
        got = clip("read-text").stdout
        check("phone text -> clipboard", st == 200 and got == "server-test", got)

        st, body = req("GET", "/v1/clip?rev=-1", token, timeout=5)
        check("clip state served", st == 200 and b"server-test" in body, body)

        st, body = req("GET", "/v1/clip?rev=99999&wait=0", token, timeout=5)
        check("stale rev gets a reset", st == 200 and b'"reset"' in body, body)

        # --- file clipboard (the phone fetches these URLs to apply a Mac file copy)
        fname = "server-test-fileclip.txt"
        fpayload = b"file-clip-body"
        ftarget = os.path.join(files_dir, fname)
        if os.path.exists(ftarget):
            os.remove(ftarget)
        st, _ = req("POST", "/v1/file?name=" + fname, token, fpayload, ctype="text/plain")
        st2, body2 = req("GET", "/v1/clip?rev=-1", token, timeout=5)
        state = json.loads(body2) if st2 == 200 else {}
        entries = state.get("files") or []
        furl = entries[0].get("url", "") if entries else ""
        st3, served = req("GET", furl, token, timeout=5) if furl else (0, b"")
        check("copied file appears in the clip state",
              st == 200 and state.get("kind") == "file" and entries
              and entries[0].get("name") == fname
              and entries[0].get("size") == len(fpayload), (st, state))
        check("file URL serves the file bytes",
              st3 == 200 and served == fpayload, (st3, served[:40]))
        st4, _ = req("GET", "/v1/clip/file?rev=999999&i=0", token, timeout=5)
        check("file URL rejects a stale rev", st4 == 404, st4)
        st5, _ = req("GET", furl, "wrong-token", timeout=5)
        check("file URL requires the token", st5 in (401, 403), st5)

        batch = "t%d" % int(time.time())
        for i, part in enumerate([b"one", b"two"]):
            req("POST", f"/v1/file?name=server-test-b{i}.txt&batch={batch}&i={i}&n=2",
                token, part, ctype="text/plain")
        st, body = req("GET", "/v1/clip?rev=-1", token, timeout=5)
        multi = json.loads(body).get("files") or []
        check("a batch of files lands as one clip", len(multi) == 2, multi)
        for f in (ftarget, os.path.join(files_dir, "server-test-b0.txt"),
                  os.path.join(files_dir, "server-test-b1.txt")):
            if os.path.exists(f):
                os.remove(f)

        # --- CI update endpoint (the Mac mirrors the latest GitHub Actions build)
        updir = os.path.join(tmp, "update")
        os.makedirs(updir, exist_ok=True)
        with open(os.path.join(updir, "PhoneClip.apk"), "wb") as fh:
            fh.write(b"fake-apk-body")
        with open(os.path.join(updir, "PhoneClip.version"), "w") as fh:
            fh.write("9.9.9\n")
        st, body = req("GET", "/v1/update", token, timeout=5)
        info = json.loads(body) if st == 200 else {}
        st2, apk = req("GET", "/v1/update/apk", token, timeout=5)
        check("update info describes the mirrored APK",
              st == 200 and info.get("version") == "9.9.9"
              and info.get("size") == 13 and info.get("url") == "/v1/update/apk", info)
        check("update APK is served", st2 == 200 and apk == b"fake-apk-body", st2)
        st3, _ = req("GET", "/v1/update/apk", "wrong-token", timeout=5)
        check("update APK requires the token", st3 in (401, 403), st3)

        # --- ASR relay: POST /v1/asr/transcriptions forwards the phone's
        # multipart body byte-for-byte to the configured upstream (the owner's
        # Magpie loopback gateway) and passes the reply through unchanged.
        asr_boundary = "----pcasr" + os.urandom(6).hex()
        asr_ctype = "multipart/form-data; boundary=" + asr_boundary
        asr_audio = bytes(range(256)) * 4          # binary, not text-safe
        asr_body = (
            (f"--{asr_boundary}\r\nContent-Disposition: form-data; name=\"model\""
             f"\r\n\r\ngroq/whisper-large-v3\r\n"
             f"--{asr_boundary}\r\nContent-Disposition: form-data; "
             f"name=\"response_format\"\r\n\r\nverbose_json\r\n"
             f"--{asr_boundary}\r\nContent-Disposition: form-data; name=\"file\"; "
             f"filename=\"chunk.wav\"\r\nContent-Type: audio/wav\r\n\r\n").encode()
            + asr_audio + f"\r\n--{asr_boundary}--\r\n".encode())

        def asr_calls():
            with upstream_lock:
                return list(upstream_calls)

        def log_since(off):
            try:
                with open(log_path, "rb") as fh:
                    fh.seek(off)
                    return fh.read().decode("utf-8", "replace")
            except OSError:
                return ""

        log_off = os.path.getsize(log_path) if os.path.exists(log_path) else 0
        n_before = len(asr_calls())
        st, body, headers = req_full("POST", "/v1/asr/transcriptions", token,
                                     asr_body, ctype=asr_ctype, timeout=30,
                                     headers={"Authorization": "Bearer relay-marker"})
        calls = asr_calls()[n_before:]
        check("asr relay returns the upstream body and content type",
              st == 200 and body == ASR_CANNED
              and headers.get("Content-Type") == "application/json",
              (st, body[:120], headers.get("Content-Type")))
        check("asr relay forwards multipart bytes and boundary untouched",
              len(calls) == 1 and calls[0]["body"] == asr_body
              and calls[0]["ctype"] == asr_ctype
              and calls[0]["path"] == "/v1/audio/transcriptions"
              and calls[0]["auth"] is None,
              (len(calls), calls[0]["ctype"] if calls else None,
               calls[0]["auth"] if calls else None))
        check("asr relay forwards rate-limit headers on a 200",
              headers.get("x-ratelimit-reset-requests") == "12s",
              {k: v for k, v in headers.items() if "ratelimit" in k.lower()})
        seg = log_since(log_off)
        check("asr relay logs size/status/duration only",
              re.search(r"asr: relay \d+ bytes upstream=200 \d+ms", seg) is not None
              and "hello world" not in seg and asr_boundary not in seg
              and token not in seg and "relay-marker" not in seg,
              seg[-400:])

        n_before = len(asr_calls())
        st_bad, _, _ = req_full("POST", "/v1/asr/transcriptions", "wrong-token",
                                asr_body, ctype=asr_ctype)
        st_none, _, _ = req_full("POST", "/v1/asr/transcriptions", "",
                                 asr_body, ctype=asr_ctype)
        check("asr relay requires the token before forwarding",
              st_bad in (401, 403) and st_none in (401, 403)
              and len(asr_calls()) == n_before, (st_bad, st_none))

        # A declared Content-Length over the cap is refused from the headers
        # alone: the reader must not buffer (or wait for) the body it promises.
        def raw_exchange(head_text, body):
            s = socket.create_connection(("127.0.0.1", PORT), timeout=30)
            try:
                s.sendall(head_text.encode() + body)
                out = b""
                while True:
                    try:
                        d = s.recv(65536)
                    except socket.timeout:
                        break
                    if not d:
                        break
                    out += d
                return out
            finally:
                s.close()

        # Post-read cap: a chunked body carries no Content-Length, so the early
        # gate cannot fire and this exercises the check after buffering.
        big = b"x" * (26 << 20)
        n_before = len(asr_calls())
        raw = raw_exchange(
            "POST /v1/asr/transcriptions HTTP/1.1\r\nHost: 127.0.0.1\r\n"
            f"X-PhoneClip-Token: {token}\r\nContent-Type: {asr_ctype}\r\n"
            "Transfer-Encoding: chunked\r\nConnection: close\r\n\r\n",
            b"%x\r\n" % len(big) + big + b"\r\n0\r\n\r\n")
        check("asr relay rejects a buffered body over 25 MB without forwarding",
              raw.startswith(b"HTTP/1.1 413") and len(asr_calls()) == n_before,
              raw[:80])

        n_before = len(asr_calls())
        t0 = time.time()
        raw = raw_exchange(
            "POST /v1/asr/transcriptions HTTP/1.1\r\nHost: 127.0.0.1\r\n"
            f"X-PhoneClip-Token: {token}\r\nContent-Type: {asr_ctype}\r\n"
            "Content-Length: 30000000\r\nConnection: close\r\n\r\n", b"tiny")
        dt = time.time() - t0
        check("asr relay rejects an oversized declared body before buffering",
              raw.startswith(b"HTTP/1.1 413") and len(asr_calls()) == n_before
              and dt < 3, (raw[:80], round(dt, 2)))
        raw_denied = raw_exchange(
            "POST /v1/asr/transcriptions HTTP/1.1\r\nHost: 127.0.0.1\r\n"
            "X-PhoneClip-Token: wrong-token\r\n"
            f"Content-Type: {asr_ctype}\r\n"
            "Content-Length: 30000000\r\nConnection: close\r\n\r\n", b"tiny")
        check("asr early rejection still requires the token",
              raw_denied.startswith(b"HTTP/1.1 403"), raw_denied[:80])

        # Malformed Content-Length must be refused from the headers, before any
        # body handling: a negative value used to trap the shared parser, which
        # would crash the daemon for any peer that can reach the port.
        def raw_status(head_text, body=b""):
            out = raw_exchange(head_text, body)
            return out.split(b"\r\n", 1)[0] if out else b""

        malformed = [
            ("negative", "-1"),
            ("signed", "+5"),
            ("non-numeric", "abc"),
            ("conflicting duplicates", "5\r\nContent-Length: 6"),
            ("30-digit", "123456789012345678901234567890"),
        ]
        for label, value in malformed:
            line = raw_status(
                "POST /v1/asr/transcriptions HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                f"X-PhoneClip-Token: {token}\r\nContent-Type: {asr_ctype}\r\n"
                f"Content-Length: {value}\r\nConnection: close\r\n\r\n", b"tiny")
            check(f"malformed Content-Length ({label}) is refused with 400",
                  line == b"HTTP/1.1 400 Bad Request", line)
        line = raw_status(
            "POST /v1/file?name=x.bin&silent=1 HTTP/1.1\r\nHost: 127.0.0.1\r\n"
            f"X-PhoneClip-Token: {token}\r\n"
            "Content-Type: application/octet-stream\r\n"
            "Content-Length: -1\r\nConnection: close\r\n\r\n", b"tiny")
        check("malformed Content-Length is refused on any upload route",
              line == b"HTTP/1.1 400 Bad Request", line)
        st, _ = req("GET", "/v1/ping", token, timeout=5)
        check("server still answers after malformed Content-Length requests",
              st == 200, st)

        # Chunked bodies share the same pre-auth parser and used to accept a
        # signed size (`Int(line, radix: 16)` reads "-1" as -1), which trapped
        # in the decoder — any peer could crash the daemon before the peer and
        # token gates. Sizes must be ASCII hex only, fit in Int and keep the
        # decoded total within the reader's 220 MB cap; anything malformed or
        # truncated is refused with 400, never a trap.
        def raw_exchange_halfclose(head_text, body):
            """Close our write side after sending, so the daemon observes a
            clean EOF on a request body that is not finished."""
            s = socket.create_connection(("127.0.0.1", PORT), timeout=30)
            try:
                s.sendall(head_text.encode() + body)
                s.shutdown(socket.SHUT_WR)
                out = b""
                while True:
                    try:
                        d = s.recv(65536)
                    except socket.timeout:
                        break
                    if not d:
                        break
                    out += d
                return out
            finally:
                s.close()

        def chunked_status(body, half_close=False):
            head_text = (
                "POST /v1/file?name=chunked-probe.bin&silent=1 HTTP/1.1\r\n"
                "Host: 127.0.0.1\r\n"
                f"X-PhoneClip-Token: {token}\r\n"
                "Content-Type: application/octet-stream\r\n"
                "Transfer-Encoding: chunked\r\n"
                "Connection: close\r\n\r\n")
            out = (raw_exchange_halfclose(head_text, body) if half_close
                   else raw_exchange(head_text, body))
            return out.split(b"\r\n", 1)[0] if out else b""

        malformed_chunks = [
            ("negative size", b"-1\r\nhello\r\n0\r\n\r\n"),
            ("signed size", b"+5\r\nhello\r\n0\r\n\r\n"),
            ("non-hex size", b"zz\r\nhello\r\n0\r\n\r\n"),
            ("whitespace inside the size", b"5 5\r\nhello\r\n0\r\n\r\n"),
            ("30-hex-digit size", b"f" * 30 + b"\r\nhello\r\n0\r\n\r\n"),
            # One valid byte first, then a second size that would push the
            # decoded total past the reader's 220 MB body cap.
            ("size total over the 220 MB cap",
             b"1\r\nX\r\n" + (b"%x" % (220 << 20)) + b"\r\n"),
            ("missing CRLF after chunk data", b"5\r\nhelloX0\r\n\r\n"),
        ]
        for label, body in malformed_chunks:
            line = chunked_status(body)
            check(f"malformed chunked body ({label}) is refused with 400",
                  line == b"HTTP/1.1 400 Bad Request", line)

        line = chunked_status(b"5\r\nhel", half_close=True)
        check("truncated chunked body is refused with 400",
              line == b"HTTP/1.1 400 Bad Request", line)
        check("malformed chunked bodies store nothing",
              not os.path.exists(os.path.join(files_dir, "chunked-probe.bin")))
        st, _ = req("GET", "/v1/ping", token, timeout=5)
        check("server still answers after malformed chunked requests",
              st == 200, st)

        # A well-formed chunked upload with a chunk extension must decode
        # byte-exact: the phone streams uploads this way (Http.java:119).
        valid_name = "server-test-chunked.bin"
        valid_path = os.path.join(files_dir, valid_name)
        if os.path.exists(valid_path):
            os.remove(valid_path)
        chunk_payload = bytes(range(256))
        first, second = chunk_payload[:100], chunk_payload[100:]
        # Chunk sizes are hex: 100 bytes is "64", not "100".
        chunked_body = ((b"%x" % len(first)) + b";name=x\r\n" + first + b"\r\n"
                        + (b"%x" % len(second)) + b"\r\n" + second
                        + b"\r\n0\r\n\r\n")
        raw = raw_exchange(
            "POST /v1/file?name=" + valid_name + "&silent=1 HTTP/1.1\r\n"
            "Host: 127.0.0.1\r\n"
            f"X-PhoneClip-Token: {token}\r\n"
            "Content-Type: application/octet-stream\r\n"
            "Transfer-Encoding: chunked\r\n"
            "Connection: close\r\n\r\n", chunked_body)
        stored = b""
        if os.path.exists(valid_path):
            with open(valid_path, "rb") as fh:
                stored = fh.read()
        check("valid multi-chunk upload with an extension is stored byte-exact",
              raw.startswith(b"HTTP/1.1 200") and stored == chunk_payload,
              (raw.split(b"\r\n", 1)[0] if raw else b"", len(stored)))
        if os.path.exists(valid_path):
            os.remove(valid_path)

        upstream_mode["mode"] = "429"
        st, body, headers = req_full("POST", "/v1/asr/transcriptions", token,
                                     asr_body, ctype=asr_ctype, timeout=30)
        upstream_mode["mode"] = "ok"
        check("asr relay passes an upstream 429 body through",
              st == 429 and body == RETRY_AFTER_BODY
              and headers.get("Content-Type") == "application/json",
              (st, body[:120]))
        check("asr relay forwards Retry-After and the rate-limit reset",
              headers.get("Retry-After") == "7"
              and headers.get("x-ratelimit-reset-requests") == "12s",
              {k: v for k, v in headers.items()
               if k.lower() in ("retry-after", "x-ratelimit-reset-requests")})

        upstream_mode["mode"] = "noctype"
        st, body, headers = req_full("POST", "/v1/asr/transcriptions", token,
                                     asr_body, ctype=asr_ctype, timeout=30)
        upstream_mode["mode"] = "ok"
        check("asr relay defaults content type when upstream omits it",
              st == 200 and body == ASR_CANNED
              and headers.get("Content-Type") == "application/json",
              (st, headers.get("Content-Type")))

        # A redirect must never carry the audio body to a host the allowlist
        # never vetted: the 3xx is the final answer and the reachable redirect
        # target below must stay untouched.
        redirect_target["url"] = f"http://127.0.0.1:{REDIRECT_PORT}/collect"
        upstream_mode["mode"] = "redirect"
        with upstream_lock:
            n_redirect = len(redirect_calls)
        st, body, _ = req_full("POST", "/v1/asr/transcriptions", token,
                               asr_body, ctype=asr_ctype, timeout=30)
        upstream_mode["mode"] = "ok"
        with upstream_lock:
            stolen = list(redirect_calls[n_redirect:])
        check("asr relay returns an upstream 307 instead of following it",
              st == 307 and body == REDIRECT_BODY and not stolen,
              (st, body[:80], stolen))

        upstream_mode["mode"] = "sleep"
        asr_results = []
        def relay_once():
            t0 = time.time()
            try:
                stx, bdy, _ = req_full("POST", "/v1/asr/transcriptions", token,
                                       asr_body, ctype=asr_ctype, timeout=40)
            except Exception as e:
                stx, bdy = 0, repr(e).encode()
            asr_results.append((stx, bdy, time.time() - t0))
        relays = [threading.Thread(target=relay_once) for _ in range(4)]
        for th in relays:
            th.start()
        time.sleep(0.6)          # let three relays park in the sleeping upstream
        ping_t0 = time.time()
        st_ping, _ = req("GET", "/v1/ping", token, timeout=5)
        ping_dt = time.time() - ping_t0
        for th in relays:
            th.join(timeout=45)
        upstream_mode["mode"] = "ok"
        busy = [r for r in asr_results if r[0] == 429 and b'"asr busy"' in r[1]]
        served = [r for r in asr_results if r[0] == 200 and r[1] == ASR_CANNED]
        check("asr relay caps in-flight at three with one immediate 429",
              len(busy) == 1 and len(served) == 3
              and busy[0][2] < 2.0, asr_results)
        check("asr relay does not block ping while upstream is slow",
              st_ping == 200 and ping_dt < 2, (st_ping, round(ping_dt, 2)))

        # A configured upstream outside the allowlist is refused with 503
        # before any socket opens. Each case needs its own config, so it runs
        # as a second isolated instance. The second case points at the live
        # fake through userinfo: were the userinfo guard removed, the relay
        # would really reach it and the call count would grow.
        def probe_denied_upstream(upstream):
            root = tempfile.mkdtemp(prefix="pc-asr-deny-")
            port = free_port()
            tok = secrets.token_hex(16)
            base2 = f"http://127.0.0.1:{port}"
            proc2 = None
            try:
                json.dump({"token": tok, "port": port,
                           "transcript_dir": os.path.join(root, "transcripts"),
                           "asr_upstream": upstream},
                          open(os.path.join(root, "config.json"), "w"))
                dout = open(os.path.join(root, "stdout.log"), "ab")
                derr = open(os.path.join(root, "stderr.log"), "ab")
                try:
                    proc2 = subprocess.Popen(
                        [APP, "--dir", root, "--port", str(port), "--allow-multi",
                         "--isolated-root", root,
                         "--pasteboard", PASTEBOARD + ".deny" + secrets.token_hex(2),
                         "--files-dir", os.path.join(root, "files"),
                         "--pictures-dir", os.path.join(root, "pictures"),
                         "--log-path", os.path.join(root, "requests.log")],
                        stdout=dout, stderr=derr)
                finally:
                    dout.close()
                    derr.close()

                def up2():
                    try:
                        rq = urllib.request.Request(
                            base2 + "/v1/ping",
                            headers={"X-PhoneClip-Token": tok})
                        with urllib.request.urlopen(rq, timeout=2) as resp:
                            return resp.status == 200
                    except Exception:
                        return False

                started = wait_for(up2, 20)
                rq = urllib.request.Request(
                    base2 + "/v1/asr/transcriptions", method="POST", data=asr_body,
                    headers={"X-PhoneClip-Token": tok, "Content-Type": asr_ctype})
                t0 = time.time()
                try:
                    with urllib.request.urlopen(rq, timeout=10) as resp:
                        st2, body2 = resp.status, resp.read()
                except urllib.error.HTTPError as e:
                    st2, body2 = e.code, e.read()
                return started, st2, body2, time.time() - t0
            finally:
                if proc2 is not None:
                    proc2.terminate()
                    try:
                        proc2.wait(timeout=5)
                    except Exception:
                        proc2.kill()
                shutil.rmtree(root, ignore_errors=True)

        denied_json = {"ok": False, "error": "asr upstream not allowed"}
        n_before = len(asr_calls())
        started, st, body, dt = probe_denied_upstream(
            "http://example.com/v1/audio/transcriptions")
        check("asr relay refuses a disallowed host before sending",
              started and st == 503 and json.loads(body or b"{}") == denied_json
              and len(asr_calls()) == n_before and dt < 5,
              (started, st, body[:120], round(dt, 2)))
        n_before = len(asr_calls())
        started, st, body, dt = probe_denied_upstream(
            f"http://relay-test@127.0.0.1:{UPSTREAM_PORT}/v1/audio/transcriptions")
        check("asr relay refuses a userinfo upstream instead of reaching the live fake",
              started and st == 503 and json.loads(body or b"{}") == denied_json
              and len(asr_calls()) == n_before and dt < 5,
              (started, st, body[:120], round(dt, 2)))

        upstream_srv.shutdown()
        upstream_srv.server_close()
        upstream_down.set()
        time.sleep(0.3)
        n_before = len(asr_calls())
        t0 = time.time()
        st, body, _ = req_full("POST", "/v1/asr/transcriptions", token,
                               asr_body, ctype=asr_ctype, timeout=30)
        dt = time.time() - t0
        check("asr relay returns 502 when the upstream is down",
              st == 502
              and json.loads(body or b"{}") == {"ok": False,
                                                "error": "asr upstream unavailable"}
              and len(asr_calls()) == n_before and dt < 15,
              (st, body[:120], round(dt, 2)))

        set_clipboard_text("fresh-change")
        deadline = time.time() + 10
        fresh = None
        while time.time() < deadline:
            for r in list(seen["responses"]):
                if r.get("text") == "fresh-change":
                    fresh = r
            if fresh:
                break
            time.sleep(0.2)
        check("long-poll delivers a fresh clipboard change", fresh is not None, seen["responses"][-3:])

        st, body = req("GET", "/v1/sidecar/probe?path=/sdcard/Test", token, timeout=20)
        ok = st == 200 and b"fake.txt" in body
        check("sidecar list round-trip", ok, body)
        check("command response does not replay stale clipboard",
              bool(seen["kinds"]) and seen["kinds"][-1] == "", seen["kinds"][-3:])

        time.sleep(0.3)
        check("command delivered to exactly one poller",
              len(seen["cmds"]) == 1, seen["cmds"])

        # --- untargeted command targets the newest online phone, with BOTH
        # pollers live (the real anti-hijack scenario). The daemon's queue log
        # is the discriminator: the default-target resolution stamps the line
        # with `target=<id>`; delete that resolution and the same request logs
        # no target and any poller may take the command. The expected id is
        # read live from /v1/devices (registry order: online first, then newest
        # last_seen — the same rule newestOnlinePhoneID applies).
        try:
            log_off = os.path.getsize(log_path)
        except OSError:
            log_off = 0
        newest = None
        try:
            devs = json.loads(req("GET", "/v1/devices", token)[1]).get("devices", [])
            for d in devs:
                if d.get("kind") == "phone" and d.get("online"):
                    newest = d.get("id")
                    break
        except Exception:
            pass
        n_before = len(seen["cmd_devs"])
        st, body = req("GET", "/v1/sidecar/probe?path=/sdcard/Test", token, timeout=20)
        ok = st == 200 and b"fake.txt" in body
        tail = b""
        try:
            with open(log_path, "rb") as fh:
                fh.seek(log_off)
                tail = fh.read()
        except OSError:
            pass
        q_line = next((ln for ln in tail.decode(errors="replace").splitlines()
                       if ln.startswith("sidecar: queue list ")
                       and " waiters=" in ln), "")
        check("untargeted command targets the newest online phone",
              ok and newest is not None
              and f"target={newest}" in q_line
              and seen["cmd_devs"][n_before:] == [newest],
              (ok, newest, q_line, seen["cmd_devs"][n_before:], body[:120]))

        # --- targeted delivery: ?dev=phone-b must reach B only, never A
        n_before = len(seen["cmd_devs"])
        st, body = req("GET", "/v1/sidecar/probe?path=/sdcard/Test&dev=phone-b",
                       token, timeout=20)
        ok = st == 200 and b"fake.txt" in body
        check("targeted probe reaches only the named phone",
              ok and seen["cmd_devs"][n_before:] == ["phone-b"],
              (st, seen["cmd_devs"][n_before:], body[:120]))

        # --- a command targeted at an absent device: neither live poller may take
        # it; both hot-poll 204s (commands queued, no match) until the timeout fires.
        # The probe budget is wait 15 s x (1 + 6 retries) = 105 s, so the client
        # deadline sits above it and the elapsed window proves the arms ran out.
        n_before = len(seen["cmd_devs"])
        t0 = time.time()
        st, body = req("GET", "/v1/sidecar/probe?path=/sdcard/Nowhere&dev=phone-never",
                       token, timeout=140)
        dt = time.time() - t0
        check("command for an unknown device times out undelivered",
              st == 200 and b"timeout" in body and 90 <= dt < 130
              and seen["cmd_devs"][n_before:] == [],
              (st, round(dt, 1), body[:120], seen["cmd_devs"][n_before:]))

        # exec endpoint honours ?dev= too: the simulator has no exec handler, so
        # the command must reach exactly phone-a and time out there
        n_before = len(seen["cmd_devs"])
        st, body = req("POST", "/v1/sidecar/exec?dev=phone-a", token,
                       json.dumps({"argv": ["definitely-not-allowed", "x"],
                                   "timeoutMs": 1000}).encode(), timeout=25)
        ok = st == 200 and b'"ok":false' in body
        check("exec endpoint accepts ?dev= and routes to it",
              ok and seen["cmd_devs"][n_before:] == ["phone-a"],
              (body[:120], seen["cmd_devs"][n_before:]))

        set_clipboard_text("both-phones")
        ok = wait_for(lambda: seen["texts"].count("both-phones") >= 2, 8)
        check("clipboard change reaches both pollers", ok, seen["texts"][-4:])
        target = os.path.join(files_dir, "fake-download.txt")
        if os.path.exists(target):
            os.remove(target)
        st, body = req("GET", "/v1/sidecar/get?path=/sdcard/Test/fake.txt", token, timeout=20)
        got = open(target, "rb").read() if os.path.exists(target) else b""
        check("sidecar download saves the file", st == 200 and got == b"fake-body", body)
        if os.path.exists(target):
            os.remove(target)

        os.makedirs(transcript_dir, exist_ok=True)
        out = os.path.join(transcript_dir, "server-test.txt")
        if os.path.exists(out):
            os.remove(out)
        st, _ = req("POST", "/v1/file?name=server-test.txt&silent=1&dir=transcripts",
                    token, b"transcript-body", ctype="text/plain")
        check("transcript bucket honours the configured folder",
              st == 200 and os.path.exists(out), out)
        if os.path.exists(out):
            os.remove(out)

        # --- wiki feed: the only wiki writer. Patrol is retired: its endpoint
        # answers 410 and writes no inbox; the wiki reads wiki/feed.jsonl.
        legacy_wiki = os.path.join(tmp, "legacy-wiki")
        feed_dir = os.path.join(tmp, "wiki")
        os.makedirs(legacy_wiki, exist_ok=True)

        st, body = req("POST", "/v1/patrol/run", token, timeout=60)
        obj = json.loads(body or b"{}")
        check("patrol run is retired", st == 410 and obj.get("error") == "retired", obj)
        check("retired patrol writes no inbox",
              not os.path.exists(os.path.join(legacy_wiki, "inbox.md")))
        st, body = retry_req("GET", "/v1/patrol/stats", token)
        stats = json.loads(body or b"{}")
        check("patrol stats reports retired",
              st == 200 and stats.get("retired") is True
              and stats.get("wiki_configured") is False, body)

        # One upload per feed kind. The long transcript proves the <=200-char
        # preview rule and that the full text never enters the feed.
        # /v1/photo also writes the clipboard image; the named test pasteboard
        # may refuse that, so a 500 here can still mean the file landed. The
        # feed record is written as soon as the file is on disk, which is what
        # this check is about.
        st, _ = req("POST", "/v1/photo?name=feed-photo.jpg", token,
                    b"fake-photo-bytes", ctype="image/jpeg")
        check("feed photo upload handled", st in (200, 500), st)
        long_text = ("会议记录 " * 80) + "验证码 112233"
        st, _ = req("POST", "/v1/file?name=feed-note.txt&silent=1&dir=transcripts",
                    token, long_text.encode(), ctype="text/plain")
        check("feed transcript upload accepted", st == 200, st)
        st, _ = req("POST", "/v1/file?name=obs-feed.jpg.txt&silent=1&dir=transcripts",
                    token, "一只猫在沙发上。".encode(), ctype="text/plain")
        check("feed observation upload accepted", st == 200, st)
        st, _ = req("POST", "/v1/file?name=feed-report.pdf", token, b"pdf-body",
                    ctype="application/pdf")
        check("feed file upload accepted", st == 200, st)

        feed_path = os.path.join(feed_dir, "feed.jsonl")
        lines = []
        if os.path.exists(feed_path):
            with open(feed_path) as f:
                lines = [json.loads(x) for x in f if x.strip()]
        kinds = [r.get("kind") for r in lines]
        check("feed records photo/transcript/observation/file",
              {"photo", "transcript", "observation", "file"}.issubset(set(kinds)), kinds)
        photos = [r for r in lines if r.get("kind") == "photo"]
        check("feed photo carries no name or path",
              bool(photos) and all("rel" not in r and "preview" not in r
                                   and "feed-photo.jpg" not in json.dumps(r)
                                   for r in photos),
              photos[:1])
        transcripts = [r for r in lines if r.get("kind") == "transcript"
                       and r.get("rel") == "feed-note.txt"]
        check("feed transcript preview is capped at 200",
              bool(transcripts) and len(transcripts[-1].get("preview", "")) <= 200,
              transcripts[-1:] if transcripts else [])
        check("feed never carries the full transcript",
              bool(transcripts) and long_text not in json.dumps(transcripts[-1]))
        check("feed observation is its own kind", "observation" in kinds, kinds)
        files = [r for r in lines if r.get("kind") == "file"
                 and r.get("rel") == "feed-report.pdf"]
        check("feed file keeps a relative path", bool(files), lines[-3:])
        check("feed carries no absolute path",
              all(tmp not in json.dumps(r) for r in lines))
        seqs = [r.get("seq") for r in lines]
        check("feed sequence is monotonic", seqs == sorted(seqs) and len(set(seqs)) == len(seqs),
              seqs[-5:])

        hb_path = os.path.join(feed_dir, "heartbeat.json")
        hb = json.load(open(hb_path)) if os.path.exists(hb_path) else {}
        counts = hb.get("device_counts", {})
        check("feed heartbeat has at and seq",
              bool(hb.get("at")) and isinstance(hb.get("seq"), int)
              and isinstance(counts, dict), hb)
        check("feed heartbeat carries content-free device counts",
              "devices" in counts and "phones" in counts, counts)

        tail = b""
        try:
            with open(log_path, "rb") as lf:
                lf.seek(0, os.SEEK_END)
                lf.seek(max(0, lf.tell() - 65536))
                tail = lf.read()
        except Exception:
            pass
        check("patrol logs retirement only",
              b"patrol: retired" in tail and b"112233" not in tail, tail[-200:])

        st, _ = req("POST", "/v1/file?name=a&batch=b&i=0&n=100000", token, b"x",
                    ctype="text/plain")
        check("oversized batch rejected", st == 400, st)

        st, body = req("GET", "/v1/clip?rev=-1", token, timeout=5)
        current_rev = json.loads(body).get("rev", 0) if st == 200 else 0
        held = []
        def hold():
            try:
                held.append(req("GET", f"/v1/clip?rev={current_rev}&wait=3", token, timeout=8)[0])
            except Exception:
                held.append(0)
        threads = [threading.Thread(target=hold) for _ in range(32)]
        for th in threads:
            th.start()
        time.sleep(0.6)
        st, _ = req("GET", f"/v1/clip?rev={current_rev}&wait=1", token, timeout=5)
        check("poller cap returns 429", st == 429, st)
        for th in threads:
            th.join()

        big = os.path.join(files_dir, "server-test-big.bin")
        if os.path.exists(big):
            os.remove(big)
        payload = b"x" * (70 << 20)
        st, _ = req("POST", "/v1/file?name=server-test-big.bin&silent=1", token,
                    payload, ctype="application/octet-stream", timeout=60)
        size = os.path.getsize(big) if os.path.exists(big) else 0
        check("70 MB upload accepted", st == 200 and size == len(payload), (st, size))
        if os.path.exists(big):
            os.remove(big)

        # --- album index (Vision runs on the Mac; here we check the plumbing)
        thumb = os.path.join(tmp, "beach-test.jpg")
        try:
            from PIL import Image
            Image.new("RGB", (256, 192), (90, 150, 210)).save(thumb)
        except Exception:
            thumb = None
        if thumb:
            with open(thumb, "rb") as fh:
                st, _ = req("POST", "/v1/file?name=beach-test.jpg&silent=1&dir=album"
                            "&src=/sdcard/DCIM/Camera/beach-test.jpg", token,
                            fh.read(), ctype="image/jpeg")
            check("album thumbnail accepted", st == 200, st)
            indexed = wait_for(lambda: json.loads(req("GET", "/v1/album/stats", token)[1] or b"{}")
                               .get("indexed", 0) >= 1, 150)
            check("album thumbnail indexed", indexed, "Vision did not finish in 150 s")
            st, body = req("GET", "/v1/album/search?q=beach", token)
            hits = json.loads(body).get("results", []) if st == 200 else []
            check("album search finds the thumbnail",
                  st == 200 and any("beach-test" in h.get("path", "") for h in hits), body[:120])

        # --- the real phone-side transport (Http.java), not a Python stand-in
        jar = sorted(glob.glob(
            "/opt/homebrew/share/android-commandlinetools/platforms/android-*/android.jar"))
        http_src = os.path.join(ROOT, "src", "ai", "onezion", "phoneclip", "Http.java")
        if jar and os.path.isfile(http_src) and shutil.which("javac"):
            src = os.path.join(tmp, "java", "ai", "onezion", "phoneclip")
            os.makedirs(src, exist_ok=True)
            open(os.path.join(src, "HttpE2E.java"), "w").write("""
package ai.onezion.phoneclip;

public class HttpE2E {
    public static void main(String[] a) throws Exception {
        String base = a[0], token = a[1];
        String ping = Http.getTextOrNull(base + "/v1/ping", token);
        if (ping == null || !ping.contains("ok")) throw new AssertionError("ping");
        byte[] body = new byte[1 << 20];
        for (int i = 0; i < body.length; i++) body[i] = (byte) (i * 31);
        Http.post(base + "/v1/file?name=server-test-prod.bin&silent=1",
                token, "application/octet-stream", body);
        boolean rejected = false;
        try {
            Http.getTextOrNull(base + "/v1/ping", "wrong-token");
            rejected = false;
        } catch (Exception e) {
            rejected = true;
        }
        if (!rejected) throw new AssertionError("wrong token was accepted");
        System.out.println("PROD_OK");
    }
}
""")
            out = os.path.join(tmp, "jclasses")
            cp = jar[-1]
            r = subprocess.run(["javac", "--release", "17", "-cp", cp,
                                "-sourcepath", os.path.join(ROOT, "src"), "-d", out,
                                os.path.join(src, "HttpE2E.java"), http_src],
                               capture_output=True, text=True)
            if r.returncode == 0:
                # JDK 26 emits this binary name for HttpE2E; see the follow-up brief.
                r = subprocess.run(["java", "-cp", cp + ":" + out,
                                    "ai.onezion.phoneclip.HttpE2E", BASE, token],
                                   capture_output=True, text=True, timeout=90)
                check("production Http client talks to the server",
                      r.returncode == 0 and "PROD_OK" in r.stdout,
                      (r.stdout[-120:], r.stderr[-200:]))
                f = os.path.join(files_dir, "server-test-prod.bin")
                check("production client uploaded a file", os.path.exists(f))
                if os.path.exists(f):
                    os.remove(f)
            else:
                check("production Http client compiled", False, r.stderr[-200:])
        else:
            print("SKIP  production Http client (javac or android.jar unavailable)")

        stop.set()
    finally:
        proc.terminate()
        try:
            proc.wait(timeout=5)
        except Exception:
            proc.kill()
        # The named pasteboard is private to this run; emptying it is hygiene,
        # not a restore of the owner's clipboard (which was never touched).
        try:
            clip("clear")
        except Exception:
            pass
        if not upstream_down.is_set():
            try:
                upstream_srv.shutdown()
                upstream_srv.server_close()
            except Exception:
                pass
        try:
            redirect_srv.shutdown()
            redirect_srv.server_close()
        except Exception:
            pass
        shutil.rmtree(tmp, ignore_errors=True)

    print(f"\nRESULT: {len(passed)} passed, {len(failed)} failed")
    return 0 if not failed else 1

if __name__ == "__main__":
    sys.exit(main())
