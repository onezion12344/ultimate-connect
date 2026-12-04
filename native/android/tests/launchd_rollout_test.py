#!/usr/bin/python3
"""Tests for tools/launchd_rollout.py, driven by tests/fake_launchctl.py.

No real launchctl, no daemon, no config, no network, no UI. Every launchctl
call goes to the fake; the health callback is a local file counter. Each test
uses a throwaway temp directory and small timeouts.
"""

import json
import os
import shutil
import subprocess
import sys
import tempfile
import time
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(HERE)
HELPER = os.path.join(ROOT, "tools", "launchd_rollout.py")
FAKE = os.path.join(HERE, "fake_launchctl.py")

LABEL = "ai.onezion.test.rollout"
DOMAIN = "gui/501"
TARGET = DOMAIN + "/" + LABEL


class RolloutTestCase(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="launchd-rollout-")
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.plist = os.path.join(self.tmp, "ai.onezion.test.rollout.plist")
        with open(self.plist, "w") as handle:
            handle.write("<plist/>\n")
        self.health_counter = os.path.join(self.tmp, "health-count")
        self.write_plan({})
        # Warm the fake interpreter so a phase budget measures the helper,
        # not cold Python start-up on a loaded machine.
        env = os.environ.copy()
        env["FAKE_LAUNCHCTL_STATE"] = self.tmp
        subprocess.run(
            [sys.executable, FAKE, "warmup"],
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
            env=env, timeout=10,
        )

    # -- harness ---------------------------------------------------------

    def write_plan(self, plan):
        base = {"target": TARGET, "domain": DOMAIN, "pid": 4242}
        base.update(plan)
        with open(os.path.join(self.tmp, "plan.json"), "w") as handle:
            json.dump(base, handle)

    def health_cmd(self, ok_at):
        # Increments a local counter; passes from the ok_at-th invocation on.
        return (
            'n=0; if [ -f "%s" ]; then n=$(cat "%s"); fi; '
            'n=$((n+1)); echo "$n" > "%s"; [ "$n" -ge %d ]'
        ) % (self.health_counter, self.health_counter, self.health_counter, ok_at)

    def health_attempts(self):
        try:
            with open(self.health_counter) as handle:
                return int(handle.read().strip())
        except (OSError, ValueError):
            return 0

    def calls(self):
        path = os.path.join(self.tmp, "calls.jsonl")
        if not os.path.exists(path):
            return []
        out = []
        with open(path) as handle:
            for line in handle:
                out.append(json.loads(line))
        return out

    def verbs(self):
        return [call["argv"][0] for call in self.calls()]

    def rollout(self, plan, health_ok_at=1, extra=None, teardown_timeout=3.0,
                bootstrap_timeout=3.0, presence_timeout=1.5, health_timeout=3.0,
                plist=None, health_cmd=None):
        self.write_plan(plan)
        args = [
            sys.executable, HELPER,
            "--launchctl", FAKE,
            "--label", LABEL,
            "--domain", DOMAIN,
            "--plist", plist or self.plist,
            "--health-cmd", health_cmd if health_cmd is not None
            else self.health_cmd(health_ok_at),
            "--teardown-timeout", str(teardown_timeout),
            "--teardown-interval", "0.03",
            "--bootstrap-timeout", str(bootstrap_timeout),
            "--bootstrap-interval", "0.03",
            "--presence-timeout", str(presence_timeout),
            "--presence-interval", "0.03",
            "--health-timeout", str(health_timeout),
            "--health-interval", "0.03",
            "--health-command-timeout", "0.5",
            "--cmd-timeout", "3",
        ]
        if extra:
            args.extend(extra)
        env = os.environ.copy()
        env["FAKE_LAUNCHCTL_STATE"] = self.tmp
        started = time.monotonic()
        proc = subprocess.run(
            args, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            universal_newlines=True, env=env, timeout=15,
        )
        elapsed = time.monotonic() - started
        payload = json.loads(proc.stdout.strip().splitlines()[-1])
        return proc, payload, elapsed

    # -- success paths ---------------------------------------------------

    def test_happy_path_when_job_absent(self):
        proc, payload, _ = self.rollout({"initially_loaded": False})
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertTrue(payload["ok"])
        self.assertEqual(payload["bootstrap_attempts"], 1)
        self.assertEqual(payload["pid"], 4242)
        self.assertEqual(payload["health_attempts"], 1)
        self.assertEqual(self.verbs(), ["bootout", "print", "bootstrap", "print"])

    def test_waits_out_a_slow_teardown_before_bootstrap(self):
        proc, payload, _ = self.rollout(
            {"initially_loaded": True, "teardown_polls": 4},
            teardown_timeout=3.0,
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        calls = self.calls()
        verbs = [call["argv"][0] for call in calls]
        first_gone = next(
            index for index, call in enumerate(calls)
            if call["argv"][0] == "print" and call["rc"] == 113
        )
        bootstrap = verbs.index("bootstrap")
        self.assertGreater(bootstrap, first_gone,
                           "bootstrap ran while the old job was still loaded")
        self.assertGreaterEqual(payload["teardown_ms"], 90,
                                "helper did not actually wait for teardown polls")
        self.assertEqual(payload["bootstrap_attempts"], 1)

    def test_retries_transient_bootstrap_errors_5_then_37(self):
        proc, payload, _ = self.rollout({
            "initially_loaded": False,
            "teardown_polls": 2,
            "bootstrap_results": [
                {"rc": 37, "msg": "Bootstrap failed: 37: Operation already in progress"},
                {"rc": 5, "msg": "Bootstrap failed: 5: Input/output error"},
                {"rc": 0, "msg": ""},
            ],
        }, bootstrap_timeout=3.0)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertEqual(payload["bootstrap_attempts"], 3)
        self.assertEqual(self.verbs().count("bootstrap"), 3)

    def test_transient_retry_rechecks_prior_job_removal(self):
        # First bootstrap fails with 37 and the fake reports the old job as
        # still loaded; the helper must poll teardown again before retrying.
        proc, payload, _ = self.rollout({
            "initially_loaded": False,
            "teardown_polls": 3,
            "bootstrap_results": [
                {"rc": 37, "msg": "Bootstrap failed: 37: Operation already in progress"},
                {"rc": 0, "msg": ""},
            ],
        }, bootstrap_timeout=3.0)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertEqual(payload["bootstrap_attempts"], 2)
        calls = self.calls()
        bootstrap_indexes = [i for i, c in enumerate(calls) if c["argv"][0] == "bootstrap"]
        gone_indexes = [i for i, c in enumerate(calls)
                        if c["argv"][0] == "print" and c["rc"] == 113]
        self.assertTrue(any(gone_indexes[0] < bootstrap_indexes[0] < g for g in gone_indexes[1:]),
                        "retry did not wait for the prior job to disappear")

    def test_health_retries_then_succeeds(self):
        proc, payload, _ = self.rollout(
            {"initially_loaded": False}, health_ok_at=3, health_timeout=3.0,
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertEqual(payload["health_attempts"], 3)
        self.assertEqual(self.health_attempts(), 3)

    def test_allow_not_running_accepts_loaded_job(self):
        proc, payload, _ = self.rollout(
            {"initially_loaded": False, "never_running": True},
            extra=["--allow-not-running"], presence_timeout=0.2,
        )
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIsNone(payload["pid"])

    # -- failure paths ---------------------------------------------------

    def test_permanent_bootstrap_error_is_not_retried(self):
        proc, payload, _ = self.rollout({
            "initially_loaded": False,
            "bootstrap_always_fail": {
                "rc": 2, "msg": "Bootstrap failed: 2: No such file or directory",
            },
        })
        self.assertEqual(proc.returncode, 3, proc.stderr)
        self.assertEqual(payload["bootstrap_attempts"], 1)
        self.assertEqual(self.verbs().count("bootstrap"), 1)
        self.assertEqual(self.health_attempts(), 0)

    def test_transient_bootstrap_budget_is_bounded(self):
        proc, payload, elapsed = self.rollout({
            "initially_loaded": False,
            "teardown_polls": 0,
            "bootstrap_always_fail": {
                "rc": 37, "msg": "Bootstrap failed: 37: Operation already in progress",
            },
        }, bootstrap_timeout=0.3)
        self.assertEqual(proc.returncode, 3, proc.stderr)
        self.assertGreater(payload["bootstrap_attempts"], 1)
        self.assertLess(elapsed, 5.0)
        self.assertEqual(self.health_attempts(), 0)

    def test_presence_timeout_fails_before_health(self):
        proc, payload, _ = self.rollout(
            {"initially_loaded": False, "never_running": True},
            presence_timeout=0.2,
        )
        self.assertEqual(proc.returncode, 4, proc.stderr)
        self.assertEqual(self.health_attempts(), 0)

    def test_health_timeout_is_bounded(self):
        proc, payload, elapsed = self.rollout(
            {"initially_loaded": False}, health_ok_at=999, health_timeout=0.3,
        )
        self.assertEqual(proc.returncode, 5, proc.stderr)
        self.assertGreaterEqual(payload["health_attempts"], 2)
        # A final attempt killed at the deadline may increment the helper's
        # count without reaching the counter write; the counter can only lag.
        self.assertLessEqual(self.health_attempts(), payload["health_attempts"])
        self.assertLess(elapsed, 5.0)

    def test_teardown_timeout_starts_nothing(self):
        proc, payload, elapsed = self.rollout(
            {"initially_loaded": True, "teardown_polls": 100000},
            teardown_timeout=0.25,
        )
        self.assertEqual(proc.returncode, 2, proc.stderr)
        self.assertNotIn("bootstrap", self.verbs())
        self.assertEqual(self.health_attempts(), 0)
        self.assertLess(elapsed, 5.0)

    def test_missing_plist_is_rejected_before_launchctl(self):
        proc, payload, _ = self.rollout(
            {"initially_loaded": False},
            plist=os.path.join(self.tmp, "does-not-exist.plist"),
        )
        self.assertEqual(proc.returncode, 6, proc.stderr)
        self.assertEqual(self.calls(), [])
        self.assertEqual(self.health_attempts(), 0)

    def test_indeterminate_print_never_bootstraps(self):
        # A print error that does not prove absence must fail closed.
        proc, payload, _ = self.rollout({
            "initially_loaded": True,
            "print_fail": {"rc": 1, "msg": "launchctl: Operation not permitted"},
        }, teardown_timeout=1.5)
        self.assertEqual(proc.returncode, 2, proc.stderr)
        self.assertNotIn("bootstrap", self.verbs())
        self.assertEqual(payload["teardown_state"], "unknown")
        self.assertEqual(payload["bootout_rc"], 0)
        self.assertIn("Operation not permitted", payload["last_probe_error"])
        self.assertIn("could not confirm", payload["reason"])
        self.assertEqual(self.health_attempts(), 0)

    def test_indeterminate_teardown_blocks_bootstrap_retry(self):
        proc, payload, _ = self.rollout({
            "initially_loaded": False,
            "bootstrap_results": [
                {"rc": 37, "msg": "Bootstrap failed: 37: Operation already in progress"},
                {"rc": 0, "msg": ""},
            ],
            "print_fail_after_bootstraps": 1,
            "print_fail": {"rc": 1, "msg": "launchctl: Operation not permitted"},
        }, teardown_timeout=1.0, bootstrap_timeout=3.0)
        self.assertEqual(proc.returncode, 3, proc.stderr)
        self.assertEqual(self.verbs().count("bootstrap"), 1)
        self.assertEqual(payload["retry_teardown_state"], "unknown")
        self.assertIn("could not confirm prior job removal", payload["reason"])
        self.assertEqual(self.health_attempts(), 0)

    def test_bootout_error_is_retained_and_fails_closed(self):
        proc, payload, _ = self.rollout({
            "initially_loaded": True,
            "bootout_fail": {
                "rc": 1, "msg": "Boot-out failed: 1: Operation not permitted",
            },
        }, teardown_timeout=1.5)
        self.assertEqual(proc.returncode, 2, proc.stderr)
        self.assertNotIn("bootstrap", self.verbs())
        self.assertEqual(payload["bootout_rc"], 1)
        self.assertIn("Operation not permitted", payload["bootout_error"])
        self.assertEqual(payload["teardown_state"], "present")
        self.assertIn("job still loaded", payload["reason"])

    def test_textual_absence_with_unusual_rc_is_accepted(self):
        proc, payload, _ = self.rollout({
            "initially_loaded": False,
            "print_absent": {
                "rc": 3,
                "msg": 'Could not find service "%s" in domain for port' % TARGET,
            },
        })
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertEqual(payload["teardown_state"], "gone")

    def test_usage_errors_exit_64(self):
        proc = subprocess.run(
            [sys.executable, HELPER, "--plist", self.plist],
            stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            universal_newlines=True, timeout=5,
        )
        self.assertEqual(proc.returncode, 64, proc.stderr)
        self.assertIn("usage:", proc.stderr)

    def test_delayed_print_cannot_overrun_teardown_deadline(self):
        proc, payload, _ = self.rollout({
            "initially_loaded": True,
            "teardown_polls": 100000,
            "print_delay": 2.0,
        }, teardown_timeout=0.3, extra=["--cmd-timeout", "5"])
        self.assertEqual(proc.returncode, 2, proc.stderr)
        self.assertNotIn("bootstrap", self.verbs())
        self.assertLess(payload["teardown_ms"], 1200,
                        "teardown phase overran its deadline")

    def test_delayed_bootstrap_cannot_overrun_budget(self):
        proc, payload, _ = self.rollout({
            "initially_loaded": False,
            "bootstrap_delay": 2.0,
        }, bootstrap_timeout=0.3, extra=["--cmd-timeout", "5"])
        self.assertEqual(proc.returncode, 3, proc.stderr)
        self.assertEqual(self.health_attempts(), 0)
        self.assertLess(payload["bootstrap_ms"], 1200,
                        "bootstrap phase overran its deadline")

    def test_slow_health_command_is_capped(self):
        proc, payload, _ = self.rollout(
            {"initially_loaded": False},
            teardown_timeout=2.0, bootstrap_timeout=2.0,
            presence_timeout=1.0, health_timeout=0.3,
            health_cmd="sleep 5",
            extra=["--health-command-timeout", "10"],
        )
        self.assertEqual(proc.returncode, 5, proc.stderr)
        self.assertGreaterEqual(payload["health_attempts"], 1)
        self.assertLess(payload["health_ms"], 1200,
                        "health phase overran its deadline")

    # -- safety guards ---------------------------------------------------

    def test_source_has_no_broad_kill_or_network_or_config_access(self):
        with open(HELPER) as handle:
            source = handle.read()
        forbidden = [
            "pkill", "killall", "os.kill", "subprocess.call(\"kill",
            "urllib", "socket", "http://", "https://",
            "config.json", "Application Support",
        ]
        for token in forbidden:
            self.assertNotIn(token, source, "helper must not contain %r" % token)

    def test_all_launchctl_calls_are_scoped_verbs(self):
        proc, _, _ = self.rollout({"initially_loaded": False})
        self.assertEqual(proc.returncode, 0, proc.stderr)
        for call in self.calls():
            verb = call["argv"][0]
            self.assertIn(verb, ("bootout", "bootstrap", "print"))
            if verb == "bootstrap":
                self.assertEqual(call["argv"][1], DOMAIN)
                self.assertEqual(call["argv"][2], self.plist)
            else:
                self.assertEqual(call["argv"][1], TARGET)


if __name__ == "__main__":
    unittest.main(verbosity=2)
