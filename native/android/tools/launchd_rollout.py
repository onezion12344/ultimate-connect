#!/usr/bin/env python3
"""Bounded, retrying rollout of one launchd agent, gated on a real health check.

Why this exists
---------------
`launchctl bootout` returns before the old service is actually removed. Calling
`launchctl bootstrap` immediately afterwards can fail with a transient
`5: Input/output error` or `37: Operation already in progress`, and the caller
then believes the rollout failed although no new instance ever spawned. This
helper closes that gap:

  1. bootout the exact label, then poll `launchctl print` until absence is
     *confirmed* (rc 113 or an explicit "could not find service"/"no such
     process"); timeouts and other errors are indeterminate and fail closed
     before any bootstrap;
  2. bootstrap, retrying only transient removal/I/O errors (5, 17, 37 and their
     messages) with a re-check that the old job is gone between attempts;
  3. validate that the job is loaded and, by default, actually running;
  4. run the caller-supplied health command until it succeeds, bounded.

Safety
------
* Operates on one explicit service label only. No process-name scans, no
  signal sending, no UI, no config reads, no network calls of its own.
* `launchctl` is invoked as an argv list (no shell string) and every call has
  a timeout.
* The only external command besides launchctl is the caller's --health-cmd.
* Tests always pass `--launchctl` pointing at a fake; this tool never widens
  its own privileges.

Caller contract
---------------
Run this after staging the new app + plist. Exit 0 means: the job is loaded,
running, and the health callback passed -> keep the new version. Any non-zero
exit means the caller must restore the previous app + plist and run this helper
again against the restored plist (this helper performs no rollback itself).

Exit codes
----------
  0   success (loaded + running + health passed)
  2   teardown timeout: old job still loaded, nothing new started
  3   bootstrap failed (permanent error, or transient retries exhausted)
  4   job loaded but presence/running validation failed
  5   job loaded and running but health callback never passed
  6   environment error (missing launchctl, missing plist, bad arguments)
  64  usage error (argparse)
"""

from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
import time

EXIT_OK = 0
EXIT_TEARDOWN = 2
EXIT_BOOTSTRAP = 3
EXIT_PRESENCE = 4
EXIT_HEALTH = 5
EXIT_ENV = 6
EXIT_USAGE = 64

TRANSIENT_RCS = frozenset({5, 17, 37})
TRANSIENT_TEXT = (
    "operation already in progress",
    "input/output error",
    "being removed",
    "service is being removed",
    "already loaded",
    "file exists",
)
# Only these prove that a service is absent. Any other non-zero `print`
# result (timeout, authorization, bad request, ...) is indeterminate and must
# not be treated as teardown.
ABSENT_RCS = frozenset({113})
ABSENT_TEXT = (
    "could not find service",
    "no such process",
    "service not found",
)

PID_RE = re.compile(r"^\s*pid\s*=\s*(\d+)\s*$", re.MULTILINE)
STATE_RE = re.compile(r"^\s*state\s*=\s*(\S.*?)\s*$", re.MULTILINE)
LABEL_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]*$")


class EnvError(Exception):
    """A precondition that makes any launchd operation unsafe or pointless."""


class Result(object):
    def __init__(self, rc, out, err, timed_out=False):
        self.rc = rc
        self.out = out
        self.err = err
        self.timed_out = timed_out

    @property
    def ok(self):
        return not self.timed_out and self.rc == 0

    def text(self):
        return (self.out or "") + (self.err or "")


def _decode(value):
    if value is None:
        return ""
    if isinstance(value, bytes):
        return value.decode("utf-8", "replace")
    return value


def run(argv, timeout):
    """Run argv (no shell) with a hard timeout. Raises EnvError on OSError."""
    try:
        proc = subprocess.run(
            argv,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            timeout=timeout,
            universal_newlines=True,
        )
        return Result(proc.returncode, proc.stdout, proc.stderr)
    except subprocess.TimeoutExpired as exc:
        return Result(None, _decode(exc.stdout), _decode(exc.stderr), timed_out=True)
    except OSError as exc:
        raise EnvError("cannot execute %s: %s" % (argv[0], exc))


