#!/usr/bin/python3
"""State-machine fake for `codesign`, used only by mac_install_transaction_test.py.

Performs no real signature operation. Behavior comes from plan.json inside
$FAKE_CODESIGN_STATE; every invocation is appended to calls.jsonl there.

plan.json fields (all optional):
  fail_paths  list of substrings; a bundle path containing any of them fails
  fail_all    true -> every verify fails
  rc          failure exit code (default 1)
  msg         failure message (default "code object is not signed at all")
"""

import json
import os
import sys
import time


def _state_dir():
    directory = os.environ.get("FAKE_CODESIGN_STATE")
    if not directory:
        sys.stderr.write("fake_codesign: FAKE_CODESIGN_STATE is not set\n")
        sys.exit(64)
    return directory


def _load_json(path, default):
    try:
        with open(path, "r") as handle:
            return json.load(handle)
    except (OSError, ValueError):
        return default


def main():
    state_dir = _state_dir()
    plan = _load_json(os.path.join(state_dir, "plan.json"), {})
    argv = sys.argv[1:]
    if argv[:1] == ["warmup"]:
        return 0

    path = None
    if argv[:1] == ["--verify"]:
        rest = argv[1:]
        index = 0
        while index < len(rest):
            if rest[index] in ("--deep", "--strict", "--verbose", "-v"):
                index += 1
                continue
            path = rest[index]
            index += 1
    if path is None:
        rc = 64
        err = "fake_codesign: unsupported invocation: %r\n" % (argv,)
    else:
        failure = None
        if plan.get("fail_all"):
            failure = True
        else:
            for needle in plan.get("fail_paths") or []:
                if needle and needle in path:
                    failure = True
                    break
        if failure:
            rc = int(plan.get("rc", 1))
            err = (plan.get("msg") or "code object is not signed at all") + "\n"
        else:
            rc = 0
            err = ""

    with open(os.path.join(state_dir, "calls.jsonl"), "a") as handle:
        handle.write(json.dumps({"ts": time.time(), "argv": argv, "rc": rc}) + "\n")
    sys.stderr.write(err)
    return rc


if __name__ == "__main__":
    sys.exit(main())
