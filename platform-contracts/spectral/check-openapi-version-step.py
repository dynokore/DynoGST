#!/usr/bin/env python3
"""spectral/check-openapi-version-step.py - INV-T-31744 (INV-REQ-1224, SemVer 2.0.0, fail closed).

Usage: python3 spectral/check-openapi-version-step.py --base <sha> [<root>]

Every <dir>/openapi.yaml of the base commit whose bytes differ at the head must carry an info.version that is
MAJOR.MINOR.PATCH in both and strictly above the base value, compared as integers. Exit 0 when there is no finding,
1 otherwise. Every finding is one line starting 'gst-ci: openapi-version-step FAIL - '.
"""
import re
import subprocess
import sys
from pathlib import Path

import yaml

PREFIX = "gst-ci: openapi-version-step FAIL - "
DOC = re.compile(r"^[^/]+/openapi\.yaml$")
SEMVER = re.compile(r"(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)")


def git(root, *args):
    return subprocess.run(["git", "-C", root, *args], capture_output=True)


def triple(text):
    m = SEMVER.fullmatch(text) if isinstance(text, str) else None
    return tuple(int(g) for g in m.groups()) if m else None


def version_of(raw):
    """Returns (version, problem); problem is a finding tail or None."""
    try:
        data = yaml.safe_load(raw)
    except yaml.YAMLError:
        return None, "cannot be parsed"
    info = data.get("info") if isinstance(data, dict) else None
    if not isinstance(info, dict):
        return None, "cannot be parsed: no mapping 'info'"
    if "version" not in info or info["version"] is None:
        return None, "info.version is missing"
    return info["version"], None


def main(argv):
    base, root, args = None, ".", list(argv)
    has_base = False
    while args:
        a = args.pop(0)
        if a == "--base":
            has_base = True
            base = args.pop(0) if args else ""
        else:
            root = a
    findings = []
    if not has_base or not base:
        print(PREFIX + "--base needs a commit sha")
        return 1
    if not re.fullmatch(r"[0-9a-fA-F]{4,64}", base) or \
            git(root, "cat-file", "-t", base).stdout.decode().strip() != "commit":
        print(PREFIX + f"--base {base} is not a commit of the repository")
        return 1
    commit = git(root, "rev-parse", "--verify", base + "^{commit}").stdout.decode().strip()
    listing = git(root, "ls-tree", "-r", "--name-only", commit).stdout.decode().splitlines()
    docs = sorted(p for p in listing if DOC.match(p))
    if not docs:
        print(PREFIX + f"the base tree {commit} holds no <dir>/openapi.yaml")
        return 1
    changed = 0
    for path in docs:
        head_file = Path(root) / path
        if not head_file.is_file():
            findings.append(f"{path} exists at base and is absent at head")
            continue
        old = git(root, "show", f"{commit}:{path}").stdout
        new = head_file.read_bytes()
        if old == new:
            continue
        changed += 1
        bv, bp = version_of(old)
        hv, hp = version_of(new)
        if bp or hp:
            findings.append(f"{path} base: {bp}" if bp else f"{path} head: {hp}")
            continue
        bt, ht = triple(bv), triple(hv)
        if bt is None or ht is None:
            if bt is None:
                findings.append(f"{path} info.version of base is not MAJOR.MINOR.PATCH: {bv!r}")
            if ht is None:
                findings.append(f"{path} info.version of head is not MAJOR.MINOR.PATCH: {hv!r}")
            continue
        if not ht > bt:
            findings.append(f"{path} info.version is not above the base value: base {bv} head {hv}")
    for f in findings:
        print(PREFIX + f)
    if findings:
        return 1
    print(f"gst-ci: openapi-version-step ok - compared {len(docs)} documents, {changed} changed")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
