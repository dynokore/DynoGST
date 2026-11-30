#!/usr/bin/env python3
"""spectral/check-readiness-identity-triple-changes.py — INV-T-30117 (INV-AC-30116; INV-REQ-1007).

In <root>/submission/openapi.yaml, compared by equality after yaml.safe_load:
ReadinessStatus.identityTripleChanges is an array whose items are exactly a $ref to
ReadinessIdentityTripleChange, and ReadinessStatus.required does not name it;
ReadinessIdentityTripleChange has exactly the seven properties below, requires exactly those
seven, and its state enum is exactly PENDING_CONFIRMATION and CONFIRMED. The three lists are
compared as sets. A missing or unreadable file, or a missing key, is a finding, never a skip.

Prints `readiness-identity-triple-changes: ok` and exits 0 only when nothing fails; otherwise
prints `readiness-identity-triple-changes FAILED:` and one line per finding, exit 1.

Usage: check-readiness-identity-triple-changes.py <root>   (needs python3 and PyYAML)
"""
import sys
from pathlib import Path

import yaml

CONTRACT = "submission/openapi.yaml"
MEMBER = "identityTripleChanges"
SCHEMA = "ReadinessIdentityTripleChange"
ITEMS = {"$ref": f"#/components/schemas/{SCHEMA}"}
PROPERTIES = {"changeRef", "constitution", "effectiveFrom", "state", "senderId", "supplierId", "supplierGstn"}
STATES = {"PENDING_CONFIRMATION", "CONFIRMED"}
MISSING = object()


def get(doc, *keys):
    """The value at the key path, or MISSING when a key is absent or a parent is not a mapping."""
    node = doc
    for key in keys:
        if not isinstance(node, dict) or key not in node:
            return MISSING
        node = node[key]
    return node


def string_list(value) -> bool:
    return isinstance(value, list) and all(isinstance(v, str) for v in value)


def expect_set(errors: list, doc, keys: tuple, want: set) -> None:
    name = ".".join(keys)
    value = get(doc, *keys)
    if value is MISSING:
        errors.append(f"{CONTRACT}: {name} is missing")
    elif not string_list(value) or set(value) != want:
        errors.append(f"{CONTRACT}: {name} is {value!r}, not exactly {sorted(want)}")


def findings(doc) -> list:
    errors: list = []
    status = ("components", "schemas", "ReadinessStatus")
    member = status + ("properties", MEMBER)
    for keys, want in ((member + ("type",), "array"), (member + ("items",), ITEMS)):
        value = get(doc, *keys)
        if value is MISSING:
            errors.append(f"{CONTRACT}: {'.'.join(keys)} is missing")
        elif value != want:
            errors.append(f"{CONTRACT}: {'.'.join(keys)} is {value!r}, not {want!r}")
    required = get(doc, *status, "required")
    if required is MISSING:
        errors.append(f"{CONTRACT}: {'.'.join(status)}.required is missing")
    elif not string_list(required):
        errors.append(f"{CONTRACT}: {'.'.join(status)}.required is {required!r}, not a list of names")
    elif MEMBER in required:
        errors.append(f"{CONTRACT}: {'.'.join(status)}.required names {MEMBER}; the member is not required")
    schema = ("components", "schemas", SCHEMA)
    properties = get(doc, *schema, "properties")
    if properties is MISSING:
        errors.append(f"{CONTRACT}: {'.'.join(schema)}.properties is missing")
    elif not isinstance(properties, dict) or set(properties) != PROPERTIES:
        have = list(properties) if isinstance(properties, dict) else properties
        errors.append(f"{CONTRACT}: {'.'.join(schema)}.properties are {have!r}, not exactly {sorted(PROPERTIES)}")
    expect_set(errors, doc, schema + ("required",), PROPERTIES)
    expect_set(errors, doc, schema + ("properties", "state", "enum"), STATES)
    return errors


def main(argv: list) -> int:
    if len(argv) != 2:
        print("usage: check-readiness-identity-triple-changes.py <root>", file=sys.stderr)
        return 2
    try:
        doc = yaml.safe_load((Path(argv[1]) / CONTRACT).read_text(encoding="utf-8"))
    except Exception as ex:  # missing, unreadable or unparsable
        errors = [f"{CONTRACT}: cannot be read: {type(ex).__name__}: {ex}"]
    else:
        errors = findings(doc)
    if errors:
        print("readiness-identity-triple-changes FAILED:")
        for e in errors:
            print(e)
        return 1
    print("readiness-identity-triple-changes: ok")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
