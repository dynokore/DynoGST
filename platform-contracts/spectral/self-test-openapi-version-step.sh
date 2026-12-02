#!/usr/bin/env sh
# spectral/self-test-openapi-version-step.sh - INV-T-31744 (lesson P20): proves check-openapi-version-step.py fires,
# on a throwaway git repository written here from the script text and removed by the trap. Every case compares the
# exit code by equality; a failing case also checks the finding text and the document path.
set -u
cd "$(dirname "$0")"
CHECK="$PWD/check-openapi-version-step.py"
failed=0
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
R="$T/repo"

doc() { # version, description -> an openapi document
  printf 'openapi: 3.1.0\ninfo:\n  title: t\n  version: "%s"\n  description: %s\npaths: {}\n' "$1" "$2"
}
mkrepo() { # svc version, other version
  rm -rf "$R"; mkdir -p "$R/svc" "$R/other"
  doc "$1" base > "$R/svc/openapi.yaml"; doc "$2" base > "$R/other/openapi.yaml"
  git -C "$R" init -q && git -C "$R" config user.email t@t && git -C "$R" config user.name t
  git -C "$R" add -A && git -C "$R" commit -q -m base
  BASE=$(git -C "$R" rev-parse HEAD)
}
run() { # name, expected rc, finding text (or empty), path text, --base value ('-' = flag absent)
  if [ "$5" = "-" ]; then out=$(python3 "$CHECK" "$R" 2>&1); rc=$?
  else out=$(python3 "$CHECK" --base "$5" "$R" 2>&1); rc=$?; fi
  if [ "$rc" != "$2" ]; then echo "gst-ci: FAIL - '$1' exited $rc, expected $2:"; echo "$out"; failed=1; return; fi
  if [ -n "$3" ]; then
    case "$out" in *"openapi-version-step FAIL - "*"$4"*"$3"*) ;; *"openapi-version-step FAIL - "*"$3"*"$4"*) ;;
      *) echo "gst-ci: FAIL - '$1' lacks '$3' / '$4':"; echo "$out"; failed=1; return;; esac
  fi
  echo "gst-ci: ok '$1'"
}
head_doc() { # path, version, description (default changed)
  mkdir -p "$(dirname "$R/$1")"; doc "$2" "${3:-changed}" > "$R/$1"
}
case_ok() { # name, then the head edit is done by the caller beforehand
  run "$1" 0 "" "" "$BASE"
}
NAB="is not above the base value"
NSV="is not MAJOR.MINOR.PATCH"

mkrepo 1.26.2 1.4.0; case_ok "head equal to base"
mkrepo 1.26.2 1.4.0; head_doc svc/openapi.yaml 1.27.0; case_ok "minor step"
mkrepo 1.26.2 1.4.0; head_doc svc/openapi.yaml 1.26.3; case_ok "patch step"
mkrepo 1.26.2 1.4.0; head_doc svc/openapi.yaml 2.0.0; case_ok "major step"
mkrepo 1.9.0 1.4.0; head_doc svc/openapi.yaml 1.10.0; case_ok "1.9.0 to 1.10.0 (text look-alike)"
mkrepo 1.26.2 1.4.0; head_doc new/openapi.yaml 0.0.1; case_ok "document new at head"
for p in svc/nested/openapi.yaml svc/openapi.yaml.bak svc/asyncapi.yaml svc/other.yaml; do
  mkrepo 1.26.2 1.4.0
  mkdir -p "$(dirname "$R/$p")"; doc 1.26.2 base > "$R/$p"; git -C "$R" add -A; git -C "$R" commit -q -m b2; BASE=$(git -C "$R" rev-parse HEAD)
  doc 1.26.2 changed > "$R/$p"; case_ok "not compared: $p"
done

