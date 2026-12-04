#!/usr/bin/python3
"""State-machine fake for `launchctl`, used only by launchd_rollout_test.py.

It performs no real launchd operation. Behavior is read from plan.json and
state.json inside $FAKE_LAUNCHCTL_STATE; every invocation is appended to
calls.jsonl in the same directory.

plan.json fields (all optional):
  target            "gui/501/ai.example.job" (required)
  domain            "gui/501" (required)
  initially_loaded  false
  teardown_polls    number of `print` calls after `bootout` that still report
                    the job loaded before it disappears (default 0)
  bootstrap_results list of {"rc": int, "msg": str}, consumed one per attempt;
                    after the list is exhausted bootstrap succeeds
  bootstrap_always_fail {"rc": int, "msg": str}
  never_running     true -> loaded, but `print` shows state = spawn scheduled
  pid               pid reported while running (default 4242)
  pid_after_bootstrap  pid reported once a bootstrap has succeeded (default: pid)
  print_fail        {"rc","msg"} -> every `print` returns this error
  print_fail_after_bootstraps  apply print_fail only after N bootstrap attempts
  print_absent      {"rc","msg"} -> absence response instead of the default 113
  print_delay       seconds to sleep before answering `print`
  bootout_fail      {"rc","msg"} -> `bootout` fails and leaves state untouched
  bootstrap_delay   seconds to sleep before applying `bootstrap` state
  signal_install_prints  list of 1-based `print` call numbers at which to send
                    a signal to the enclosing mac_install_transaction.py
                    process (found by walking the process tree)
  signal_number     signal to send (default SIGTERM)
  signal_delay      seconds to sleep after sending, so the parent observes it
"""

import json
import os
import signal
import subprocess
import sys
import time


def _state_dir():
    directory = os.environ.get("FAKE_LAUNCHCTL_STATE")
    if not directory:
        sys.stderr.write("fake_launchctl: FAKE_LAUNCHCTL_STATE is not set\n")
        sys.exit(64)
    return directory


def _load_json(path, default):
    try:
        with open(path, "r") as handle:
            return json.load(handle)
    except (OSError, ValueError):
        return default


def _save(path, value):
    # Atomic replace: the installer may kill this fake immediately after a
    # signal, and a truncated state.json would reset the print counter.
    temp = "%s.tmp-%d" % (path, os.getpid())
    with open(temp, "w") as handle:
        json.dump(value, handle)
        handle.flush()
        os.fsync(handle.fileno())
    os.replace(temp, path)


def _find_install_pid():
    """Walk up from this fake to the mac_install_transaction.py install process."""
    pid = os.getppid()
    for _ in range(4):
        try:
            command = subprocess.check_output(
                ["/bin/ps", "-o", "command=", "-p", str(pid)],
                universal_newlines=True, timeout=5,
            ).strip()
        except (OSError, subprocess.CalledProcessError, subprocess.TimeoutExpired):
            return None
        if "mac_install_transaction.py" in command and " install" in command:
            return pid
        try:
            parent_text = subprocess.check_output(
                ["/bin/ps", "-o", "ppid=", "-p", str(pid)],
                universal_newlines=True, timeout=5,
            ).strip()
            parent = int(parent_text or 0)
        except (OSError, ValueError, subprocess.CalledProcessError,
                subprocess.TimeoutExpired):
            return None
        if parent <= 1:
            return None
        pid = parent
    return None


def _maybe_signal(plan, state, state_path):
    state["print_count"] = int(state.get("print_count", 0)) + 1
    # Persist before signalling: the parent may kill this fake as soon as the
    # signal is handled, and a lost counter would suppress the next signal.
    _save(state_path, state)
    targets = [int(value) for value in (plan.get("signal_install_prints") or [])]
    state["signal_decision"] = {
        "print": state["print_count"],
        "targeted": state["print_count"] in targets,
        "pid": None,
    }
    if state["print_count"] not in targets:
        return
    pid = _find_install_pid()
    state["signal_decision"]["pid"] = pid
    if not pid:
        return
    try:
        os.kill(pid, int(plan.get("signal_number", signal.SIGTERM)))
    except OSError:
        return
    delay = float(plan.get("signal_delay", 0) or 0)
    if delay > 0:
        time.sleep(delay)


