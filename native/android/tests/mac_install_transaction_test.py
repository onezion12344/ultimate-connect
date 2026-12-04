#!/usr/bin/python3
"""Fake integration tests for tools/mac_install_transaction.py.

Every launchd and codesign call goes to the fakes in this directory; the
health endpoint is a throwaway loopback HTTP server started by the test. Each
test uses its own temp directory. No real daemon, install, GUI, network beyond
127.0.0.1, or production path is touched.
"""

import contextlib
import errno
import http.server
import io
import json
import os
import plistlib
import shutil
import signal
import subprocess
import sys
import tempfile
import threading
import time
import unittest
import unittest.mock as mock

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
HELPER = os.path.join(ROOT, "tools", "mac_install_transaction.py")
ROLLOUT = os.path.join(ROOT, "tools", "launchd_rollout.py")
FAKE_LAUNCHCTL = os.path.join(HERE, "fake_launchctl.py")
FAKE_CODESIGN = os.path.join(HERE, "fake_codesign.py")
INSTALL_SH = os.path.join(ROOT, "install-mac.sh")

sys.path.insert(0, os.path.join(ROOT, "tools"))
import mac_install_transaction as tx  # noqa: E402

LABEL = "ai.onezion.test.install"
DOMAIN = "gui/501"
TARGET = DOMAIN + "/" + LABEL
TOKEN = "test-token-do-not-print-4f8a"


class HealthServer(object):
    """Authenticated loopback /v1/ping; healthy only for accepted markers."""

    def __init__(self, marker_path, accepted_markers, token=TOKEN):
        self.marker_path = marker_path
        self.accepted_markers = set(accepted_markers)
        self.token = token
        self.requests = []
        outer = self

        class Handler(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                if self.path != "/v1/ping":
                    self.send_response(404)
                    self.end_headers()
                    return
                auth_ok = self.headers.get("x-phoneclip-token", "") == outer.token
                marker = ""
                try:
                    with open(outer.marker_path) as handle:
                        marker = handle.read().strip()
                except OSError:
                    pass
                healthy = auth_ok and marker in outer.accepted_markers
                outer.requests.append({"auth_ok": auth_ok, "marker": marker})
                body = b'{"ok":true}' if healthy else b'{"ok":false}'
                self.send_response(200 if healthy else 500)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *_args):
                pass

        self.httpd = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.port = self.httpd.server_address[1]
        self.thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)
        self.thread.start()

    def close(self):
        self.httpd.shutdown()
        self.httpd.server_close()
        self.thread.join(timeout=5)


def make_bundle(path, marker):
    macros = os.path.join(path, "Contents", "MacOS")
    os.makedirs(macros)
    executable = os.path.join(macros, "PhoneClip")
    with open(executable, "w") as handle:
        handle.write("#!/bin/sh\nexit 0\n")
    os.chmod(executable, 0o755)
    with open(os.path.join(path, "Contents", "Info.plist"), "wb") as handle:
        plistlib.dump({
            "CFBundleExecutable": "PhoneClip",
            "CFBundleIdentifier": "ai.onezion.test.install",
            "CFBundleName": "PhoneClip",
        }, handle)
    with open(os.path.join(path, "Contents", "marker"), "w") as handle:
        handle.write(marker)


def marker_of(bundle):
    try:
        with open(os.path.join(bundle, "Contents", "marker")) as handle:
            return handle.read().strip()
    except OSError:
        return None


def read_bytes(path):
    with open(path, "rb") as handle:
        return handle.read()


class InstallTransactionTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="mac-install-txn-")
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.parent = os.path.join(self.tmp, "Applications")
        self.launch_agents = os.path.join(self.tmp, "LaunchAgents")
        self.launchctl_state = os.path.join(self.tmp, "fake-launchctl")
        self.codesign_state = os.path.join(self.tmp, "fake-codesign")
        for path in (self.parent, self.launch_agents,
                     self.launchctl_state, self.codesign_state):
            os.makedirs(path)
        self.dest = os.path.join(self.parent, "PhoneClip.app")
        self.plist = os.path.join(
            self.launch_agents, "ai.onezion.test.install.plist")
        self.config = os.path.join(self.tmp, "config.json")
        self.legacy_plist = os.path.join(
            self.launch_agents, "com.onezion.phoneclipd.plist")
        with open(self.legacy_plist, "w") as handle:
            handle.write("legacy placeholder — installer must not touch\n")
        self.source = os.path.join(self.tmp, "src", "PhoneClip.app")
        make_bundle(self.source, "new")
        self.server = None
        self.write_config()
        self.write_launchctl_plan({"initially_loaded": False, "pid": 4242})
        self.write_codesign_plan({})
        self.server = None
        self.warm_fakes()

    def tearDown(self):
        if self.server is not None:
            self.server.close()

    # -- harness ---------------------------------------------------------

    def write_config(self, token=TOKEN):
        config = {
            "token": token,
            "port": self.server.port if self.server else 1,
            "transcript_dir": "/tmp/custom-transcripts",
            "patrol_enabled": True,
            "wiki_dir": "/tmp/custom-wiki",
        }
        with open(self.config, "w") as handle:
            json.dump(config, handle, sort_keys=True)

    def start_server(self, accepted_markers, token=TOKEN):
        os.makedirs(self.parent, exist_ok=True)
        marker_path = os.path.join(self.dest, "Contents", "marker")
        self.server = HealthServer(marker_path, accepted_markers, token)
        self.write_config(token)

    def write_launchctl_plan(self, plan):
        base = {"target": TARGET, "domain": DOMAIN, "pid": 4242}
        base.update(plan)
        with open(os.path.join(self.launchctl_state, "plan.json"), "w") as handle:
            json.dump(base, handle)

    def write_codesign_plan(self, plan):
        with open(os.path.join(self.codesign_state, "plan.json"), "w") as handle:
            json.dump(plan, handle)

    def warm_fakes(self):
        env = self.env()
        for fake in (FAKE_LAUNCHCTL, FAKE_CODESIGN):
            subprocess.run([sys.executable, fake, "warmup"],
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                           env=env, timeout=10)

    def env(self):
        env = os.environ.copy()
        env["FAKE_LAUNCHCTL_STATE"] = self.launchctl_state
        env["FAKE_CODESIGN_STATE"] = self.codesign_state
        return env

    def make_old_install(self, pid=111):
        make_bundle(self.dest, "old")
        with open(self.plist, "wb") as handle:
            plistlib.dump({
                "Label": LABEL,
                "ProgramArguments": [
                    os.path.join(self.dest, "Contents", "MacOS", "PhoneClip"),
                ],
                "RunAtLoad": True,
                "KeepAlive": True,
            }, handle)
        self.old_plist_bytes = read_bytes(self.plist)
        self.write_launchctl_plan({
            "initially_loaded": True,
            "pid": pid,
            "pid_after_bootstrap": 4242,
        })

    def install_args(self, extra=None, stop_timeout=1.2, health_timeout=0.5):
        args = [
            "install",
            "--source", self.source,
            "--dest", self.dest,
            "--label", LABEL,
            "--domain", DOMAIN,
            "--plist", self.plist,
            "--config", self.config,
            "--launchctl", FAKE_LAUNCHCTL,
            "--codesign", FAKE_CODESIGN,
            "--rollout-helper", ROLLOUT,
            "--stop-timeout", str(stop_timeout),
            "--interval", "0.02",
            "--cmd-timeout", "3",
            "--teardown-timeout", "1.2",
            "--bootstrap-timeout", "1.2",
            "--presence-timeout", "0.8",
            "--health-timeout", str(health_timeout),
            "--health-attempt-timeout", "0.4",
            "--request-timeout", "0.3",
        ]
        if extra:
            args.extend(extra)
        return args

    def install(self, extra=None, stop_timeout=1.2, health_timeout=0.5):
        proc = subprocess.run(
            [sys.executable, HELPER] + self.install_args(
                extra, stop_timeout, health_timeout),
            stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            universal_newlines=True, env=self.env(), timeout=40,
        )
        lines = [line for line in proc.stdout.splitlines() if line.strip()]
        payload = json.loads(lines[-1]) if lines else None
        return proc, payload

    def install_in_process(self, extra=None, stop_timeout=1.2,
                           health_timeout=0.5):
        """Run tx.install in this process so syscalls can be wrapped.

        The helper installs SIGINT/SIGTERM handlers; they are restored after
        every run. The fake state directories reach the child fakes through
        the patched environment.
        """
        args = tx.build_parser().parse_args(
            self.install_args(extra, stop_timeout, health_timeout))
        out, err = io.StringIO(), io.StringIO()
        handlers = {sig: signal.getsignal(sig)
                    for sig in (signal.SIGINT, signal.SIGTERM)}
        try:
            with mock.patch.dict(os.environ, {
                    "FAKE_LAUNCHCTL_STATE": self.launchctl_state,
                    "FAKE_CODESIGN_STATE": self.codesign_state}):
                with contextlib.redirect_stdout(out), \
                        contextlib.redirect_stderr(err):
                    code = tx.install(args)
        finally:
            for sig, handler in handlers.items():
                signal.signal(sig, handler)
        lines = [line for line in out.getvalue().splitlines() if line.strip()]
        payload = json.loads(lines[-1]) if lines else None
        return code, payload, err.getvalue()

    def install_with_injected_syscall(self, kind, call_number):
        """Terminate immediately after a real swap syscall, before its flag.

        `kind` is "rename" or "replace"; `call_number` is the 1-based rename
        index (1 = destination -> retained previous, 2 = stage -> destination).
        The exception is raised inside the signal-deferral block, exactly in
        the interval the deferral cannot protect against a synthetic test.
        """
        self.start_server({"old"})
        self.make_old_install(pid=111)
        real_rename = os.rename
        real_replace = os.replace
        state = {"renames": 0}

        def injected_rename(src, dst):
            real_rename(src, dst)
            state["renames"] += 1
            if kind == "rename" and state["renames"] == call_number:
                raise tx.TerminationRequested(signal.SIGTERM)

        def injected_replace(src, dst):
            real_replace(src, dst)
            raise tx.TerminationRequested(signal.SIGTERM)

        patchers = [mock.patch.object(tx, "_rename", injected_rename)]
        if kind == "replace":
            patchers.append(mock.patch.object(tx, "_replace", injected_replace))
        for patcher in patchers:
            patcher.start()
            self.addCleanup(patcher.stop)
        return self.install_in_process()

    def calls(self, state_dir):
        path = os.path.join(state_dir, "calls.jsonl")
        if not os.path.exists(path):
            return []
        out = []
        with open(path) as handle:
            for line in handle:
                out.append(json.loads(line))
        return out

    def launchctl_calls(self):
        return self.calls(self.launchctl_state)

    def launchctl_verbs(self):
        return [call["argv"][0] for call in self.launchctl_calls()]

    def artifacts(self):
        names = []
        for name in os.listdir(self.parent):
            if name.startswith(".PhoneClip.app."):
                names.append(os.path.join(self.parent, name))
        for name in os.listdir(self.launch_agents):
            if name.startswith(os.path.basename(self.plist) + "."):
                names.append(os.path.join(self.launch_agents, name))
        return names

    def read_plist(self, path=None):
        with open(path or self.plist, "rb") as handle:
            return plistlib.load(handle)

    # -- success paths ---------------------------------------------------

    def test_fresh_install_with_two_authenticated_checks(self):
        self.start_server({"new"})
        config_before = read_bytes(self.config)
        proc, payload = self.install()
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertTrue(payload["ok"], payload)
        self.assertEqual(payload["pid"], 4242)
        self.assertTrue(payload["new_pid"])
        self.assertEqual(payload["events"][:5], [
            "staged", "stop_confirmed", "swapped", "plist_installed", "healthy",
        ])
        self.assertEqual(marker_of(self.dest), "new")
        installed = self.read_plist()
        self.assertEqual(installed["ProgramArguments"], [
            os.path.join(self.dest, "Contents", "MacOS", "PhoneClip"),
        ])
        self.assertEqual(len(self.server.requests), 2)
        self.assertTrue(all(r["auth_ok"] for r in self.server.requests))
        self.assertEqual(payload["health_checks"], 2)
        self.assertEqual(read_bytes(self.config), config_before)
        self.assertEqual(self.artifacts(), [])
        self.assertTrue(os.path.exists(self.legacy_plist))
        self.assertNotIn(TOKEN, proc.stdout)
        self.assertNotIn(TOKEN, proc.stderr)
        for state_dir in (self.launchctl_state, self.codesign_state):
            calls = os.path.join(state_dir, "calls.jsonl")
            self.assertNotIn(TOKEN, read_bytes(calls).decode("utf-8", "replace"))

    def test_upgrade_keeps_custom_config_and_cleans_artifacts(self):
        self.start_server({"old", "new"})
        self.make_old_install(pid=111)
        config_before = read_bytes(self.config)
        proc, payload = self.install()
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertTrue(payload["ok"], payload)
        self.assertEqual(payload["prior"]["pid"], 111)
        self.assertEqual(payload["pid"], 4242)
        self.assertTrue(payload["new_pid"])
        self.assertIn("prior_health", payload["events"])
        self.assertEqual(marker_of(self.dest), "new")
        self.assertEqual(len(self.server.requests), 4)  # baseline + new app
        self.assertTrue(all(r["auth_ok"] for r in self.server.requests))
        self.assertEqual(read_bytes(self.config), config_before)
        self.assertEqual(self.artifacts(), [])
        self.assertTrue(os.path.exists(self.legacy_plist))

    def test_transient_bootstrap_error_is_retried(self):
        self.start_server({"new"})
        self.write_launchctl_plan({
            "initially_loaded": False,
            "bootstrap_results": [{
                "rc": 37,
                "msg": "Bootstrap failed: 37: Operation already in progress",
            }],
        })
        proc, payload = self.install()
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertTrue(payload["ok"], payload)
        self.assertGreaterEqual(payload["bootstrap_attempts"], 2)
        self.assertGreaterEqual(self.launchctl_verbs().count("bootstrap"), 2)
        self.assertLess(
            payload["events"].index("stop_confirmed"),
            payload["events"].index("swapped"),
        )
        self.assertLess(
            payload["events"].index("swapped"),
            payload["events"].index("healthy"),
        )

    def test_custom_plist_requires_explicit_adopt(self):
        self.start_server({"old", "new"})
        make_bundle(self.dest, "old")
        with open(self.plist, "wb") as handle:
            plistlib.dump({
                "Label": LABEL,
                "ProgramArguments": ["/usr/local/bin/something-else"],
            }, handle)
        original = read_bytes(self.plist)
        proc, payload = self.install()
        self.assertEqual(proc.returncode, 2, proc.stderr)
        self.assertIn("points outside", payload["reason"])
        self.assertEqual(marker_of(self.dest), "old")
        self.assertEqual(read_bytes(self.plist), original)
        self.assertEqual(self.launchctl_calls(), [])
        self.assertEqual(self.artifacts(), [])

        self.write_launchctl_plan({
            "initially_loaded": True, "pid": 123, "pid_after_bootstrap": 4242,
        })
        proc, payload = self.install(["--adopt-plist"])
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertTrue(payload["ok"], payload)
        self.assertEqual(marker_of(self.dest), "new")

    # -- failure and rollback paths --------------------------------------

    def test_health_failure_rolls_back_and_restores_prior_app(self):
        self.start_server({"old"})
        self.make_old_install(pid=111)
        config_before = read_bytes(self.config)
        proc, payload = self.install()
        self.assertEqual(proc.returncode, 4, proc.stderr)
        self.assertFalse(payload["ok"])
        rollback = payload["rollback"]
        self.assertTrue(rollback["ok"], rollback)
        self.assertTrue(rollback["stop_confirmed"])
        self.assertTrue(rollback["app_restored"])
        self.assertTrue(rollback["plist_restored"])
        self.assertTrue(rollback["restarted"])
        self.assertTrue(rollback["health_ok"])
        self.assertEqual(marker_of(self.dest), "old")
        self.assertEqual(read_bytes(self.plist), self.old_plist_bytes)
        self.assertEqual(read_bytes(self.config), config_before)
        self.assertEqual(self.artifacts(), [])
        self.assertTrue(os.path.exists(self.legacy_plist))

    def test_failed_health_on_fresh_install_removes_only_new_state(self):
        self.start_server(set())
        config_before = read_bytes(self.config)
        proc, payload = self.install()
        self.assertEqual(proc.returncode, 4, proc.stderr)
        rollback = payload["rollback"]
        self.assertTrue(rollback["ok"], rollback)
        self.assertFalse(os.path.lexists(self.dest))
        self.assertFalse(os.path.lexists(self.plist))
        self.assertEqual(read_bytes(self.config), config_before)
        self.assertTrue(os.path.exists(self.legacy_plist))
        self.assertEqual(self.artifacts(), [])

    def test_rollback_failure_retains_old_artifacts(self):
        self.start_server({"old"})
        self.make_old_install(pid=111)
        self.write_launchctl_plan({
            "initially_loaded": True,
            "pid": 111,
            "print_fail_after_bootstraps": 1,
            "print_fail": {"rc": 1, "msg": "launchctl: Operation not permitted"},
        })
        config_before = read_bytes(self.config)
        proc, payload = self.install()
        self.assertEqual(proc.returncode, 5, proc.stderr)
        rollback = payload["rollback"]
        self.assertFalse(rollback["ok"])
        self.assertFalse(rollback["stop_confirmed"])
        self.assertTrue(payload["artifacts"])
        for path in payload["artifacts"]:
            self.assertTrue(os.path.lexists(path), path)
        retained = [p for p in payload["artifacts"]
                    if os.path.basename(p).startswith(".PhoneClip.app.prev-")]
        self.assertEqual(len(retained), 1)
        self.assertEqual(marker_of(retained[0]), "old")
        retained_plists = [
            p for p in payload["artifacts"]
            if ".plist.rollback-" in os.path.basename(p)
        ]
        self.assertEqual(len(retained_plists), 1)
        self.assertEqual(read_bytes(retained_plists[0]), self.old_plist_bytes)
        self.assertEqual(marker_of(self.dest), "new")
        self.assertEqual(read_bytes(self.config), config_before)

    def test_stop_timeout_changes_nothing(self):
        self.start_server({"old", "new"})
        self.make_old_install(pid=111)
        self.write_launchctl_plan({
            "initially_loaded": True,
            "pid": 111,
            "teardown_polls": 100000,
        })
        original = read_bytes(self.plist)
        proc, payload = self.install(stop_timeout=0.4)
        self.assertEqual(proc.returncode, 3, proc.stderr)
        self.assertEqual(payload["phase"], "stop")
        self.assertFalse(payload["stop_ok"])
        self.assertTrue(payload["rollback"]["no_swap"])
        self.assertTrue(payload["rollback"]["ok"], payload["rollback"])
        self.assertEqual(marker_of(self.dest), "old")
        self.assertEqual(read_bytes(self.plist), original)
        self.assertNotIn("bootstrap", self.launchctl_verbs())
        self.assertEqual(self.artifacts(), [])

    def test_same_pid_is_rejected_and_rolled_back(self):
        self.start_server({"old", "new"})
        self.make_old_install(pid=111)
        self.write_launchctl_plan({"initially_loaded": True, "pid": 111})
        proc, payload = self.install()
        self.assertEqual(proc.returncode, 4, proc.stderr)
        self.assertEqual(payload["phase"], "pid")
        self.assertTrue(payload["rollback"]["ok"], payload["rollback"])
        self.assertEqual(marker_of(self.dest), "old")

    def test_bad_signature_aborts_before_any_launchctl_call(self):
        self.start_server({"old", "new"})
        self.make_old_install(pid=111)
        self.write_codesign_plan({"fail_all": True})
        original = read_bytes(self.plist)
        proc, payload = self.install()
        self.assertEqual(proc.returncode, 2, proc.stderr)
        self.assertIn("signature invalid", payload["reason"])
        self.assertEqual(self.launchctl_calls(), [])
        self.assertEqual(marker_of(self.dest), "old")
        self.assertEqual(read_bytes(self.plist), original)
        self.assertEqual(self.artifacts(), [])

    def test_executable_mapping_validation(self):
        self.start_server({"old", "new"})
        self.make_old_install(pid=111)
        info = os.path.join(self.source, "Contents", "Info.plist")
        with open(info, "wb") as handle:
            plistlib.dump({"CFBundleExecutable": "Ghost"}, handle)
        proc, payload = self.install()
        self.assertEqual(proc.returncode, 2, proc.stderr)
        self.assertIn("executable", payload["reason"])
        self.assertEqual(self.launchctl_calls(), [])
        self.assertEqual(self.artifacts(), [])

    # -- plist backup integrity ------------------------------------------

    def test_backup_write_enospc_leaves_no_partial_backup(self):
        plist = os.path.join(self.tmp, "unit.plist")
        backup = plist + ".rollback-fixed"
        with open(plist, "wb") as handle:
            handle.write(b"<plist>original</plist>")
        calls = []

        def writer(fd, data):
            calls.append(bytes(data))
            if len(calls) == 1:
                os.write(fd, bytes(data)[:3])
                return 3
            raise OSError(errno.ENOSPC, "No space left on device")

        with self.assertRaises(tx.Precondition):
            tx.prepare_plist_backup(plist, backup, writer=writer)
        self.assertFalse(os.path.lexists(backup))
        leftovers = [name for name in os.listdir(self.tmp)
                     if name.startswith("unit.plist.rollback-fixed.tmp-")]
        self.assertEqual(leftovers, [])

    def test_corrupt_backup_is_never_restored(self):
        plist = os.path.join(self.tmp, "unit.plist")
        backup = plist + ".rollback-fixed"
        with open(plist, "wb") as handle:
            handle.write(b"ORIGINAL-PLIST")
        digest = tx.prepare_plist_backup(plist, backup)
        with open(backup, "wb") as handle:
            handle.write(b"CORRUPTED-BYTES")
        with open(plist, "wb") as handle:
            handle.write(b"NEW-APP-PLIST")
        ok, detail = tx.restore_plist_from_backup(plist, backup, digest)
        self.assertFalse(ok)
        self.assertIn("digest", detail)
        self.assertEqual(read_bytes(plist), b"NEW-APP-PLIST")

        good_plist = os.path.join(self.tmp, "unit2.plist")
        good_backup = good_plist + ".rollback-fixed"
        with open(good_plist, "wb") as handle:
            handle.write(b"OLD-GOOD")
        good_digest = tx.prepare_plist_backup(good_plist, good_backup)
        with open(good_plist, "wb") as handle:
            handle.write(b"REPLACED")
        ok, detail = tx.restore_plist_from_backup(
            good_plist, good_backup, good_digest)
        self.assertTrue(ok, detail)
        self.assertEqual(read_bytes(good_plist), b"OLD-GOOD")

    def test_backup_preparation_failure_aborts_before_stop(self):
        self.start_server({"old", "new"})
        self.make_old_install(pid=111)
        backup = self.plist + ".rollback-fixed"
        os.makedirs(backup)  # occupies the nonclobbering backup path
        proc, payload = self.install(["--transaction-id", "fixed"])
        self.assertEqual(proc.returncode, 2, proc.stderr)
        self.assertIn("backup", payload["reason"].lower())
        verbs = self.launchctl_verbs()
        self.assertNotIn("bootout", verbs)
        self.assertNotIn("bootstrap", verbs)
        self.assertEqual(marker_of(self.dest), "old")
        self.assertEqual(read_bytes(self.plist), self.old_plist_bytes)
        self.assertTrue(os.path.isdir(backup))
        self.assertEqual(
            [name for name in os.listdir(self.parent)
             if name.startswith(".PhoneClip.app.")], [])

    # -- runtime states that cannot be restored --------------------------

    def test_loaded_agent_without_plist_refuses_update(self):
        self.start_server({"old", "new"})
        make_bundle(self.dest, "old")
        self.write_launchctl_plan({"initially_loaded": True, "pid": 111})
        proc, payload = self.install()
        self.assertEqual(proc.returncode, 2, proc.stderr)
        self.assertIn("plist is absent", payload["reason"])
        self.assertEqual(self.launchctl_verbs(), ["print"])
        self.assertFalse(os.path.lexists(self.plist))
        self.assertEqual(marker_of(self.dest), "old")
        self.assertEqual(self.artifacts(), [])

    # -- termination signals ---------------------------------------------

    def test_defer_termination_holds_signal_until_checkpoint(self):
        seen = []

        def handler(signum, _frame):
            seen.append(signum)

        previous = signal.signal(signal.SIGTERM, handler)
        try:
            with tx.defer_termination():
                os.kill(os.getpid(), signal.SIGTERM)
                time.sleep(0.1)
                self.assertEqual(seen, [])  # still pending inside the block
            deadline = time.time() + 2
            while not seen and time.time() < deadline:
                time.sleep(0.01)
            self.assertEqual(seen, [signal.SIGTERM])
        finally:
            signal.signal(signal.SIGTERM, previous)

    def signal_plan(self, signum, prints):        self.write_launchctl_plan({
            "initially_loaded": True,
            "pid": 111,
            "pid_after_bootstrap": 4242,
            "signal_install_prints": prints,
            "signal_number": int(signum),
        })

    def test_sigterm_during_stop_rolls_back_and_ignores_repeat(self):
        self.start_server({"old"})
        self.make_old_install(pid=111)
        # 1 = prior-state probe, 2 = stop confirmation; 3 = the rollback's
        # own stop probe, where a repeated signal must be ignored.
        self.signal_plan(signal.SIGTERM, [2, 3])
        proc, payload = self.install()
        self.assertEqual(proc.returncode, 4, proc.stderr)
        self.assertEqual(payload["interrupted"], "SIGTERM")
        rollback = payload["rollback"]
        self.assertTrue(rollback["ok"], rollback)
        self.assertEqual(marker_of(self.dest), "old")
        self.assertEqual(read_bytes(self.plist), self.old_plist_bytes)
        self.assertTrue(rollback["health_ok"])
        self.assertGreaterEqual(len(payload["termination_signals"]), 2)
        self.assertEqual(self.artifacts(), [])

    def test_sigint_during_rollout_rolls_back(self):
        self.start_server({"old"})
        self.make_old_install(pid=111)
        # 1 = prior probe, 2 = stop probe, 3 = rollout teardown probe,
        # 4 = rollout presence probe (bootstrap already happened).
        self.signal_plan(signal.SIGINT, [4])
        proc, payload = self.install()
        self.assertEqual(proc.returncode, 4, proc.stderr)
        self.assertEqual(payload["interrupted"], "SIGINT")
        rollback = payload["rollback"]
        self.assertTrue(rollback["ok"], rollback)
        self.assertFalse(rollback["no_swap"])
        self.assertEqual(marker_of(self.dest), "old")
        self.assertEqual(read_bytes(self.plist), self.old_plist_bytes)
        self.assertTrue(rollback["health_ok"])
        self.assertEqual(self.artifacts(), [])

    def assert_interrupted_restore(self, code, payload, stderr, evidence):
        """The interrupted install must leave the pre-install state running."""
        self.assertEqual(code, tx.EXIT_ROLLED_BACK, stderr)
        self.assertFalse(payload["ok"], payload)
        self.assertEqual(payload["interrupted"], "SIGTERM")
        self.assertIn(evidence, payload["swap_evidence"], payload)
        rollback = payload["rollback"]
        self.assertFalse(rollback["no_swap"], rollback)
        self.assertTrue(rollback["ok"], rollback)
        self.assertTrue(rollback["stop_confirmed"], rollback)
        self.assertTrue(rollback["app_restored"], rollback)
        self.assertTrue(rollback["plist_restored"], rollback)
        self.assertTrue(rollback["restarted"], rollback)
        self.assertTrue(rollback["health_ok"], rollback)
        self.assertEqual(marker_of(self.dest), "old")
        self.assertEqual(read_bytes(self.plist), self.old_plist_bytes)
        self.assertEqual(self.artifacts(), [])

    def test_interrupt_after_retaining_old_bundle_restores_it(self):
        # The real rename(dest -> prev) completed, the checkpoint did not.
        code, payload, stderr = self.install_with_injected_syscall("rename", 1)
        self.assert_interrupted_restore(
            code, payload, stderr, "prev-identity")
        self.assertFalse(payload["old_moved"])  # stale in-memory flag
        self.assertFalse(payload["swapped_bundle"])
        self.assertTrue(payload["swap_state"]["old_moved"])
        self.assertFalse(payload["swap_state"]["new_in_place"])

    def test_interrupt_after_new_bundle_lands_restores_old_bundle(self):
        # rename(stage -> dest) completed, its checkpoint did not.
        code, payload, stderr = self.install_with_injected_syscall("rename", 2)
        self.assert_interrupted_restore(
            code, payload, stderr, "dest-identity")
        self.assertFalse(payload["swapped_bundle"])  # stale in-memory flag
        self.assertTrue(payload["swap_state"]["old_moved"])
        self.assertTrue(payload["swap_state"]["new_in_place"])
        self.assertFalse(payload["swap_state"]["plist_swapped"])

    def test_interrupt_after_plist_replace_restores_old_plist(self):
        # replace(plist_stage -> plist) completed, its checkpoint did not.
        code, payload, stderr = self.install_with_injected_syscall("replace", 0)
        self.assert_interrupted_restore(
            code, payload, stderr, "plist-identity")
        self.assertFalse(payload["swapped_plist"])  # stale in-memory flag
        self.assertTrue(payload["swap_state"]["plist_swapped"])
        restored = self.read_plist()
        self.assertEqual(restored["ProgramArguments"], [
            os.path.join(self.dest, "Contents", "MacOS", "PhoneClip"),
        ])

    # -- health subcommand and static guards -----------------------------

    def test_health_subcommand_reports_status_only(self):
        right_token = "testomer-jiw-3j4-2k1"
        wrong_token = "testwrong-token-x9"
        self.start_server({"new"}, token=right_token)
        marker = os.path.join(self.dest, "Contents", "marker")
        os.makedirs(os.path.dirname(marker))
        with open(marker, "w") as handle:
            handle.write("new")
        self.write_config(wrong_token)
        proc = subprocess.run(
            [sys.executable, HELPER, "health", "--config", self.config,
             "--request-timeout", "0.3"],
            stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            universal_newlines=True, env=self.env(), timeout=10,
        )
        self.assertEqual(proc.returncode, 1)
        self.assertEqual(proc.stdout, "")
        self.assertEqual(proc.stderr.strip(), "health: failed")
        self.assertNotIn(wrong_token, proc.stdout + proc.stderr)

        self.write_config(right_token)
        before = len(self.server.requests)
        proc = subprocess.run(
            [sys.executable, HELPER, "health", "--config", self.config,
             "--request-timeout", "0.3"],
            stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            universal_newlines=True, env=self.env(), timeout=10,
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertEqual(proc.stderr.strip(), "health: ok")
        self.assertEqual(len(self.server.requests) - before, 2)

    def test_health_subcommand_fails_closed_on_missing_config(self):
        proc = subprocess.run(
            [sys.executable, HELPER, "health",
             "--config", os.path.join(self.tmp, "absent.json")],
            stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            universal_newlines=True, env=self.env(), timeout=10,
        )
        self.assertEqual(proc.returncode, 1)
        self.assertEqual(proc.stderr.strip(), "health: failed")

    def test_install_script_has_no_implicit_legacy_migration_or_token_output(self):
        with open(INSTALL_SH) as handle:
            source = handle.read()
        self.assertIn("mac_install_transaction.py", source)
        self.assertNotIn("com.onezion.phoneclipd", source)
        self.assertNotIn("TOKEN=", source)
        self.assertNotIn("$TOKEN", source)
        with open(HELPER) as handle:
            helper = handle.read()
        for token in ("pkill", "killall", "com.onezion.phoneclipd"):
            self.assertNotIn(token, helper)


if __name__ == "__main__":
    unittest.main(verbosity=2)
