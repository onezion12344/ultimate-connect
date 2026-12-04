#!/usr/bin/env python3
"""Reversible, same-volume install transaction for the OneZion Connect menu bar app.

Two subcommands:

  install  Stage the built bundle beside its destination, validate signatures
           and plist->executable mapping, stop the exact launchd label, swap
           the bundle and plist, then hand the rollout to
           tools/launchd_rollout.py (bounded retry + running PID + health
           gate). On any failure after the swap it restores the previous app
           and plist, restarts the old agent if it was loaded, and verifies
           the old app's health again.

  health   Read config.json in-process, then make two authenticated loopback
           GET /v1/ping checks. Emits only "health: ok" / "health: failed".

Safety properties:
  * One explicit launchd label. No process-name scans, no broad process kills.
  * No legacy-job migration: this helper never touches any other label/plist.
  * The phoneclip token is read from disk inside the health subcommand and is
    never placed in argv, environments, logs, or stdout.
  * The staged bundle and the retained previous bundle live in the same parent
    directory as the destination, so every swap is an atomic rename.
  * Each bundle/plist mutation runs inside a tiny SIGINT/SIGTERM-deferral
    block and is followed immediately by its checkpoint. If a termination
    still lands between a syscall and its checkpoint, rollback reconciles the
    on-disk identity (device+inode) of the exact objects this transaction
    moved before deciding what to undo; it never trusts only the flag.
  * Fresh installs (no previous bundle/plist) roll back by removing only the
    artifacts this transaction created; unrelated state is never deleted.

Exit codes (install):
  0   installed, running, two authenticated loopback health checks passed
  2   precondition/validation error, or terminated before the mutation
      boundary; nothing mutated
  3   the exact label could not be stopped/confirmed absent before any swap;
      the original runtime state was verified or restored
  4   install failed or was interrupted at/after the mutation boundary,
      rollback succeeded
  5   install failed and rollback failed (old artifacts retained and reported)
  64  usage error

Termination
-----------
SIGINT/SIGTERM are handled from just before staging onward. The mutation
boundary is the first `launchctl bootout`, so any termination from that point
runs the same bounded rollback path; a second signal arriving during rollback
is recorded and ignored. Each rename/replace of the bundle and plist is
performed inside a short signal-deferral block and checkpointed immediately,
so a real signal cannot leave a mutated filesystem with a stale flag. If a
termination is still observed between a syscall and its checkpoint (for
example an injected exception), rollback reconciles the on-disk inode identity
of the moved objects before choosing the restore path. SIGKILL cannot be
caught: the verified plist backup and the retained previous bundle are
prepared and logged before the boundary so the on-disk state is recoverable by
their unique `.prev-<id>` / `.rollback-<id>` names, but no in-process undo is
promised.

Exit codes (health):
  0   two checks passed
  1   at least one check failed
  3   config missing/unreadable/invalid
"""

from __future__ import annotations

import argparse
import errno
import hashlib
import http.client
import json
import os
import plistlib
import re
import shlex
import shutil
import signal
import stat
import subprocess
import sys
import time
import uuid

EXIT_OK = 0
EXIT_PRECONDITION = 2
EXIT_STOP = 3
EXIT_ROLLED_BACK = 4
EXIT_ROLLBACK_FAILED = 5
EXIT_USAGE = 64

HEALTH_CHECKS = 2
LOOPBACK_HOSTS = ("127.0.0.1", "::1")

ABSENT_RCS = frozenset({113})
ABSENT_TEXT = (
    "could not find service",
    "no such process",
    "service not found",
)

PID_RE = re.compile(r"^\s*pid\s*=\s*(\d+)\s*$", re.MULTILINE)
STATE_RE = re.compile(r"^\s*state\s*=\s*(\S.*?)\s*$", re.MULTILINE)
LABEL_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]*$")
TRANSACTION_ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")

LOG_STDOUT = "/tmp/phoneclip-app.log"
LOG_STDERR = "/tmp/phoneclip-app.log"

SIGNAL_NAMES = {signal.SIGINT: "SIGINT", signal.SIGTERM: "SIGTERM"}


class TerminationRequested(Exception):
    def __init__(self, signum):
        self.signum = signum
        super(TerminationRequested, self).__init__(
            "terminated by %s" % SIGNAL_NAMES.get(signum, signum))


class Precondition(Exception):
    """Invalid state or input; nothing has been mutated."""


class EnvError(Exception):
    """A required binary or path is missing."""


def _decode(value):
    if value is None:
        return ""
    if isinstance(value, bytes):
        return value.decode("utf-8", "replace")
    return value


def run(argv, timeout):
    """Run argv (never a shell) with a hard timeout.

    Returns (rc, stdout, stderr, timed_out). rc is None on timeout/OSError.
    A termination arriving while the child runs kills the child before the
    exception propagates, so a rollback never races an orphaned launchctl.
    """
    try:
        proc = subprocess.Popen(
            argv,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            universal_newlines=True,
        )
    except OSError as exc:
        return None, "", str(exc), False
    try:
        out, err = proc.communicate(timeout=timeout)
        return proc.returncode, out or "", err or "", False
    except subprocess.TimeoutExpired:
        proc.kill()
        try:
            out, err = proc.communicate(timeout=5)
        except subprocess.TimeoutExpired:
            out, err = "", ""
        return None, out or "", err or "", True
    except BaseException:
        proc.kill()
        try:
            proc.communicate(timeout=5)
        except Exception:  # noqa: BLE001 - must re-raise the original signal
            pass
        raise


def summarize(rc, text, limit=240):
    text = " ".join((text or "").split())
    if rc is None:
        text = ("timed out; " + text).strip()
    else:
        text = ("rc=%s; " % rc + text).strip()
    return text[:limit]