def main():
    state_dir = _state_dir()
    plan = _load_json(os.path.join(state_dir, "plan.json"), {})
    state_path = os.path.join(state_dir, "state.json")
    state = _load_json(state_path, None)
    if state is None:
        state = {
            "loaded": bool(plan.get("initially_loaded", False)),
            "bootout_seen": False,
            "prints_after_bootout": 0,
            "bootstrap_attempts": 0,
            "bootstrapped": False,
            "print_count": 0,
        }

    argv = sys.argv[1:]
    verb = argv[0] if argv else ""
    if verb == "warmup":
        # Test-only: pay interpreter start-up before a phase budget begins.
        return 0
    rc = 0
    out = ""
    err = ""
    target = plan.get("target", "")
    domain = plan.get("domain", "")

    if verb == "bootout" and len(argv) == 2 and argv[1] == target:
        failure = plan.get("bootout_fail")
        if failure:
            rc = int(failure.get("rc", 1))
            err = failure.get("msg", "") + "\n"
        else:
            state["bootout_seen"] = True
            state["prints_after_bootout"] = 0
            if not state["loaded"]:
                rc = 3
                err = 'Boot-out failed: 3: No such process\nCould not find service "%s"\n' % target
            elif int(plan.get("teardown_polls", 0)) == 0:
                state["loaded"] = False

    elif verb == "bootstrap" and len(argv) == 3 and argv[1] == domain:
        delay = float(plan.get("bootstrap_delay", 0) or 0)
        if delay > 0:
            time.sleep(delay)
        state["bootstrap_attempts"] += 1
        attempt = state["bootstrap_attempts"]
        always = plan.get("bootstrap_always_fail")
        results = plan.get("bootstrap_results") or []
        failure = None
        if always:
            failure = always
        elif attempt <= len(results):
            failure = results[attempt - 1]
        if failure and int(failure.get("rc", 0)) != 0:
            rc = int(failure["rc"])
            err = failure.get("msg", "") + "\n"
            # A failed bootstrap in this helper's retry set means the previous
            # job may still be loaded/being removed. Model that so the helper's
            # "wait for teardown before retrying" path is exercised.
            if rc in (5, 17, 37):
                state["loaded"] = True
                state["bootout_seen"] = True
                state["prints_after_bootout"] = 0
        else:
            state["loaded"] = True
            state["bootstrapped"] = True
            state["bootout_seen"] = False
            state["prints_after_bootout"] = 0

    elif verb == "print" and len(argv) == 2 and argv[1] == target:
        delay = float(plan.get("print_delay", 0) or 0)
        if delay > 0:
            time.sleep(delay)
        _maybe_signal(plan, state, state_path)
        failure = plan.get("print_fail")
        after = plan.get("print_fail_after_bootstraps")
        if failure is not None and (
            after is None or state["bootstrap_attempts"] >= int(after)
        ):
            rc = int(failure.get("rc", 1))
            err = failure.get("msg", "") + "\n"
        elif not state["loaded"]:
            rc, err = _absent(plan, target)
        elif state["bootout_seen"]:
            remaining = int(plan.get("teardown_polls", 0))
            if state["prints_after_bootout"] < remaining:
                state["prints_after_bootout"] += 1
                out = _running_output(plan, state)
            else:
                state["loaded"] = False
                rc, err = _absent(plan, target)
        else:
            out = _running_output(plan, state)
    else:
        rc = 64
        err = "fake_launchctl: unsupported invocation: %r\n" % (argv,)

    with open(os.path.join(state_dir, "calls.jsonl"), "a") as handle:
        handle.write(json.dumps({
            "ts": time.time(), "argv": argv, "rc": rc,
            "print_count": state.get("print_count"),
            "signal_decision": state.get("signal_decision"),
        }) + "\n")
    _save(state_path, state)

    sys.stdout.write(out)
    sys.stderr.write(err)
    return rc


def _absent(plan, target):
    spec = plan.get("print_absent") or {}
    rc = int(spec.get("rc", 113))
    err = spec.get("msg")
    if err is None:
        err = 'Could not find service "%s" in domain for port\n' % target
    return rc, err


def _running_output(plan, state):
    if state.get("bootstrapped") and "pid_after_bootstrap" in plan:
        pid = int(plan["pid_after_bootstrap"])
    else:
        pid = int(plan.get("pid", 4242))
    if plan.get("never_running"):
        state_line = "state = spawn scheduled"
        pid_line = ""
    else:
        state_line = "state = running"
        pid_line = "\tpid = %d\n" % pid
    return (
        "%s = {\n"
        "\tactive count = 1\n"
        "\tpath = /tmp/fake.plist\n"
        "\ttype = LaunchAgent\n"
        "\t%s\n"
        "%s"
        "}\n"
    ) % (plan.get("target", ""), state_line, pid_line)


if __name__ == "__main__":
    sys.exit(main())
