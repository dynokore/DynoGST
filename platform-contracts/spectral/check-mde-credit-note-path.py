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
SYNTAX_PATH_DESCRIPTION = SPECIFICATIONS_ITEM + ("properties", "syntaxPath", "description")
SYNTAX_PATH_TEXT = ("The syntax path the term is bound to in this specification version. "
                    "For document type code 381 the term is read through creditNoteSyntaxPath where it is present.")
VALID_SAMPLE = "rules/examples/valid/mde-pack-contents-credit-note-syntax-path.json"
EMPTY_SAMPLE = "rules/examples/invalid/mde-pack-contents-credit-note-syntax-path-empty.json"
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


def sample_findings(root: Path) -> list:
    """Findings on the two samples of the credit note syntax path (INV-T-30722); a missing file or key is a finding."""
    errors: list = []
    docs = {}
    for name in (VALID_SAMPLE, EMPTY_SAMPLE):
        try:
            docs[name] = json.loads((root / name).read_bytes().decode("utf-8"))
        except (OSError, ValueError) as ex:
            errors.append(f"{name}: cannot be read: {type(ex).__name__}: {ex}")
    keys = ("rows", 0, "specifications")
    if VALID_SAMPLE in docs:
        entries = lookup_path(docs[VALID_SAMPLE], keys)
        if not isinstance(entries, list) or len(entries) != 2:
            errors.append(f"{VALID_SAMPLE}: rows[0].specifications must have exactly two entries")
        else:
            first, second = entries
            if not isinstance(first, dict) or not isinstance(first.get(MEMBER), str):
                errors.append(f"{VALID_SAMPLE}: rows[0].specifications[0].{MEMBER} must be a string")
            if not isinstance(second, dict) or MEMBER in second:
                errors.append(f"{VALID_SAMPLE}: rows[0].specifications[1] must be an object without {MEMBER}")
    if EMPTY_SAMPLE in docs:
        entries = lookup_path(docs[EMPTY_SAMPLE], keys)
        first = entries[0] if isinstance(entries, list) and entries else None
        if not isinstance(first, dict) or first.get(MEMBER) != "":
            errors.append(f"{EMPTY_SAMPLE}: rows[0].specifications[0].{MEMBER} must be the empty string")
    return errors


def lookup_path(node, keys: tuple):
    """The value at the object keys and array indexes below node, or None."""
    for key in keys:
        if isinstance(key, int):
            if not isinstance(node, list) or key >= len(node):
                return None
        elif not isinstance(node, dict) or key not in node:
            return None
        node = node[key]
    return node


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
    expect(doc, SYNTAX_PATH_DESCRIPTION, SYNTAX_PATH_TEXT, errors)
    return errors + sample_findings(root)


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