def run_shell(command, timeout):
    """Run the caller's health command through /bin/sh -c."""
    return run(["/bin/sh", "-c", command], timeout)


def is_transient(result):
    if result.timed_out:
        # A hung bootstrap may still have been accepted; the caller checks
        # presence before deciding, so treat the timeout as retryable.
        return True
    if result.rc in TRANSIENT_RCS:
        return True
    text = result.text().lower()
    return any(marker in text for marker in TRANSIENT_TEXT)


def is_confirmed_absent(result):
    """True only when launchctl proves the service is not loaded.

    A timeout or an unrelated error (permission, bad request, launchd wedged)
    is NOT absence; treating it as such would let the caller bootstrap over an
    unknown state.
    """
    if result is None or result.timed_out or result.rc == 0:
        return False
    if result.rc in ABSENT_RCS:
        return True
    text = result.text().lower()
    return any(marker in text for marker in ABSENT_TEXT)


def summarize(result, limit=300):
    """One-line, bounded evidence string from a launchctl result."""
    if result is None:
        return ""
    text = " ".join((result.text() or "").split())
    if result.timed_out:
        text = ("timed out; " + text).strip()
    return text[:limit]


def parse_presence(print_output):
    pid_match = PID_RE.search(print_output or "")
    state_match = STATE_RE.search(print_output or "")
    pid = int(pid_match.group(1)) if pid_match else None
    state = state_match.group(1).strip() if state_match else ""
    return pid, state


class Launcher(object):
    def __init__(self, path, domain, label, cmd_timeout, log):
        self.path = path
        self.domain = domain
        self.label = label
        self.target = "%s/%s" % (domain, label)
        self.cmd_timeout = cmd_timeout
        self.log = log

    def _run(self, argv, timeout=None):
        self.log("launchctl %s" % " ".join(argv))
        budget = self.cmd_timeout if timeout is None else min(timeout, self.cmd_timeout)
        if budget <= 0:
            # Never start a subprocess that would outlive the phase deadline.
            return Result(None, "", "deadline reached before launchctl %s" % argv[0],
                          timed_out=True)
        return run([self.path] + argv, budget)

    def bootout(self, timeout=None):
        return self._run(["bootout", self.target], timeout)

    def bootstrap(self, plist, timeout=None):
        return self._run(["bootstrap", self.domain, plist], timeout)

    def print_job(self, timeout=None):
        return self._run(["print", self.target], timeout)


def _sleep_until(interval, deadline):
    remaining = deadline - time.monotonic()
    if remaining > 0:
        time.sleep(min(interval, remaining))


def wait_for_teardown(launcher, deadline, interval, log):
    """Poll until absence is *confirmed*. Returns ('gone'|'present'|'unknown', last).

    Only a launchctl result that proves the service is gone counts. Timeouts,
    authorization errors, and other unknown failures stay indeterminate and
    the caller must fail closed rather than bootstrap over them.
    """
    last = None
    last_present = None
    last_error = None
    while True:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            if last_present is not None:
                return "present", last_present
            return "unknown", (last_error or last)
        last = launcher.print_job(remaining)
        if is_confirmed_absent(last):
            return "gone", last
        if last.ok:
            last_present = last
            log("job still loaded")
        else:
            if (last.text() or "").strip():
                last_error = last
            log("teardown probe indeterminate (rc=%s): %s"
                % (last.rc, summarize(last)))
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            if last_present is not None:
                return "present", last_present
            return "unknown", (last_error or last)
        time.sleep(min(interval, remaining))


