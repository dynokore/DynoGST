#!/usr/bin/env sh
# spectral/self-test-operation-permissions.sh — INV-T-18670, acceptance criterion INV-AC-18673 (lesson P20).
# Proves spectral/check-operation-permissions.py fires: the clean tree exits 0; each probe is a copy of the tree
# changed in one place (nothing is committed) and must make the checker exit 1 with a line naming the operation.
# The machine route key cover of rule (d) (INV-T-29611, INV-AC-29610) has one positive case, which exits 0, and
# negative cases that each change one thing of it.
# Needs python3 + PyYAML.
set -u
cd "$(dirname "$0")/.."
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
failed=0
ac=INV-AC-18673 # the criterion the output lines name

fresh() { # name -> a copy of the inputs in $TMP/name
  mkdir -p "$TMP/$1/spectral" "$TMP/$1/catalogue/role-permissions" "$TMP/$1/route-scopes"
  # every directory named in column 1 of the data rows (header skipped), so a new table row never needs a script edit
  for d in $(tail -n +2 spectral/operation-permissions.tsv | cut -f1 | sort -u); do
    mkdir -p "$TMP/$1/$d"
    cp "$d/openapi.yaml" "$TMP/$1/$d/"
  done
  cp spectral/operation-permissions.tsv "$TMP/$1/spectral/"
  cp catalogue/role-permissions/role-permissions.yaml "$TMP/$1/catalogue/role-permissions/"
  cp route-scopes/machine-route-keys.tsv "$TMP/$1/route-scopes/"
}
mutate() { # name, python statements on t (transport openapi), v (tsv) and r (machine route key table)
  python3 -I - "$TMP/$1" "$2" <<'PY'
import sys
root, code = sys.argv[1], sys.argv[2]
o, tsv = root + "/transport/openapi.yaml", root + "/spectral/operation-permissions.tsv"
keys = root + "/route-scopes/machine-route-keys.tsv"
t, v, r = open(o).read(), open(tsv).read(), open(keys, newline="").read()
before = (t, v, r)
exec(code)
assert (t, v, r) != before, "probe changed nothing"
open(o, "w").write(t)
open(tsv, "w").write(v)
open(keys, "w", newline="").write(r)
PY
}
probe() { # name, expected fragment, python code
  fresh "$1"
  if ! mutate "$1" "$3"; then echo "gst-ci: FAIL — $ac probe '$1' could not be built"; failed=1; return; fi
  want=$2
  case "$want" in # @LAST@ = the line number of the last row of the mutated sandbox table (grep -n)
    *@LAST@*) last=$(grep -n '' "$TMP/$1/spectral/operation-permissions.tsv" | tail -n 1 | cut -d: -f1)
              want=$(printf '%s' "$want" | sed "s/@LAST@/$last/");;
  esac
  out=$(python3 spectral/check-operation-permissions.py "$TMP/$1" 2>&1); rc=$?
  if [ $rc -ne 1 ]; then echo "gst-ci: FAIL — $ac probe '$1' exited $rc, expected 1"; failed=1
  else case "$out" in *"$want"*) echo "gst-ci: $ac probe '$1' failed as expected ($want)";;
       *) echo "gst-ci: FAIL — $ac probe '$1' failed, but not with '$want':"; echo "$out"; failed=1;; esac; fi
}

fresh clean
out=$(python3 spectral/check-operation-permissions.py "$TMP/clean" 2>&1); rc=$?
rows=$(tail -n +2 spectral/operation-permissions.tsv | grep -c '')
if [ $rc -ne 0 ] || [ "$out" != "operation-permissions-check: $rows rows" ]; then
  echo "gst-ci: FAIL — INV-AC-18673 clean tree: exit $rc, '$out'"; failed=1
else echo "gst-ci: INV-AC-18673 clean tree passed as expected ($out)"; fi

