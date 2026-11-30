#!/usr/bin/env python3
"""spectral/check-mde-credit-note-path.py — INV-T-30220 (INV-AC-30219; INV-REQ-480).

<root>/rules/schemas/mde-pack-contents.schema.json must state the separate credit note path of a term:

- a rows[].specifications item has the property creditNoteSyntaxPath with type string and the
  pattern ^/CreditNote/.+$, and its required list is still exactly specificationVersion,
  pintCardinality and syntaxPath;
- rows.items.allOf holds exactly one entry equal, compared as parsed JSON, to the rule that refuses
  creditNoteSyntaxPath on a row that does not list two document type codes;
- two codes mean 380 and 381 only while rows.items.properties.documentTypeCodes keeps items.pattern
  ^38[01]$, uniqueItems true and maxItems 2.

Values are compared as JSON, so true is not 1 and 2.0 is not 2. A missing or unreadable file or a
missing key is a finding, never a skip.

Prints `mde-credit-note-path: OK` and exits 0 only when nothing fails; otherwise prints
`mde-credit-note-path FAILED:` and one line per finding, exit 1.

Usage: check-mde-credit-note-path.py <root>   (needs python3 only)
"""
import json
import sys
from pathlib import Path

SCHEMA = "rules/schemas/mde-pack-contents.schema.json"
MEMBER = "creditNoteSyntaxPath"
REQUIRED = ["specificationVersion", "pintCardinality", "syntaxPath"]
SPECIFICATIONS_ITEM = ("properties", "rows", "items", "properties", "specifications", "items")
DOCUMENT_TYPE_CODES = ("properties", "rows", "items", "properties", "documentTypeCodes")
ENTRY = {
    "if": {"properties": {"documentTypeCodes": {"type": "array", "minItems": 2}}, "required": ["documentTypeCodes"]},
    "else": {"properties": {"specifications": {"type": "array", "items": {"not": {"required": [MEMBER]}}}}},
}
MISSING = object()


def canonical(value) -> str:
    """The JSON text of a parsed value with sorted object keys, so that equality keeps JSON types."""
    return json.dumps(value, sort_keys=True)


def lookup(node, keys: tuple):
    """The value at the object keys below node, or MISSING."""
    for key in keys:
        if not isinstance(node, dict) or key not in node:
            return MISSING
        node = node[key]
    return node


def expect(doc, keys: tuple, wanted, errors: list) -> None:
    """A finding unless the value at keys is exactly wanted."""
    where = f"{SCHEMA}: {'.'.join(keys)}"
    got = lookup(doc, keys)
    if got is MISSING:
        errors.append(f"{where} is missing")
    elif canonical(got) != canonical(wanted):
        errors.append(f"{where} is {canonical(got)}, not {canonical(wanted)}")


def findings(root: Path) -> list:
    try:
        doc = json.loads((root / SCHEMA).read_bytes().decode("utf-8"))
    except (OSError, ValueError) as ex:
        return [f"{SCHEMA}: cannot be read: {type(ex).__name__}: {ex}"]
    errors: list = []
    expect(doc, SPECIFICATIONS_ITEM + ("properties", MEMBER, "type"), "string", errors)
    expect(doc, SPECIFICATIONS_ITEM + ("properties", MEMBER, "pattern"), "^/CreditNote/.+$", errors)
    expect(doc, SPECIFICATIONS_ITEM + ("required",), REQUIRED, errors)
    entries = lookup(doc, ("properties", "rows", "items", "allOf"))
    if not isinstance(entries, list):
        errors.append(f"{SCHEMA}: properties.rows.items.allOf is missing or not an array")
    else:
        equal = sum(1 for entry in entries if canonical(entry) == canonical(ENTRY))
        if equal != 1:
            errors.append(f"{SCHEMA}: properties.rows.items.allOf has {equal} entries equal to the {MEMBER} "
                          f"rule, not exactly one: {canonical(ENTRY)}")
    expect(doc, DOCUMENT_TYPE_CODES + ("items", "pattern"), "^38[01]$", errors)
    expect(doc, DOCUMENT_TYPE_CODES + ("uniqueItems",), True, errors)
    expect(doc, DOCUMENT_TYPE_CODES + ("maxItems",), 2, errors)
    return errors


def main(argv: list) -> int:
    if len(argv) != 2:
        print("usage: check-mde-credit-note-path.py <root>", file=sys.stderr)
        return 2
    errors = findings(Path(argv[1]))
    if errors:
        print("mde-credit-note-path FAILED:")
        for e in errors:
            print(e)
        return 1
    print("mde-credit-note-path: OK")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