def bootstrap_with_retry(launcher, plist, deadline, interval, teardown_timeout, log):
    """Bootstrap, retrying only transient errors.

    Returns (ok, attempts, last, teardown_state). If the prior job cannot be
    confirmed gone before a retry, this fails closed and never bootstraps over
    an indeterminate state.
    """
    attempts = 0
    last = None
    teardown_state = None
    while True:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            if last is None:
                last = Result(None, "", "bootstrap budget exhausted before first attempt",
                              timed_out=True)
            return False, attempts, last, teardown_state
        attempts += 1
        last = launcher.bootstrap(plist, remaining)
        if last.ok:
            return True, attempts, last, teardown_state

        if last.timed_out:
            # launchd may have accepted the job even though the CLI hung.
            left = deadline - time.monotonic()
            presence = launcher.print_job(left) if left > 0 else None
            if presence is not None and presence.ok:
                log("bootstrap timed out but the job is loaded; continuing")
                return True, attempts, last, teardown_state

        if not is_transient(last):
            log("bootstrap failed permanently (rc=%s): %s"
                % (last.rc, last.text().strip()))
            return False, attempts, last, teardown_state

        log("bootstrap transient failure (rc=%s): %s"
            % (last.rc, last.text().strip()))

        # The typical cause is the previous job still being removed. Give it
        # a bounded chance to disappear, and refuse to retry if that cannot
        # be confirmed.
        wait_deadline = min(deadline, time.monotonic() + max(teardown_timeout, 0.0))
        if wait_deadline > time.monotonic():
            teardown_state, _ = wait_for_teardown(launcher, wait_deadline, interval, log)
        else:
            teardown_state = "unknown"
        if teardown_state != "gone":
            log("cannot confirm prior job removal (state=%s); refusing to retry bootstrap"
                % teardown_state)
            return False, attempts, last, teardown_state

        if time.monotonic() >= deadline:
            return False, attempts, last, teardown_state
        _sleep_until(interval, deadline)


def wait_for_presence(launcher, deadline, interval, require_running, log):
    """Loaded is presence; running requires a pid or state=running."""
    last_state = ""
    while True:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            return False, None, last_state
        result = launcher.print_job(remaining)
        if not result.timed_out and result.rc == 0:
            pid, state = parse_presence(result.out)
            last_state = state
            running = pid is not None or state == "running"
            if running or not require_running:
                return True, pid, state
            log("job loaded but not running yet (state=%r)" % state)
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            return False, None, last_state
        time.sleep(min(interval, remaining))


def wait_for_health(command, deadline, interval, per_attempt_timeout, log):
    """Run the caller's health command until exit 0. Returns (passed, attempts)."""
    attempts = 0
    while True:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            return False, attempts
        timeout = min(per_attempt_timeout, remaining)
        if timeout <= 0:
            return False, attempts
        attempts += 1
        result = run_shell(command, timeout)
        if result.ok:
            return True, attempts
        log("health attempt %d failed (rc=%s%s)"
            % (attempts, result.rc, ", timed out" if result.timed_out else ""))
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            return False, attempts
        time.sleep(min(interval, remaining))


class RolloutArgumentParser(argparse.ArgumentParser):
    """Argparse's default usage exit is 2, which collides with EXIT_TEARDOWN."""

    def error(self, message):
        self.print_usage(sys.stderr)
        self.exit(EXIT_USAGE, "%s: error: %s\n" % (self.prog, message))


