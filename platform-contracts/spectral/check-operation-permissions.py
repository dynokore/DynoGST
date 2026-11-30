#!/usr/bin/env python3
"""spectral/check-operation-permissions.py — INV-T-18670 (INV-AC-18673; OWASP ASVS V4, NIST SP 800-53 AC-3).

Ties the permission of an operation to the role-permissions catalogue, fail closed. The table
<root>/spectral/operation-permissions.tsv (header: directory, operationId, permission) is the one reviewed
mapping. It fails, naming the directory and operationId, when:

  (a) a row names a (directory, operationId) pair that is not exactly one operation of <directory>/openapi.yaml;
  (b) that operation's x-operation has a kind other than PERMISSION, a permission not equal to the row cell, or a
      role property;
  (c) a row's permission is not a `key` of `permissions` in catalogue/role-permissions/role-permissions.yaml;
  (d) in a directory of COVERED or a directory that has a row, an operation whose x-operation has kind PERMISSION
      or a permission property has no row, unless the machine route key cover below accepts it;
      <directory>/openapi.yaml of each is read, and an unreadable file fails;
  (e) the header differs, a row has another number of fields, a (directory, operationId) pair occurs twice, or the
      table has no data row;
  (f) a row's directory is not a member of COVERED, the fixed set of directories whose coverage does not depend on
      the rows the table has.

Machine route key cover of (d) (INV-T-29611, INV-Q-29407 A): an operation without a row is accepted only when all
of these hold:
  - a data row of <root>/route-scopes/machine-route-keys.tsv has decided_by `machine`, method equal to the
    operation's method key and path_template equal to its path key;
  - that row's permission equals x-operation.permission;
  - x-operation.kind is PERMISSION;
  - x-operation has no role property;
  - the operation object has the property x-principal.
(d) also fails, naming the route table, when that table is missing or unreadable, its header is not method,
path_template, permission, permission_also, decided_by, or a data row has another number of fields. This script does
not check the content of the table otherwise; spectral/check-machine-route-keys.py does.

All comparisons are by equality: no trimming, case folding, prefix or glob.
Prints `operation-permissions-check: N rows` and exits 0 only when nothing fails.

Usage: check-operation-permissions.py <root>   (needs python3 and PyYAML)
"""
import sys
from pathlib import Path

import yaml

METHODS = ("get", "put", "post", "delete", "options", "head", "patch", "trace")
HEADER = ["directory", "operationId", "permission"]
TABLE = Path("spectral") / "operation-permissions.tsv"
CATALOGUE = Path("catalogue") / "role-permissions" / "role-permissions.yaml"
COVERED = ("aggregation", "canonical", "console-bff", "control-plane", "masterdata", "reconciliation", "rules", "service-runtime", "submission", "tenancy", "transport")
ROUTE_TABLE = Path("route-scopes") / "machine-route-keys.tsv"
ROUTE_HEADER = ["method", "path_template", "permission", "permission_also", "decided_by"]


def read_tsv(path: Path, errors: list) -> list:
    try:
        lines = path.read_text(encoding="utf-8").split("\n")
    except (OSError, UnicodeDecodeError) as ex:
        errors.append(f"{path.name}: unreadable: {ex}")
        return []
    if lines and lines[-1] == "":
        lines.pop()
    if not lines or lines[0].split("\t") != HEADER:
        errors.append(f"{path.name}: the header line must be {chr(9).join(HEADER)}")
        return []
    rows, seen = [], set()
    for n, line in enumerate(lines[1:], 2):
        fields = tuple(line.split("\t"))
        if len(fields) != len(HEADER):
            errors.append(f"{path.name}: line {n} has {len(fields)} fields, expected {len(HEADER)}")
        elif fields[:2] in seen:
            errors.append(f"{path.name}: line {n} is a duplicate row for {fields[0]} {fields[1]}")
        else:
            seen.add(fields[:2])
            rows.append(fields)
    if not rows and not errors:
        errors.append(f"{path.name}: the table has no data row")
    return rows