def _write_all(fd, data, writer=None):
    """Write every byte, tolerating partial writes (and injectable tests)."""
    write = writer or os.write
    view = memoryview(data)
    while len(view):
        written = write(fd, view)
        if written is None or written <= 0:
            raise OSError(errno.ENOSPC, "short write")
        view = view[written:]


def prepare_plist_backup(plist, backup_path, writer=None):
    """Save the exact previous plist before any stop, verified by sha256.

    The backup is written to a private temp file, fsynced, re-read and
    compared, then renamed into its nonclobbering final path. A partial write
    (for example ENOSPC) removes the temp file and raises Precondition, so the
    transaction can refuse before touching launchd.
    """
    if os.path.lexists(backup_path):
        raise Precondition("plist backup path already exists")
    try:
        with open(plist, "rb") as handle:
            original = handle.read()
    except OSError as exc:
        raise Precondition("cannot read existing plist: %s" % exc)
    digest = hashlib.sha256(original).hexdigest()
    temp = backup_path + ".tmp-" + uuid.uuid4().hex[:12]
    if os.path.lexists(temp):
        raise Precondition("plist backup temp path already exists")
    fd = None
    try:
        fd = os.open(temp, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        _write_all(fd, original, writer=writer)
        os.fsync(fd)
        os.close(fd)
        fd = None
        os.chmod(temp, 0o644)
        with open(temp, "rb") as handle:
            copied = handle.read()
        if copied != original or hashlib.sha256(copied).hexdigest() != digest:
            raise Precondition("plist backup verification failed")
        if os.path.lexists(backup_path):
            raise Precondition("plist backup path appeared during preparation")
        os.rename(temp, backup_path)
        return digest
    except OSError as exc:
        raise Precondition("cannot write plist backup: %s" % exc)
    finally:
        if fd is not None:
            try:
                os.close(fd)
            except OSError:
                pass
        if os.path.lexists(temp):
            try:
                os.remove(temp)
            except OSError:
                pass


def restore_plist_from_backup(plist, backup_path, expected_digest):
    """Restore only an exact, verified backup. Never overwrites with garbage."""
    try:
        with open(backup_path, "rb") as handle:
            data = handle.read()
    except OSError:
        return False, "backup missing"
    if not expected_digest or hashlib.sha256(data).hexdigest() != expected_digest:
        return False, "backup digest mismatch"
    temp = plist + ".restore-" + uuid.uuid4().hex[:12]
    if os.path.lexists(temp):
        return False, "restore path already exists"
    fd = None
    try:
        fd = os.open(temp, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        _write_all(fd, data)
        os.fsync(fd)
        os.close(fd)
        fd = None
        with open(temp, "rb") as handle:
            copied = handle.read()
        if copied != data:
            return False, "restore verification failed"
        os.chmod(temp, 0o644)
        os.replace(temp, plist)
        return True, "restored"
    except OSError as exc:
        return False, "restore failed: %s" % exc
    finally:
        if fd is not None:
            try:
                os.close(fd)
            except OSError:
                pass
        if os.path.lexists(temp):
            try:
                os.remove(temp)
            except OSError:
                pass


def is_confirmed_absent(rc, text):
    if rc is None or rc == 0:
        return False
    if rc in ABSENT_RCS:
        return True
    lowered = (text or "").lower()
    return any(marker in lowered for marker in ABSENT_TEXT)


def parse_presence(output):
    pid_match = PID_RE.search(output or "")
    state_match = STATE_RE.search(output or "")
    pid = int(pid_match.group(1)) if pid_match else None
    state = state_match.group(1).strip() if state_match else ""
    return pid, state


def _new_path(parent, name, suffix):
    return os.path.join(parent, ".%s.%s-%s" % (name, suffix, uuid.uuid4().hex[:12]))


def _rename(src, dst):
    """One rename syscall, isolated so tests can inject immediately after it."""
    os.rename(src, dst)


def _replace(src, dst):
    """One replace syscall, isolated so tests can inject immediately after it."""
    os.replace(src, dst)


def path_identity(path):
    """(device, inode) of an existing path; identity survives a rename."""
    if not path:
        return None
    try:
        st = os.lstat(path)
    except OSError:
        return None
    return (st.st_dev, st.st_ino)


class defer_termination(object):
    """Hold SIGINT/SIGTERM across one mutation and its checkpoint.

    A signal delivered inside the block stays pending until the mask is
    restored -- after the matching state flag has been recorded -- so the
    rollback never sees a completed rename with a stale "not swapped" flag.
    A deterministic test can still raise TerminationRequested from a wrapped
    syscall to model the worst case; rollback then reconciles the filesystem
    instead of the flag.
    """

    def __enter__(self):
        self.previous = None
        if hasattr(signal, "pthread_sigmask"):
            self.previous = signal.pthread_sigmask(
                signal.SIG_BLOCK, {signal.SIGINT, signal.SIGTERM})
        return self

    def __exit__(self, _exc_type, _exc, _tb):
        if self.previous is not None:
            signal.pthread_sigmask(signal.SIG_SETMASK, self.previous)
        return False


def reconcile_swap_state(dest, prev, plist, had_old, old_identity,
                         staged_identity, plist_stage_identity, planned, log):
    """Learn what actually happened from the filesystem, not from the flags.

    The device+inode identity of the staged bundle and staged plist is captured
    before each rename/replace. If a termination lands between the syscall and
    its checkpoint, the in-memory flag still says "not swapped"; the inode now
    at the destination (or at the retained previous-bundle path) proves the
    mutation did happen. Flags are still honored because a completed syscall
    may have been moved externally afterwards; a flag without matching
    on-disk evidence is reported for the caller.
    """
    prev_identity = path_identity(prev) if had_old else None
    dest_identity = path_identity(dest)
    plist_identity = path_identity(plist)

    old_evidence = bool(had_old and old_identity is not None
                        and prev_identity == old_identity)
    new_evidence = bool(staged_identity is not None
                        and dest_identity == staged_identity)
    plist_evidence = bool(plist_stage_identity is not None
                          and plist_identity == plist_stage_identity)

    evidence = []
    if old_evidence:
        evidence.append("prev-identity")
    if new_evidence:
        evidence.append("dest-identity")
    if plist_evidence:
        evidence.append("plist-identity")

    state = {
        "old_moved": bool(planned.get("old_moved") or old_evidence),
        "new_in_place": bool(planned.get("new_in_place") or new_evidence),
        "plist_swapped": bool(planned.get("plist_swapped") or plist_evidence),
        "evidence": evidence,
        "flag_only": [
            name for name, found in (
                ("old_moved", old_evidence),
                ("new_in_place", new_evidence),
                ("plist_swapped", plist_evidence),
            )
            if planned.get(name) and not found
        ],
    }
    if evidence:
        flagged = [name for name, value in planned.items() if value]
        log("swap reconciliation: on-disk evidence=%s flags=%s"
            % (",".join(evidence), ",".join(sorted(flagged)) or "none"))
    return state


def _own(path, uid, gid, mode):
    st = os.lstat(path)
    if st.st_uid != uid or st.st_gid != gid:
        os.chown(path, uid, gid)
    os.chmod(path, mode)


def restrict_tree(root):
    """Current-user ownership, no group/other write, executables preserved."""
    uid, gid = os.getuid(), os.getgid()
    for dirpath, dirnames, filenames in os.walk(root):
        _own(dirpath, uid, gid, 0o755)
        for name in filenames:
            path = os.path.join(dirpath, name)
            st = os.lstat(path)
            if stat.S_ISLNK(st.st_mode):
                continue
            mode = 0o755 if (st.st_mode & 0o111) else 0o644
            _own(path, uid, gid, mode)


def bundle_executable_name(bundle):
    """Validate a bundle's Info.plist and return its CFBundleExecutable."""
    if not os.path.isdir(bundle):
        raise Precondition("bundle is not a directory: %s" % bundle)
    info_path = os.path.join(bundle, "Contents", "Info.plist")
    if not os.path.isfile(info_path):
        raise Precondition("bundle has no Contents/Info.plist: %s" % bundle)
    try:
        with open(info_path, "rb") as handle:
            info = plistlib.load(handle)
    except (OSError, plistlib.InvalidFileException) as exc:
        raise Precondition("unreadable bundle Info.plist: %s" % exc)
    name = info.get("CFBundleExecutable")
    if not isinstance(name, str) or not name or "/" in name or name in (".", ".."):
        raise Precondition("bundle Info.plist has no usable CFBundleExecutable")
    executable = os.path.join(bundle, "Contents", "MacOS", name)
    if not os.path.isfile(executable) or not os.access(executable, os.X_OK):
        raise Precondition("bundle executable missing or not executable: %s" % name)
    return name


def codesign_verify(codesign, bundle, timeout):
    rc, _out, err, timed = run(
        [codesign, "--verify", "--deep", "--strict", bundle], timeout,
    )
    return (not timed and rc == 0), summarize(rc, err)


def read_config(config):
    with open(config, "r") as handle:
        cfg = json.load(handle)
    token = cfg.get("token")
    port = cfg.get("port")
    if not isinstance(token, str) or not token:
        raise ValueError("missing token")
    if not isinstance(port, int) or not (1 <= port <= 65535):
        raise ValueError("missing port")
    return token, port


def probe_health(config, host, request_timeout):
    """Two authenticated loopback GET /v1/ping checks. Never prints secrets."""
    try:
        token, port = read_config(config)
    except (OSError, ValueError):
        return False, "config"
    try:
        for _ in range(HEALTH_CHECKS):
            conn = http.client.HTTPConnection(host, port, timeout=request_timeout)
            try:
                conn.request("GET", "/v1/ping",
                             headers={"x-phoneclip-token": token})
                response = conn.getresponse()
                body = response.read()
            finally:
                conn.close()
            if response.status != 200:
                return False, "status"
            try:
                payload = json.loads(body.decode("utf-8", "replace"))
            except ValueError:
                return False, "body"
            if not isinstance(payload, dict) or payload.get("ok") is not True:
                return False, "body"
    except (OSError, http.client.HTTPException):
        return False, "connect"
    return True, "ok"


def launchctl_print(launchctl, target, timeout):
    return run([launchctl, "print", target], timeout)


def capture_prior_state(launchctl, target, timeout):
    """Return {'loaded','running','pid'} or None when the probe is indeterminate."""
    rc, out, err, timed = launchctl_print(launchctl, target, timeout)
    if timed:
        return None
    if rc == 0:
        pid, state = parse_presence(out)
        return {"loaded": True, "running": pid is not None or state == "running",
                "pid": pid, "state": state}
    if is_confirmed_absent(rc, err or out):
        return {"loaded": False, "running": False, "pid": None, "state": ""}
    return None


def stop_and_confirm(launchctl, target, timeout, interval, cmd_timeout, log):
    """bootout the exact target, then poll `print` until absence is proven."""
    deadline = time.monotonic() + timeout
    rc, _out, err, _timed = run([launchctl, "bootout", target], cmd_timeout)
    log("bootout %s rc=%s" % (target, rc))
    last = summarize(rc, err)
    while True:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            return False, last
        remaining = min(remaining, cmd_timeout)
        rc, out, err, timed = launchctl_print(launchctl, target, remaining)
        text = err or out
        if not timed and is_confirmed_absent(rc, text):
            return True, "absent"
        last = summarize(rc, text)
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            return False, last
        time.sleep(min(interval, remaining))


def write_plist(path, label, program):
    payload = {
        "Label": label,
        "ProgramArguments": [program],
        "RunAtLoad": True,
        "KeepAlive": True,
        "LimitLoadToSessionType": "Aqua",
        "StandardOutPath": LOG_STDOUT,
        "StandardErrorPath": LOG_STDERR,
    }
    with open(path, "xb") as handle:
        plistlib.dump(payload, handle)
    os.chmod(path, 0o644)
    with open(path, "rb") as handle:
        loaded = plistlib.load(handle)
    if loaded.get("Label") != label:
        raise Precondition("staged plist label mismatch")
    args = loaded.get("ProgramArguments")
    if not isinstance(args, list) or args != [program]:
        raise Precondition("staged plist does not map to the bundle executable")
    return payload


def validate_existing_plist(plist, dest, label, adopt):
    """Refuse to replace a plist that is not recognisably ours."""
    if not os.path.lexists(plist):
        return False
    if os.path.islink(plist) or not os.path.isfile(plist):
        raise Precondition("existing launch agent plist is not a regular file")
    try:
        with open(plist, "rb") as handle:
            payload = plistlib.load(handle)
    except (OSError, plistlib.InvalidFileException) as exc:
        raise Precondition("existing launch agent plist is unreadable: %s" % exc)
    if payload.get("Label") != label:
        raise Precondition("existing launch agent plist has a different label")
    args = payload.get("ProgramArguments")
    if not isinstance(args, list) or not args or not isinstance(args[0], str):
        raise Precondition("existing launch agent plist has no executable")
    expected = None
    if os.path.lexists(dest):
        old_exe = bundle_executable_name(dest)
        expected = os.path.join(dest, "Contents", "MacOS", old_exe)
    if expected is None:
        prefix = dest + "/Contents/MacOS/"
        known = args[0].startswith(prefix)
    else:
        known = args[0] == expected
    if not known and not adopt:
        raise Precondition(
            "existing launch agent plist points outside %s; "
            "pass --adopt-plist only after inspecting it" % dest)
    return True


def python_executable():
    candidate = sys.executable or shutil.which("python3") or "/usr/bin/python3"
    if not os.path.isabs(candidate):
        candidate = shutil.which(candidate) or candidate
    return candidate


def health_command(config, request_timeout):
    return "%s %s health --config %s --request-timeout %s" % (
        shlex.quote(python_executable()),
        shlex.quote(os.path.abspath(__file__)),
        shlex.quote(config),
        shlex.quote(str(request_timeout)),
    )


def run_rollout(rollout_helper, launchctl, domain, label, plist, health_cmd,
                timeouts, allow_not_running, log):
    """Invoke the reviewed rollout helper. Returns (ok, payload, stderr)."""
    argv = [
        python_executable(), rollout_helper,
        "--launchctl", launchctl,
        "--label", label,
        "--domain", domain,
        "--plist", plist,
        "--health-cmd", health_cmd,
        "--teardown-timeout", str(timeouts["teardown"]),
        "--bootstrap-timeout", str(timeouts["bootstrap"]),
        "--presence-timeout", str(timeouts["presence"]),
        "--health-timeout", str(timeouts["health"]),
        "--cmd-timeout", str(timeouts["cmd"]),
        "--teardown-interval", str(timeouts["interval"]),
        "--bootstrap-interval", str(timeouts["interval"]),
        "--presence-interval", str(timeouts["interval"]),
        "--health-interval", str(timeouts["interval"]),
        "--health-command-timeout", str(timeouts["health_attempt"]),
        "-v",
    ]
    if allow_not_running:
        argv.append("--allow-not-running")
    budget = (timeouts["teardown"] + timeouts["bootstrap"] + timeouts["presence"]
              + timeouts["health"] + 60.0)
    rc, out, err, timed = run(argv, budget)
    payload = None
    for line in reversed((out or "").splitlines()):
        line = line.strip()
        if not line:
            continue
        try:
            payload = json.loads(line)
        except ValueError:
            continue
        break
    ok = (not timed and rc == 0 and isinstance(payload, dict)
          and payload.get("ok") is True)
    if not ok:
        reason = summarize(rc, err or out)
        log("rollout failed: %s" % reason)
    return ok, payload, err


def cleanup_paths(paths, log):
    for path in paths:
        if not path or not os.path.lexists(path):
            continue
        try:
            if os.path.isdir(path) and not os.path.islink(path):
                shutil.rmtree(path)
            else:
                os.remove(path)
        except OSError as exc:
            log("cleanup left %s: %s" % (path, exc))


def install(args):
    def log(message):
        sys.stderr.write("install: %s\n" % message)

    started = time.monotonic()
    source = os.path.abspath(args.source)
    dest = os.path.abspath(args.dest)
    plist = os.path.abspath(args.plist)
    config = os.path.abspath(args.config)
    launchctl = os.path.abspath(args.launchctl)
    codesign = os.path.abspath(args.codesign)
    rollout_helper = os.path.abspath(args.rollout_helper)
    domain = args.domain or ("gui/%d" % os.getuid())
    target = "%s/%s" % (domain, args.label)
    parent = os.path.dirname(dest)

    metrics = {
        "ok": False,
        "label": args.label,
        "domain": domain,
        "source": source,
        "dest": dest,
        "plist": plist,
        "phase": "precondition",
        "events": [],
        "prior": None,
        "prior_health_ok": None,
        "stop_ok": None,
        "stop_ms": None,
        "pid": None,
        "new_pid": None,
        "bootstrap_attempts": None,
        "health_attempts": None,
        "health_checks": HEALTH_CHECKS,
        "transaction_id": None,
        "interrupted": None,
        "termination_signals": [],
        "old_moved": False,
        "swapped_bundle": False,
        "swapped_plist": False,
        "swap_evidence": [],
        "rollback": None,
        "artifacts": [],
    }

    def emit(code):
        metrics["elapsed_ms"] = int((time.monotonic() - started) * 1000)
        sys.stdout.write(json.dumps(metrics, sort_keys=True) + "\n")
        return code

    stage = None
    plist_stage = None
    prev = None
    plist_rollback = None
    plist_backup_digest = None
    backup_created = False
    prior = None
    had_old = False
    had_plist = False
    mutation_started = False
    swapped_bundle = False
    swapped_plist = False
    old_moved = False
    old_identity = None
    staged_identity = None
    plist_stage_identity = None

    signal_state = {"rollback": False, "done": False, "signals": []}
    metrics["termination_signals"] = signal_state["signals"]

    def handle_signal(signum, _frame):
        signal_state["signals"].append(signum)
        if signal_state["rollback"] or signal_state["done"]:
            return
        raise TerminationRequested(signum)

    # Installed before staging so a termination cleans up private artifacts
    # instead of leaving them behind; live state is not mutated until the
    # first bootout below.
    signal.signal(signal.SIGINT, handle_signal)
    signal.signal(signal.SIGTERM, handle_signal)

    try:
        # Phase 0: validate everything before touching live state.
        if not LABEL_RE.match(args.label):
            raise Precondition("invalid launchd label")
        if args.host not in LOOPBACK_HOSTS:
            raise Precondition("health host must be loopback")
        ident = args.transaction_id or uuid.uuid4().hex[:12]
        if not TRANSACTION_ID_RE.match(ident):
            raise Precondition("invalid transaction id")
        metrics["transaction_id"] = ident
        for binary in (launchctl, codesign):
            if not os.path.isfile(binary):
                raise EnvError("required binary missing: %s" % binary)
        if not os.path.isfile(rollout_helper):
            raise EnvError("rollout helper missing: %s" % rollout_helper)
        if not os.path.isdir(parent):
            raise Precondition("destination parent does not exist: %s" % parent)
        os.makedirs(os.path.dirname(plist), exist_ok=True)

        source_real = os.path.realpath(source)
        dest_real = os.path.realpath(dest)
        if (source_real == dest_real
                or source_real.startswith(dest_real + os.sep)
                or dest_real.startswith(source_real + os.sep)):
            raise Precondition("source and destination overlap")

        new_exe = bundle_executable_name(source)
        signed, sign_detail = codesign_verify(codesign, source, args.cmd_timeout)
        if not signed:
            raise Precondition("source bundle signature invalid: %s" % sign_detail)
        log("source bundle validated (%s, signed)" % new_exe)

        if os.path.lexists(dest) and (os.path.islink(dest) or not os.path.isdir(dest)):
            raise Precondition("destination exists but is not an app bundle")
        had_old = os.path.lexists(dest)
        had_plist = validate_existing_plist(plist, dest, args.label, args.adopt_plist)

        prior = capture_prior_state(launchctl, target, args.cmd_timeout)
        if prior is None:
            raise Precondition("cannot determine current launchd state for %s" % target)
        metrics["prior"] = prior
        log("prior state: loaded=%s running=%s pid=%s"
            % (prior["loaded"], prior["running"], prior["pid"]))
        if prior["loaded"] and not had_plist:
            # Auto-start can be toggled off without removing the app. The
            # running agent then has no plist to restore, so an update could
            # not reproduce the exact state; refuse before any bootout.
            raise Precondition(
                "launchd agent is loaded but its plist is absent; refusing to "
                "update because the runtime state cannot be restored")
        if prior["loaded"] and prior["running"]:
            ok, detail = probe_health(config, args.host, args.request_timeout)
            metrics["prior_health_ok"] = ok
            metrics["events"].append("prior_health")
            log("prior health: %s" % detail)

        # Save the exact previous plist before staging/stopping. A partial
        # backup (ENOSPC) refuses the update here, before launchd is touched.
        if had_plist:
            plist_rollback = plist + ".rollback-" + ident
            plist_backup_digest = prepare_plist_backup(plist, plist_rollback)
            backup_created = True
            log("previous plist backed up at %s (verified)" % plist_rollback)

        # Phase 1: stage a complete copy beside the destination.
        stage = _new_path(parent, os.path.basename(dest), "stage-" + ident)
        shutil.copytree(source, stage, symlinks=True)
        restrict_tree(stage)
        staged_exe = bundle_executable_name(stage)
        if staged_exe != new_exe:
            raise Precondition("staged bundle executable changed during copy")
        signed, sign_detail = codesign_verify(codesign, stage, args.cmd_timeout)
        if not signed:
            raise Precondition("staged bundle signature invalid: %s" % sign_detail)
        plist_stage = plist + ".stage-" + ident
        program = os.path.join(dest, "Contents", "MacOS", new_exe)
        write_plist(plist_stage, args.label, program)
        metrics["events"].append("staged")
        log("staged %s" % stage)

        # Phase 2: the mutation boundary is this first bootout. The staged
        # bundle and the verified plist backup are already on disk, so every
        # termination from here can be undone by the same rollback path.
        mutation_started = True
        stop_started = time.monotonic()
        stop_ok, stop_detail = stop_and_confirm(
            launchctl, target, args.stop_timeout, args.interval,
            args.cmd_timeout, log,
        )
        metrics["stop_ok"] = stop_ok
        metrics["stop_ms"] = int((time.monotonic() - stop_started) * 1000)
        metrics["events"].append("stop_confirmed" if stop_ok else "stop_failed")
        if not stop_ok:
            metrics["phase"] = "stop"
            metrics["reason"] = "could not confirm %s stopped: %s" % (target, stop_detail)
            raise _InstallFailed(metrics["reason"])
        log("stop confirmed in %d ms" % metrics["stop_ms"])

        # Phase 3: same-volume swap. The old bundle is retained under a
        # unique name; the previous plist was copied before the stop. The
        # identity of every object this transaction moves is captured first,
        # and each mutation is checkpointed inside a signal-deferral block so
        # a pending signal runs the rollback with its flag already set.
        metrics["phase"] = "swap"
        swap_started = time.monotonic()
        old_identity = path_identity(dest) if had_old else None
        staged_identity = path_identity(stage)
        plist_stage_identity = path_identity(plist_stage)
        if had_old:
            prev = _new_path(parent, os.path.basename(dest), "prev-" + ident)
        log("swap artifacts: prev=%s stage=%s plist_backup=%s"
            % (prev, stage, plist_rollback))
        if had_old:
            if os.path.lexists(prev):
                raise Precondition("retained bundle path already exists")
            log("retaining previous bundle at %s" % prev)
            with defer_termination():
                _rename(dest, prev)
                old_moved = True
                metrics["old_moved"] = True
            metrics["events"].append("old_retained")
        if os.path.lexists(dest):
            raise _InstallFailed("destination reappeared during swap")
        log("installing new bundle at %s" % dest)
        with defer_termination():
            _rename(stage, dest)
            stage = None
            swapped_bundle = True
            metrics["swapped_bundle"] = True
        metrics["events"].append("swapped")

        log("installing plist at %s" % plist)
        with defer_termination():
            if had_plist:
                _replace(plist_stage, plist)
            else:
                _rename(plist_stage, plist)
            plist_stage = None
            swapped_plist = True
            metrics["swapped_plist"] = True
        metrics["events"].append("plist_installed")
        log("swapped bundle + plist in %d ms"
            % int((time.monotonic() - swap_started) * 1000))

        # Phase 4: reviewed bounded rollout + running PID + two real checks.
        metrics["phase"] = "rollout"
        timeouts = {
            "teardown": args.teardown_timeout,
            "bootstrap": args.bootstrap_timeout,
            "presence": args.presence_timeout,
            "health": args.health_timeout,
            "health_attempt": args.health_attempt_timeout,
            "cmd": args.cmd_timeout,
            "interval": args.interval,
        }
        rollout_ok, payload, _err = run_rollout(
            rollout_helper, launchctl, domain, args.label, plist,
            health_command(config, args.request_timeout), timeouts, False, log,
        )
        if isinstance(payload, dict):
            metrics["bootstrap_attempts"] = payload.get("bootstrap_attempts")
            metrics["health_attempts"] = payload.get("health_attempts")
            metrics["pid"] = payload.get("pid")
            if payload.get("reason"):
                metrics["reason"] = payload["reason"]
        if not rollout_ok:
            metrics["phase"] = "rollout"
            raise _InstallFailed(
                metrics.get("reason") or "rollout failed before health passed")

        pid = metrics["pid"]
        if pid is None:
            metrics["phase"] = "pid"
            raise _InstallFailed("rollout reported no running PID")
        if prior is not None and prior.get("pid") is not None and pid == prior["pid"]:
            metrics["phase"] = "pid"
            raise _InstallFailed("rollout PID %s is not new" % pid)
        metrics["new_pid"] = True
        metrics["events"].append("healthy")

        # Success: no rollback is possible any more.
        signal_state["done"] = True
        cleanup_paths([prev, plist_rollback], log)
        prev = None
        plist_rollback = None
        metrics["ok"] = True
        metrics["phase"] = "done"
        return emit(EXIT_OK)
    except TerminationRequested as exc:
        signal_state["rollback"] = True
        metrics["interrupted"] = SIGNAL_NAMES.get(exc.signum, str(exc.signum))
        metrics["reason"] = str(exc)
        sys.stderr.write("install: %s\n" % exc)
    except KeyboardInterrupt:
        signal_state["rollback"] = True
        metrics["interrupted"] = "SIGINT"
        metrics["reason"] = "interrupted"
        sys.stderr.write("install: interrupted\n")
    except (Precondition, EnvError) as exc:
        signal_state["rollback"] = True
        metrics["phase"] = metrics.get("phase") or "precondition"
        metrics["reason"] = str(exc)
        sys.stderr.write("install: %s\n" % exc)
        if not mutation_started:
            cleanup_unmutated(stage, plist_stage, plist_rollback,
                              backup_created, log)
            return emit(EXIT_PRECONDITION)
    except _InstallFailed as exc:
        signal_state["rollback"] = True
        metrics["reason"] = str(exc)
        sys.stderr.write("install: %s\n" % exc)
    except Exception as exc:  # noqa: BLE001 - rollback must still run
        signal_state["rollback"] = True
        metrics["phase"] = metrics.get("phase") or "unexpected"
        metrics["reason"] = "%s: %s" % (type(exc).__name__, exc)

    # Any failure from the mutation boundary onward restores the old state.
    if not mutation_started:
        cleanup_unmutated(stage, plist_stage, plist_rollback,
                          backup_created, log)
        return emit(EXIT_PRECONDITION)

    signal_state["rollback"] = True
    # A termination can land between a rename and its checkpoint. Re-read the
    # filesystem before deciding what to undo; never trust only the flags.
    swap_state = reconcile_swap_state(
        dest=dest, prev=prev, plist=plist, had_old=had_old,
        old_identity=old_identity, staged_identity=staged_identity,
        plist_stage_identity=plist_stage_identity,
        planned={"old_moved": old_moved, "new_in_place": swapped_bundle,
                 "plist_swapped": swapped_plist},
        log=log,
    )
    metrics["swap_evidence"] = swap_state["evidence"]
    if swap_state["flag_only"]:
        metrics["swap_flag_only"] = swap_state["flag_only"]
    old_moved = swap_state["old_moved"]
    swapped_bundle = swap_state["new_in_place"]
    swapped_plist = swap_state["plist_swapped"]
    metrics["swap_state"] = {
        "old_moved": old_moved,
        "new_in_place": swapped_bundle,
        "plist_swapped": swapped_plist,
    }
    if not old_moved and not swapped_bundle and not swapped_plist:
        # The staged new bundle/plist were never installed; they are not part
        # of the old state and must not survive the rollback.
        cleanup_paths([stage, plist_stage], log)
        stage = None
        plist_stage = None
    try:
        rollback = rollback_install(
            launchctl=launchctl, domain=domain, target=target, label=args.label,
            plist=plist, dest=dest, prior=prior,
            prior_health_ok=metrics["prior_health_ok"], prev=prev,
            plist_rollback=plist_rollback,
            plist_backup_digest=plist_backup_digest,
            had_old=had_old, had_plist=had_plist,
            swapped_bundle=swapped_bundle, swapped_plist=swapped_plist,
            old_moved=old_moved, stage=stage, plist_stage=plist_stage,
            rollout_helper=rollout_helper, config=config, args=args, log=log,
        )
    finally:
        signal_state["done"] = True
    metrics["rollback"] = rollback
    if rollback.get("ok"):
        metrics["artifacts"] = []
        if (metrics["interrupted"] or old_moved or swapped_bundle
                or swapped_plist):
            return emit(EXIT_ROLLED_BACK)
        return emit(EXIT_STOP)
    metrics["artifacts"] = rollback.get("artifacts_retained") or []
    return emit(EXIT_ROLLBACK_FAILED)


def cleanup_unmutated(stage, plist_stage, plist_rollback, backup_created, log):
    """Remove only private artifacts created before the mutation boundary."""
    paths = [stage, plist_stage]
    if backup_created:
        paths.append(plist_rollback)
    cleanup_paths(paths, log)


class _InstallFailed(Exception):
    pass


def rollback_install(launchctl, domain, target, label, plist, dest, prior,
                     prior_health_ok, prev, plist_rollback,
                     plist_backup_digest, had_old, had_plist, swapped_bundle,
                     swapped_plist, rollout_helper, config, args, log,
                     old_moved=False, stage=None, plist_stage=None):
    """Bounded restore that never raises. Records every step."""
    rollback = {
        "ok": False,
        "no_swap": not old_moved and not swapped_bundle and not swapped_plist,
        "stop_confirmed": False,
        "app_restored": False,
        "plist_restored": False,
        "restarted": False,
        "health_ok": None,
        "artifacts_retained": [],
        "notes": [],
    }
    failed_path = None
    timeouts = {
        "teardown": args.teardown_timeout,
        "bootstrap": args.bootstrap_timeout,
        "presence": args.presence_timeout,
        "health": args.health_timeout,
        "health_attempt": args.health_attempt_timeout,
        "cmd": args.cmd_timeout,
        "interval": args.interval,
    }

    def restart_prior():
        """Bootstrap the restored/untouched old plist through the rollout."""
        require_health = bool(prior and prior.get("running") and prior_health_ok)
        cmd = (health_command(config, args.request_timeout)
               if require_health else "/usr/bin/true")
        ok, _payload, _err = run_rollout(
            rollout_helper, launchctl, domain, label, plist, cmd, timeouts,
            not bool(prior and prior.get("running")), log,
        )
        rollback["restarted"] = ok
        if prior and prior.get("running"):
            healthy, detail = probe_health(config, args.host, args.request_timeout)
            rollback["health_ok"] = healthy
            log("rollback: prior-app health %s" % detail)
            if require_health and not healthy:
                rollback["notes"].append("restored app failed health checks")
        return ok

    # No file was swapped. Either the stop failed, or a signal arrived while
    # stopping. Do not touch the bundle/plist; verify or recreate the old
    # runtime state.
    if rollback["no_swap"]:
        current = capture_prior_state(launchctl, target, args.cmd_timeout)
        if current is None:
            rollback["reason"] = "cannot verify original launchd state"
            rollback["artifacts_retained"] = [
                path for path in (plist_rollback,) if path and os.path.lexists(path)
            ]
            return rollback
        rollback["app_restored"] = True
        rollback["plist_restored"] = True
        if current["loaded"]:
            if not (prior and prior.get("loaded")):
                rollback["reason"] = "unexpected loaded job while restoring"
                rollback["artifacts_retained"] = [
                    path for path in (plist_rollback,)
                    if path and os.path.lexists(path)
                ]
                return rollback
            # The untouched plist still describes the old app.
            rollback["stop_confirmed"] = True
            if current["running"]:
                rollback["restarted"] = True
                if prior and prior.get("running"):
                    healthy, detail = probe_health(
                        config, args.host, args.request_timeout)
                    rollback["health_ok"] = healthy
                    log("rollback: prior-app health %s" % detail)
            else:
                restart_prior()
        else:
            rollback["stop_confirmed"] = True
            if prior and prior.get("loaded"):
                restart_prior()
            else:
                rollback["restarted"] = True  # nothing was loaded before either
        ok = (rollback["app_restored"] and rollback["plist_restored"]
              and rollback["restarted"])
        if prior and prior.get("running") and prior_health_ok and not rollback["health_ok"]:
            ok = False
        rollback["ok"] = ok
        if ok:
            cleanup_paths([plist_rollback], log)
        else:
            rollback["artifacts_retained"] = [
                path for path in (plist_rollback,) if path and os.path.lexists(path)
            ]
        return rollback

    # A swap happened: stop the new job first, then restore files.
    try:
        stop_ok, detail = stop_and_confirm(
            launchctl, target, args.stop_timeout, args.interval,
            args.cmd_timeout, log,
        )
    except Exception as exc:  # noqa: BLE001
        stop_ok, detail = False, str(exc)
    rollback["stop_confirmed"] = stop_ok
    log("rollback: stop confirmed=%s (%s)" % (stop_ok, detail))
    if not stop_ok:
        rollback["reason"] = "could not stop %s: %s" % (target, detail)
        rollback["artifacts_retained"] = [
            path for path in (prev, plist_rollback, stage, plist_stage)
            if path and os.path.lexists(path)
        ]
        return rollback

    try:
        if old_moved or swapped_bundle:
            if had_old and not old_moved:
                raise OSError(
                    "previous bundle was not retained; refusing to guess")
            if swapped_bundle:
                if had_old:
                    if os.path.lexists(dest):
                        failed_path = _new_path(
                            os.path.dirname(dest), os.path.basename(dest),
                            "failed")
                        if os.path.lexists(failed_path):
                            raise OSError("failed-bundle path already exists")
                        _rename(dest, failed_path)
                    if not prev or not os.path.lexists(prev):
                        raise OSError("retained previous bundle is missing")
                    _rename(prev, dest)
                else:
                    if os.path.lexists(dest):
                        shutil.rmtree(dest)
            else:
                # The previous bundle was moved aside but the new one never
                # reached the destination (terminated between the two renames).
                if os.path.lexists(dest):
                    raise OSError("unexpected destination before restore")
                if had_old:
                    if not prev or not os.path.lexists(prev):
                        raise OSError("retained previous bundle is missing")
                    _rename(prev, dest)
        rollback["app_restored"] = True
    except OSError as exc:
        rollback["notes"].append("app restore failed: %s" % exc)

    try:
        if swapped_plist:
            if had_plist:
                ok, detail = restore_plist_from_backup(
                    plist, plist_rollback, plist_backup_digest)
                if not ok:
                    raise OSError("plist restore failed: %s" % detail)
            else:
                if os.path.lexists(plist):
                    os.remove(plist)
        rollback["plist_restored"] = True
    except OSError as exc:
        rollback["notes"].append("plist restore failed: %s" % exc)

    if prior and prior.get("loaded") and rollback["app_restored"] and rollback["plist_restored"]:
        restart_prior()
    else:
        rollback["restarted"] = True  # nothing was loaded before the install
        if prior and prior.get("loaded"):
            rollback["restarted"] = False
            rollback["notes"].append("skipped restart: restore was incomplete")

    ok = (rollback["stop_confirmed"] and rollback["app_restored"]
          and rollback["plist_restored"] and rollback["restarted"])
    if prior and prior.get("running") and prior_health_ok and not rollback["health_ok"]:
        ok = False
    rollback["ok"] = ok

    if ok:
        cleanup_paths([failed_path, plist_rollback], log)
        cleanup_paths([stage, plist_stage], log)
    else:
        rollback["artifacts_retained"] = [
            path for path in (prev, plist_rollback, failed_path, stage, plist_stage)
            if path and os.path.lexists(path)
        ]
    return rollback


class TransactionArgumentParser(argparse.ArgumentParser):
    def error(self, message):
        self.print_usage(sys.stderr)
        self.exit(EXIT_USAGE, "%s: error: %s\n" % (self.prog, message))


def build_parser():
    parser = TransactionArgumentParser(
        prog="mac_install_transaction.py",
        description="Reversible same-volume install of the OneZion Connect menu bar app.",
    )
    sub = parser.add_subparsers(dest="command", required=True)

    install_parser = sub.add_parser("install", help="install with rollback")
    install_parser.add_argument("--source", required=True,
                                help="built app bundle to install")
    install_parser.add_argument("--dest", required=True,
                                help="installed app path (same volume as staging)")
    install_parser.add_argument("--label", required=True,
                                help="launchd service label")
    install_parser.add_argument("--plist", required=True,
                                help="LaunchAgent plist path")
    install_parser.add_argument("--config", required=True,
                                help="config.json read only by the health probe")
    install_parser.add_argument("--domain", default=None,
                                help="launchd domain (default gui/<uid>)")
    install_parser.add_argument("--launchctl", default="/bin/launchctl")
    install_parser.add_argument("--codesign", default="/usr/bin/codesign")
    install_parser.add_argument("--rollout-helper", required=True)
    install_parser.add_argument("--host", default="127.0.0.1",
                                help="loopback health host")
    install_parser.add_argument("--request-timeout", type=float, default=2.0)
    install_parser.add_argument("--stop-timeout", type=float, default=15.0)
    install_parser.add_argument("--interval", type=float, default=0.1)
    install_parser.add_argument("--cmd-timeout", type=float, default=10.0)
    install_parser.add_argument("--teardown-timeout", type=float, default=15.0)
    install_parser.add_argument("--bootstrap-timeout", type=float, default=20.0)
    install_parser.add_argument("--presence-timeout", type=float, default=10.0)
    install_parser.add_argument("--health-timeout", type=float, default=30.0)
    install_parser.add_argument("--health-attempt-timeout", type=float, default=5.0)
    install_parser.add_argument("--transaction-id", default=None,
                                help="deterministic artifact suffix (tests only)")
    install_parser.add_argument("--adopt-plist", action="store_true",
                                help="replace an existing plist that points elsewhere")
    install_parser.add_argument("-v", "--verbose", action="store_true")

    health_parser = sub.add_parser("health", help="two authenticated loopback checks")
    health_parser.add_argument("--config", required=True)
    health_parser.add_argument("--host", default="127.0.0.1")
    health_parser.add_argument("--request-timeout", type=float, default=2.0)
    return parser


def health_main(args):
    if args.host not in LOOPBACK_HOSTS:
        sys.stderr.write("health: failed\n")
        return 3
    ok, _detail = probe_health(args.config, args.host, args.request_timeout)
    if ok:
        sys.stderr.write("health: ok\n")
        return EXIT_OK
    sys.stderr.write("health: failed\n")
    return 1


def main(argv=None):
    args = build_parser().parse_args(argv)
    if args.command == "health":
        return health_main(args)
    return install(args)


if __name__ == "__main__":
    sys.exit(main())