probe lookalike-plural "transport failoverAdapter: (c) permission 'adapter.failovers'" "t = t.replace('permission: adapter.failover\n', 'permission: adapter.failovers\n', 1); v = v.replace('adapter.failover\n', 'adapter.failovers\n', 1)"
probe lookalike-case "transport failoverAdapter: (c) permission 'Adapter.failover'" "t = t.replace('permission: adapter.failover\n', 'permission: Adapter.failover\n', 1); v = v.replace('adapter.failover\n', 'Adapter.failover\n', 1)"
probe key-on-other-operation "transport testConnection: (b) x-operation permission is 'adapter.failover'" "i = t.index('operationId: testConnection'); j = t.index('permission: adapter.configure', i); t = t[:j] + 'permission: adapter.failover' + t[j + len('permission: adapter.configure'):]"
probe kind-caller "transport rotateCredential: (b) x-operation kind is 'CALLER'" "t = t.replace('        kind: PERMISSION\n        permission: ap-credential.manage\n', '        kind: CALLER\n        caller: WORKLOAD\n', 1)"
probe role-property "transport failoverAdapter: (b) x-operation has a role property" "t = t.replace('        permission: adapter.failover\n', '        permission: adapter.failover\n        role: integration.engineer\n', 1)"
probe row-removed "transport failoverAdapter: (d) x-operation carries a permission and the operation has no row" "v = v.replace('transport\tfailoverAdapter\tadapter.failover\n', '', 1)"
probe row-unknown-operation "transport noSuchOperation: (a) 0 operations" "v += 'transport\tnoSuchOperation\tadapter.configure\n'"
probe row-other-directory "ingestion rotateCredential: (a) 0 operations" "v += 'ingestion\trotateCredential\tap-credential.manage\n'"
probe duplicate-row "operation-permissions.tsv: line @LAST@ is a duplicate row for transport rotateCredential" "v += 'transport\trotateCredential\tap-credential.manage\n'"
probe header-changed "operation-permissions.tsv: the header line must be directory	operationId	permission" "v = v.replace('directory\toperationId\tpermission', 'directory\toperation\tpermission', 1)"
probe row-width "operation-permissions.tsv: line 2 has 2 fields, expected 3" "v = v.replace('transport\trotateCredential\tap-credential.manage', 'transport\trotateCredential', 1)"
probe no-data-row "operation-permissions.tsv: the table has no data row" "v = 'directory\toperationId\tpermission\n'"
probe permission-not-in-catalogue "(c) permission 'adapter.nothing'" "t = t.replace('permission: adapter.failover\n', 'permission: adapter.nothing\n', 1); v = v.replace('adapter.failover\n', 'adapter.nothing\n', 1)"
probe covered-directory-last-row-removed "service-runtime rebuildConsumer: (d) x-operation carries a permission and the operation has no row" "v = v.replace('service-runtime\trebuildConsumer\tconsumer.rebuild\n', '', 1)"
probe row-uncovered-directory "aggregation: (f)" "v += 'aggregation\tlistAggregationIntake\tsubmission.view-status\n'"

# Machine route key cover of rule (d) (INV-AC-29610): the positive case is one machine-keyed operation without a table
# row, added to the sandbox transport contract, with its machine row added to the sandbox route table.
COVER="
def one(s, old, new):
    assert s.count(old) == 1, 'not exactly one: ' + repr(old)
    return s.replace(old, new)
OP = '  /v1/probe-cover:\n    post:\n      operationId: probeCover\n      x-principal: filing-workflow\n      x-operation:\n        kind: PERMISSION\n        permission: machine.probe.write\n'
ROW = 'post\t/v1/probe-cover\tmachine.probe.write\t-\tmachine\n'
t = one(t, '\npaths:\n', '\npaths:\n' + OP)
r += ROW
base = (t, r)
"
D="transport probeCover: (d) x-operation carries a permission and the operation has no row"
ac=INV-AC-29610
cover_probe() { # name, expected fragment, python code changing one thing of the positive case
  probe "$1" "$2" "$COVER
$3
assert (t, r) != base, 'the case does not differ from the positive case'"
}