def read_machine_routes(root: Path, errors: list) -> set:
    """(method, path_template, permission) of every data row of the route table whose decided_by is `machine`."""
    try:
        # read as bytes: no newline translation, so a carriage return stays part of its cell
        lines = (root / ROUTE_TABLE).read_bytes().decode("utf-8").split("\n")
    except (OSError, UnicodeDecodeError) as ex:
        errors.append(f"{ROUTE_TABLE}: (d) unreadable: {ex}")
        return set()
    if lines and lines[-1] == "":
        lines.pop()
    if not lines or lines[0].split("\t") != ROUTE_HEADER:
        errors.append(f"{ROUTE_TABLE}: (d) the header line must be {chr(9).join(ROUTE_HEADER)}")
        return set()
    routes = set()
    for n, line in enumerate(lines[1:], 2):
        fields = line.split("\t")
        if len(fields) != len(ROUTE_HEADER):
            errors.append(f"{ROUTE_TABLE}: (d) line {n} has {len(fields)} fields, expected {len(ROUTE_HEADER)}")
            continue
        method, path_template, permission, _, decided_by = fields
        if decided_by == "machine":
            routes.add((method, path_template, permission))
    return routes


def covered_by_route(method: str, path, op: dict, routes: set) -> bool:
    """The machine route key cover of rule (d)."""
    xo = op.get("x-operation")
    return (isinstance(xo, dict) and xo.get("kind") == "PERMISSION" and "role" not in xo and "x-principal" in op
            and isinstance(xo.get("permission"), str) and (method, path, xo["permission"]) in routes)


def operations(root: Path, directory: str, errors: list) -> list:
    """(method key, path key, operation object) of every operation of <directory>/openapi.yaml."""
    f = root / directory / "openapi.yaml"
    try:
        doc = yaml.safe_load(f.read_text(encoding="utf-8"))
    except (yaml.YAMLError, OSError, UnicodeDecodeError) as ex:
        errors.append(f"{directory}: openapi.yaml unreadable: {str(ex).splitlines()[0] if str(ex) else ex}")
        return []
    paths = doc.get("paths") if isinstance(doc, dict) else None
    ops = []
    for path, item in (paths.items() if isinstance(paths, dict) else ()):
        for m in METHODS:
            if isinstance(item, dict) and isinstance(item.get(m), dict):
                ops.append((m, path, item[m]))
    return ops


def main(argv) -> int:
    if len(argv) != 2:
        print(__doc__)
        return 2
    root = Path(argv[1])
    errors: list = []
    rows = read_tsv(root / TABLE, errors)
    try:
        cat = yaml.safe_load((root / CATALOGUE).read_text(encoding="utf-8"))
        keys = {p.get("key") for p in cat["permissions"] if isinstance(p, dict)}
    except (yaml.YAMLError, OSError, UnicodeDecodeError, KeyError, TypeError) as ex:
        errors.append(f"{CATALOGUE}: unreadable or without permissions: {ex}")
        keys = set()
    routes = read_machine_routes(root, errors)
    cache: dict = {}
    for d, op_id, perm in rows:
        who = f"{d} {op_id}"
        if perm not in keys:
            errors.append(f"{who}: (c) permission {perm!r} is not a key of the role-permissions catalogue")
        if d not in cache:
            cache[d] = operations(root, d, errors)
        found = [o for _, _, o in cache[d] if o.get("operationId") == op_id]
        if len(found) != 1:
            errors.append(f"{who}: (a) {len(found)} operations with this operationId in {d}/openapi.yaml, expected exactly 1")
            continue
        xo = found[0].get("x-operation")
        xo = xo if isinstance(xo, dict) else {}
        if xo.get("kind") != "PERMISSION":
            errors.append(f"{who}: (b) x-operation kind is {xo.get('kind')!r}, not 'PERMISSION'")
        if "permission" not in xo or xo["permission"] != perm:
            errors.append(f"{who}: (b) x-operation permission is {xo.get('permission')!r}, the row says {perm!r}")
        if "role" in xo:
            errors.append(f"{who}: (b) x-operation has a role property")
    listed = {(r[0], r[1]) for r in rows}
    for d in sorted({r[0] for r in rows}):
        if d not in COVERED:
            errors.append(f"{d}: (f) the table has a row for a directory that is not a member of COVERED")
    for d in sorted(set(COVERED) | {r[0] for r in rows}):
        if d not in cache:
            cache[d] = operations(root, d, errors)
        for method, path, o in cache[d]:
            xo = o.get("x-operation")
            if isinstance(xo, dict) and (xo.get("kind") == "PERMISSION" or "permission" in xo) \
                    and (d, o.get("operationId")) not in listed \
                    and not covered_by_route(method, path, o, routes):
                errors.append(f"{d} {o.get('operationId')}: (d) x-operation carries a permission and the operation has no row")
    if errors:
        print("operation-permissions-check FAILED:")
        for e in errors:
            print(f"  - {e}")
        return 1
    print(f"operation-permissions-check: {len(rows)} rows")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
