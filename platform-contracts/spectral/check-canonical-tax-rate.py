#!/usr/bin/env python3
"""spectral/check-canonical-tax-rate.py — INV-T-30175 (INV-AC-30174; INV-REQ-381).

In <root>/canonical/schemas/canonical-version-created-payload.schema.json the items schemas of
canonicalDocument.lines.value and canonicalDocument.taxSubtotals.value must each have a property
taxRate of type string, format decimal and pattern ^-?\\d{1,17}(\\.\\d{1,6})?$ (compared by equality
after JSON parsing), and neither items schema may list taxRate in required (the member is optional:
absent means no rate determined, never zero). A missing file or key is a finding, never a skip.

Prints `canonical-tax-rate: ok` and exits 0 only when nothing fails; otherwise prints
`canonical-tax-rate FAILED:` and one line per finding, exit 1.

Usage: check-canonical-tax-rate.py <root>   (stdlib only)
"""
import json
import sys
from pathlib import Path

SCHEMA = "canonical/schemas/canonical-version-created-payload.schema.json"
PATTERN = r"^-?\d{1,17}(\.\d{1,6})?$"
MEMBERS = ("lines", "taxSubtotals")


def items_schema(doc, member: str):
    """The items schema of canonicalDocument.<member>.value; raises on a missing key."""
    node = doc["properties"]["canonicalDocument"]["properties"][member]["properties"]["value"]["items"]
    if not isinstance(node, dict):
        raise TypeError("items is not an object")
    return node


def main(argv: list) -> int:
    if len(argv) != 2:
        print("usage: check-canonical-tax-rate.py <root>", file=sys.stderr)
        return 2
    errors: list = []
    try:
        doc = json.loads((Path(argv[1]) / SCHEMA).read_text(encoding="utf-8"))
    except (OSError, ValueError) as ex:
        print("canonical-tax-rate FAILED:")
        print(f"{SCHEMA}: cannot be read: {type(ex).__name__}: {ex}")
        return 1
    for member in MEMBERS:
        where = f"canonicalDocument.{member}.value.items"
        try:
            items = items_schema(doc, member)
        except (KeyError, TypeError) as ex:
            errors.append(f"{SCHEMA}: {where} is missing or malformed: {type(ex).__name__}: {ex}")
            continue
        props = items.get("properties")
        rate = props.get("taxRate") if isinstance(props, dict) else None
        if not isinstance(rate, dict):
            errors.append(f"{SCHEMA}: {where}.properties.taxRate is missing")
        else:
            for key, want in (("type", "string"), ("format", "decimal"), ("pattern", PATTERN)):
                got = rate.get(key)
                if not isinstance(got, str) or got != want:
                    errors.append(f"{SCHEMA}: {where}.properties.taxRate.{key} is {got!r}, must be {want!r}")
        required = items.get("required")
        if not isinstance(required, list):
            errors.append(f"{SCHEMA}: {where}.required is missing or not an array")
        elif "taxRate" in required:
            errors.append(f"{SCHEMA}: {where}.required lists taxRate, it must stay optional")
    if errors:
        print("canonical-tax-rate FAILED:")
        for e in errors:
            print(e)
        return 1
    print("canonical-tax-rate: ok")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