fresh cover-positive
if ! mutate cover-positive "$COVER"; then echo "gst-ci: FAIL — INV-AC-29610 case 'cover-positive' could not be built"; failed=1
else
  out=$(python3 spectral/check-operation-permissions.py "$TMP/cover-positive" 2>&1); rc=$?
  if [ $rc -ne 0 ] || [ "$out" != "operation-permissions-check: $rows rows" ]; then
    echo "gst-ci: FAIL — INV-AC-29610 cover-positive: exit $rc, '$out'"; failed=1
  else echo "gst-ci: INV-AC-29610 cover-positive passed as expected ($out)"; fi
fi

cover_probe cover-no-route-row "$D" "r = one(r, ROW, '')"
cover_probe cover-decided-by-person "$D" "r = one(r, ROW, ROW.replace('\tmachine\n', '\tperson\n'))"
cover_probe cover-decided-by-case "$D" "r = one(r, ROW, ROW.replace('\tmachine\n', '\tMachine\n'))"
cover_probe cover-permission-longer "$D" "r = one(r, ROW, ROW.replace('machine.probe.write', 'machine.probe.writes'))"
cover_probe cover-path-longer "$D" "r = one(r, ROW, ROW.replace('/v1/probe-cover', '/v1/probe-covers'))"
cover_probe cover-other-method "$D" "r = one(r, ROW, ROW.replace('post\t', 'put\t'))"
cover_probe cover-no-kind "$D" "t = one(t, OP, OP.replace('        kind: PERMISSION\n', ''))"
cover_probe cover-role-property "$D" "t = one(t, OP, OP + '        role: filing-workflow\n')"
cover_probe cover-no-x-principal "$D" "t = one(t, OP, OP.replace('      x-principal: filing-workflow\n', ''))"
cover_probe cover-header-changed "route-scopes/machine-route-keys.tsv: (d) the header line must be method" "r = one(r, '\tdecided_by\n', '\tdecider\n')"
cover_probe cover-row-width "route-scopes/machine-route-keys.tsv: (d) line 2 has 4 fields, expected 5" "r = one(r, 'post\t/v1/aggregates\tmachine.ingestion.channels.write\tmachine.certification.ingest\tmachine\n', 'post\t/v1/aggregates\tmachine.ingestion.channels.write\tmachine\n')"
# no trimming: a cell with a trailing space or carriage return is another value
cover_probe cover-decided-by-space "$D" "r = one(r, ROW, ROW.replace('\tmachine\n', '\tmachine \n'))"
cover_probe cover-decided-by-cr "$D" "r = one(r, ROW, ROW.replace('\tmachine\n', '\tmachine\r\n'))"

fresh cover-table-removed
if ! mutate cover-table-removed "$COVER" || ! rm "$TMP/cover-table-removed/route-scopes/machine-route-keys.tsv"; then
  echo "gst-ci: FAIL — INV-AC-29610 probe 'cover-table-removed' could not be built"; failed=1
else
  out=$(python3 spectral/check-operation-permissions.py "$TMP/cover-table-removed" 2>&1); rc=$?
  want="route-scopes/machine-route-keys.tsv: (d) unreadable"
  if [ $rc -ne 1 ]; then echo "gst-ci: FAIL — INV-AC-29610 probe 'cover-table-removed' exited $rc, expected 1"; failed=1
  else case "$out" in *"$want"*) echo "gst-ci: INV-AC-29610 probe 'cover-table-removed' failed as expected ($want)";;
       *) echo "gst-ci: FAIL — INV-AC-29610 probe 'cover-table-removed' failed, but not with '$want':"; echo "$out"; failed=1;; esac; fi
fi

[ "$failed" -eq 0 ] && echo "gst-ci: INV-AC-18673 check-operation-permissions.py self-test passed."
exit $failed