def build_parser():
    parser = RolloutArgumentParser(
        prog="launchd_rollout.py",
        description="Bounded, retrying launchd rollout with a health gate.",
        epilog=(
            "Exit 0 = loaded+running+healthy. Exit 2/3/4/5 identifies the failed "
            "phase; the caller must restore the previous app+plist and run this "
            "helper again. Exit 6 = environment/precondition error. "
            "This tool never kills process names, opens UI, reads app config, "
            "or makes network calls of its own."
        ),
    )
    parser.add_argument("--label", required=True, help="launchd service label")
    parser.add_argument("--plist", required=True, help="absolute path to the staged plist")
    parser.add_argument("--domain", default=None,
                        help="launchd domain (default: gui/<uid>)")
    parser.add_argument("--launchctl", default="/bin/launchctl",
                        help="launchctl binary (tests pass a fake)")
    parser.add_argument("--health-cmd", required=True,
                        help="shell command that exits 0 when the new app is healthy")
    parser.add_argument("--teardown-timeout", type=float, default=15.0,
                        help="max seconds to wait for the old job to disappear")
    parser.add_argument("--teardown-interval", type=float, default=0.1,
                        help="seconds between teardown polls")
    parser.add_argument("--bootstrap-timeout", type=float, default=20.0,
                        help="max seconds for the bootstrap retry budget")
    parser.add_argument("--bootstrap-interval", type=float, default=0.25,
                        help="seconds between bootstrap attempts")
    parser.add_argument("--presence-timeout", type=float, default=10.0,
                        help="max seconds to wait for the job to be running")
    parser.add_argument("--presence-interval", type=float, default=0.2,
                        help="seconds between presence polls")
    parser.add_argument("--health-timeout", type=float, default=30.0,
                        help="max seconds for the health callback")
    parser.add_argument("--health-interval", type=float, default=0.5,
                        help="seconds between health attempts")
    parser.add_argument("--health-command-timeout", type=float, default=10.0,
                        help="hard timeout for one health-callback attempt")
    parser.add_argument("--cmd-timeout", type=float, default=10.0,
                        help="hard timeout for one launchctl invocation")
    parser.add_argument("--allow-not-running", action="store_true",
                        help="accept a loaded job before it reports running")
    parser.add_argument("-v", "--verbose", action="store_true",
                        help="log each launchctl/health step to stderr")
    return parser


