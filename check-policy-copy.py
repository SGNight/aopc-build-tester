#!/usr/bin/env python3.11
# SPDX-License-Identifier: MIT
"""check-policy-copy.py -- the tester's copy of the port's path list.

The Build Tester cannot read the port's own list: the file is root's and
/proc/aopc/policy is 0600, so the app carries a copy of it and asks the
paths from that copy.  A copy that is not the list is a hole in two
directions:

  a path the port hides and the tester does not know about is a path the
  tester never asks, and its absence from the report reads as "nothing to
  report"; and a path the tester asks and the port does not hide is a path
  the tester reads as a leak for ever.

So the two are compared at build time and the build fails when they differ.

  check-policy-copy.py <policy.paths> <ProbeActivity.java>
"""
import re
import sys


def java_paths(text, name):
    """The strings of one of the app's path arrays."""
    m = re.search(r"String\[\]\s+" + name + r"\s*=\s*\{(.*?)\};", text, re.S)
    if not m:
        return None
    return re.findall(r'"([^"]+)"', m.group(1))


def port_paths(path):
    """The paths the port's own file carries, exceptions included."""
    out = set()
    with open(path, encoding="utf-8") as handle:
        for line in handle:
            line = line.strip()
            if not line or line.startswith("#"):
                continue
            fields = line.split()
            out.add(fields[-1])
    return out


def main():
    if len(sys.argv) != 3:
        print("usage: check-policy-copy.py <policy.paths> <ProbeActivity.java>",
              file=sys.stderr)
        return 2
    policy_file, java_file = sys.argv[1], sys.argv[2]

    with open(java_file, encoding="utf-8") as handle:
        java = handle.read()

    copy = set()
    for name in ("POLICY_PATHS", "RUNNER_PATHS"):
        paths = java_paths(java, name)
        if paths is None:
            print("!! the app has no " + name + " array", file=sys.stderr)
            return 1
        copy.update(paths)

    port = port_paths(policy_file)

    missing = sorted(port - copy)
    extra = sorted(copy - port)

    for path in missing:
        print("!! the port hides " + path + " and the tester does not ask it")
    for path in extra:
        print("!! the tester asks " + path + " and the port does not hide it")
    if missing or extra:
        print("!! the tester's copy of the path list is not the port's list",
              file=sys.stderr)
        return 1

    print("the tester's copy of the path list is the port's list: "
          + str(len(copy)) + " path(s)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