fail_case() { # name, base svc version, head version, text (head description changed)
  mkrepo "$2" 1.4.0; head_doc svc/openapi.yaml "$3"; run "$1" 1 "$NAB" "svc/openapi.yaml" "$BASE"
}
fail_case "kept 1.26.2" 1.26.2 1.26.2
fail_case "lowered patch 1.26.1" 1.26.2 1.26.1
fail_case "lowered minor 1.25.9" 1.26.2 1.25.9
fail_case "1.10.0 to 1.9.0" 1.10.0 1.9.0
mkrepo 1.26.2 1.4.0; sed -i 's/1.26.2/1.26.1/' "$R/svc/openapi.yaml"; run "version-only lowered" 1 "$NAB" "svc/openapi.yaml" "$BASE"

for v in '"1.27"' '"1.27.0-rc.1"' '"01.27.0"' '1.27'; do
  mkrepo 1.26.2 1.4.0; doc X changed | sed "s/version: \"X\"/version: $v/" > "$R/svc/openapi.yaml"
  run "head version $v" 1 "info.version of head $NSV" "svc/openapi.yaml" "$BASE"
done
mkrepo 1.26 1.4.0; head_doc svc/openapi.yaml 1.27.0
run "base version 1.26" 1 "info.version of base $NSV" "svc/openapi.yaml" "$BASE"
mkrepo 1.26.2 1.4.0; printf 'openapi: 3.1.0\ninfo:\n  title: t\npaths: {}\n' > "$R/svc/openapi.yaml"
run "head without info.version" 1 "info.version is missing" "svc/openapi.yaml" "$BASE"
mkrepo 1.26.2 1.4.0; printf 'a: [unclosed\n  b: : :\n' > "$R/svc/openapi.yaml"
run "head not YAML" 1 "cannot be parsed" "svc/openapi.yaml" "$BASE"
mkrepo 1.26.2 1.4.0; rm "$R/svc/openapi.yaml"
run "absent at head" 1 "is absent at head" "svc/openapi.yaml" "$BASE"
mkrepo 1.26.2 1.4.0; head_doc svc/openapi.yaml 1.27.0; head_doc other/openapi.yaml 1.4.0
run "two documents, second kept" 1 "$NAB" "other/openapi.yaml" "$BASE"
n=$(python3 "$CHECK" --base "$BASE" "$R" 2>&1 | grep -c 'openapi-version-step FAIL - ')
[ "$n" = 1 ] || { echo "gst-ci: FAIL - two documents: $n findings, expected 1"; failed=1; }
case "$(python3 "$CHECK" --base "$BASE" "$R" 2>&1)" in *"svc/openapi.yaml"*) echo "gst-ci: FAIL - stepped document named"; failed=1;; esac

mkrepo 1.26.2 1.4.0; head_doc svc/openapi.yaml 1.27.0
TREE=$(git -C "$R" rev-parse "$BASE^{tree}")
BLOB=$(git -C "$R" rev-parse "$BASE:svc/openapi.yaml")
run "--base empty" 1 "--base needs a commit sha" "" ""
run "--base missing" 1 "--base needs a commit sha" "" "-"
run "--base all zero" 1 "is not a commit of the repository" "" 0000000000000000000000000000000000000000
run "--base a tree" 1 "is not a commit of the repository" "" "$TREE"
run "--base a blob" 1 "is not a commit of the repository" "" "$BLOB"
mkrepo 1.26.2 1.4.0; git -C "$R" rm -q -r svc other; git -C "$R" commit -q -m empty; echo x > "$R/readme"; git -C "$R" add -A; git -C "$R" commit -q -m r
run "base without any openapi.yaml" 1 "holds no <dir>/openapi.yaml" "" "$(git -C "$R" rev-parse HEAD)"
# last line of a success
mkrepo 1.26.2 1.4.0; head_doc svc/openapi.yaml 1.27.0
last=$(python3 "$CHECK" --base "$BASE" "$R" 2>&1 | tail -n 1)
[ "$last" = "gst-ci: openapi-version-step ok - compared 2 documents, 1 changed" ] || { echo "gst-ci: FAIL - last line '$last'"; failed=1; }

if [ $failed -ne 0 ]; then echo "gst-ci: self-test-openapi-version-step FAILED"; exit 1; fi
echo "gst-ci: self-test-openapi-version-step passed"