def main(argv=None):
    args = build_parser().parse_args(argv)
    started = time.monotonic()

    def log(message):
        if args.verbose:
            sys.stderr.write("rollout: %s\n" % message)

    def emit(payload, code):
        payload["elapsed_ms"] = int((time.monotonic() - started) * 1000)
        sys.stdout.write(json.dumps(payload, sort_keys=True) + "\n")
        return code

    label = args.label
    domain = args.domain or ("gui/%d" % os.getuid())
    plist = os.path.abspath(args.plist)
    metrics = {
        "ok": False,
        "label": label,
        "domain": domain,
        "plist": plist,
        "teardown_ms": None,
        "teardown_state": None,
        "bootout_rc": None,
        "bootout_error": "",
        "last_probe_rc": None,
        "last_probe_error": "",
        "bootstrap_attempts": 0,
        "bootstrap_ms": None,
        "retry_teardown_state": None,
        "presence_ms": None,
        "pid": None,
        "health_attempts": 0,
        "health_ms": None,
    }

    try:
        if not LABEL_RE.match(label):
            raise EnvError("invalid launchd label: %r" % label)
        if not os.path.isfile(plist):
            raise EnvError("staged plist does not exist: %s" % plist)
        if not os.path.isfile(args.launchctl):
            raise EnvError("launchctl binary does not exist: %s" % args.launchctl)
    except EnvError as exc:
        metrics["reason"] = str(exc)
        sys.stderr.write("rollout: %s\n" % exc)
        return emit(metrics, EXIT_ENV)

    launcher = Launcher(args.launchctl, domain, label, args.cmd_timeout, log)

    try:
        # Phase 1: bootout the exact label, then wait for *confirmed* teardown.
        phase_started = time.monotonic()
        teardown_deadline = phase_started + args.teardown_timeout
        bootout = launcher.bootout(args.teardown_timeout)
        metrics["bootout_rc"] = bootout.rc
        metrics["bootout_error"] = summarize(bootout)
        if not bootout.ok:
            log("bootout returned rc=%s (tolerated): %s"
                % (bootout.rc, bootout.text().strip()))
        status, last_probe = wait_for_teardown(
            launcher, teardown_deadline, args.teardown_interval, log,
        )
        metrics["teardown_ms"] = int((time.monotonic() - phase_started) * 1000)
        metrics["teardown_state"] = status
        if last_probe is not None:
            metrics["last_probe_rc"] = last_probe.rc
            if last_probe.timed_out or last_probe.rc != 0:
                metrics["last_probe_error"] = summarize(last_probe)
        if status != "gone":
            bootout_note = "bootout rc=%s" % bootout.rc
            if metrics["bootout_error"]:
                bootout_note += " (%s)" % metrics["bootout_error"]
            probe_note = ""
            if last_probe is not None:
                probe_note = ", last print rc=%s" % last_probe.rc
                if metrics["last_probe_error"]:
                    probe_note += " (%s)" % metrics["last_probe_error"]
            if status == "present":
                metrics["reason"] = (
                    "job still loaded after %.1fs teardown wait (%s%s)"
                    % (args.teardown_timeout, bootout_note, probe_note)
                )
            else:
                metrics["reason"] = (
                    "could not confirm service absence after %.1fs (%s%s)"
                    % (args.teardown_timeout, bootout_note, probe_note)
                )
            sys.stderr.write("rollout: %s\n" % metrics["reason"])
            return emit(metrics, EXIT_TEARDOWN)
        log("teardown confirmed in %d ms" % metrics["teardown_ms"])

        # Phase 2: bootstrap, retrying only transient removal errors.
        phase_started = time.monotonic()
        bootstrap_deadline = phase_started + args.bootstrap_timeout
        ok, attempts, last, retry_state = bootstrap_with_retry(
            launcher, plist, bootstrap_deadline,
            args.bootstrap_interval, args.teardown_timeout, log,
        )
        metrics["bootstrap_attempts"] = attempts
        metrics["bootstrap_ms"] = int((time.monotonic() - phase_started) * 1000)
        metrics["retry_teardown_state"] = retry_state
        if not ok:
            metrics["reason"] = "bootstrap failed after %d attempt(s): rc=%s %s" % (
                attempts, last.rc, last.text().strip(),
            )
            if retry_state is not None and retry_state != "gone":
                metrics["reason"] += (
                    "; could not confirm prior job removal (state=%s)" % retry_state
                )
            sys.stderr.write("rollout: %s\n" % metrics["reason"])
            return emit(metrics, EXIT_BOOTSTRAP)

        # Phase 3: validate that the job is loaded (and running by default).
        phase_started = time.monotonic()
        presence_deadline = phase_started + args.presence_timeout
        present, pid, state = wait_for_presence(
            launcher, presence_deadline, args.presence_interval,
            not args.allow_not_running, log,
        )
        metrics["presence_ms"] = int((time.monotonic() - phase_started) * 1000)
        metrics["pid"] = pid
        if not present:
            metrics["reason"] = (
                "job not %s within %.1fs (state=%r)"
                % ("running" if not args.allow_not_running else "loaded",
                   args.presence_timeout, state)
            )
            sys.stderr.write("rollout: %s\n" % metrics["reason"])
            return emit(metrics, EXIT_PRESENCE)

        # Phase 4: real health callback. Success is never claimed without it.
        phase_started = time.monotonic()
        health_deadline = phase_started + args.health_timeout
        health_ok, health_attempts = wait_for_health(
            args.health_cmd, health_deadline, args.health_interval,
            args.health_command_timeout, log,
        )
        metrics["health_ms"] = int((time.monotonic() - phase_started) * 1000)
        metrics["health_attempts"] = health_attempts
        if not health_ok:
            metrics["reason"] = (
                "health command never passed within %.1fs" % args.health_timeout
            )
            sys.stderr.write("rollout: %s\n" % metrics["reason"])
            return emit(metrics, EXIT_HEALTH)

        metrics["ok"] = True
        return emit(metrics, EXIT_OK)
    except EnvError as exc:
        metrics["reason"] = str(exc)
        sys.stderr.write("rollout: %s\n" % exc)
        return emit(metrics, EXIT_ENV)


if __name__ == "__main__":
    sys.exit(main())
