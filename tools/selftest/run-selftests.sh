#!/usr/bin/env bash
# tlobject self-test runner (no JUnit: each *SelfTest class is a main() with exit code 1 on failure).
#
# Usage:
#   tools/selftest/run-selftests.sh                 # --tag fast (all modules)
#   tools/selftest/run-selftests.sh --tag full      # every *SelfTest (incl. needs-browser/needs-python)
#   tools/selftest/run-selftests.sh --module aiagent/common --module core
#   tools/selftest/run-selftests.sh --filter Workflow
#   tools/selftest/run-selftests.sh --list
#
# Env:
#   MVN=/path/to/mvn   JAVA_HOME=...   (defaults: PATH mvn, else /d/maven/bin/mvn on Windows Git Bash)
#
# Report: target/selftest-report.txt   Exit code: 0 all passed, 1 any failure/timeout, 2 usage error.
set -u

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
cd "$ROOT"

TAG="fast"
FILTER=""
TIMEOUT=120
MODULES=""
LIST=0
REBUILD=0
VERBOSE=0

usage() {
  sed -n '2,15p' "$0" | sed 's/^# \{0,1\}//'
}

while [ $# -gt 0 ]; do
  case "$1" in
    --module) MODULES="$MODULES ${2:-}"; shift 2;;
    --tag) TAG="${2:-fast}"; shift 2;;
    --filter) FILTER="${2:-}"; shift 2;;
    --timeout) TIMEOUT="${2:-120}"; shift 2;;
    --list) LIST=1; shift;;
    --rebuild-cp) REBUILD=1; shift;;
    -v|--verbose) VERBOSE=1; shift;;
    -h|--help) usage; exit 0;;
    *) echo "unknown option: $1 (use --help)" >&2; exit 2;;
  esac
done

MVN="${MVN:-}"
if [ -z "$MVN" ]; then
  if command -v mvn >/dev/null 2>&1; then
    MVN=mvn
  elif [ -x /d/maven/bin/mvn ]; then
    MVN=/d/maven/bin/mvn
  else
    echo "mvn not found in PATH (set MVN=/path/to/mvn)" >&2
    exit 2
  fi
fi

case "$(uname -s 2>/dev/null)" in
  MINGW*|MSYS*|CYGWIN*) SEP=';' ;;
  *) SEP=':' ;;
esac

TAGS_FILE="$SCRIPT_DIR/categories.txt"
REPORT="$ROOT/target/selftest-report.txt"

# ---- discover modules with *SelfTest.java under src/test/java ----
ALL_MODULES=""
for pom in $(find . -maxdepth 3 -name pom.xml -not -path '*/target/*' -not -path './.git/*' | sort); do
  d="$(dirname "$pom")"
  d="${d#./}"
  if find "$d/src/test/java" -name '*SelfTest.java' 2>/dev/null | grep -q .; then
    ALL_MODULES="$ALL_MODULES $d"
  fi
done

if [ -n "$MODULES" ]; then
  SELECTED=""
  for m in $MODULES; do
    m="${m#./}"; m="${m%/}"
    found=0
    for a in $ALL_MODULES; do
      if [ "$a" = "$m" ]; then SELECTED="$SELECTED $a"; found=1; fi
    done
    if [ "$found" = "0" ]; then echo "module not found or has no SelfTest: $m" >&2; exit 2; fi
  done
else
  SELECTED="$ALL_MODULES"
fi

# ---- category tags: "<tag> <regex>" lines ----
has_nonfast_tag() {
  local fqcn="$1"
  [ -f "$TAGS_FILE" ] || return 1
  while read -r t pat; do
    case "$t" in ''|'#'*) continue;; esac
    [ -z "${pat:-}" ] && continue
    if printf '%s' "$fqcn" | grep -Eq "$pat"; then
      if [ "$t" != "fast" ]; then return 0; fi
    fi
  done < "$TAGS_FILE"
  return 1
}

tag_matches() {
  local fqcn="$1" want="$2"
  [ -f "$TAGS_FILE" ] || return 1
  while read -r t pat; do
    case "$t" in ''|'#'*) continue;; esac
    [ -z "${pat:-}" ] && continue
    if [ "$t" = "$want" ] && printf '%s' "$fqcn" | grep -Eq "$pat"; then return 0; fi
  done < "$TAGS_FILE"
  return 1
}

# ---- classpath for a module (deps via mvn dependency:build-classpath, cached) ----
build_deps_cp() {
  local mod="$1"
  local cpfile="$mod/target/selftest-cp.txt"
  local pom="$mod/pom.xml"
  local need=0
  if [ ! -s "$cpfile" ]; then need=1; fi
  if [ "$need" = "0" ] && [ "$pom" -nt "$cpfile" ]; then need=1; fi
  if [ "$need" = "1" ] || [ "$REBUILD" = "1" ]; then
    "$MVN" -q -pl "$mod" dependency:build-classpath -Dmdep.outputFile=target/selftest-cp.txt >/dev/null 2>&1 || true
  fi
  if [ -s "$cpfile" ]; then cat "$cpfile"; fi
}

classpath_for() {
  local mod="$1"
  local deps
  deps="$(build_deps_cp "$mod")"
  local cp="$mod/target/test-classes"
  for a in $ALL_MODULES; do
    if [ -d "$a/target/classes" ]; then cp="$cp$SEP$a/target/classes"; fi
  done
  if [ -n "$deps" ]; then cp="$cp$SEP$deps"; fi
  printf '%s' "$cp"
}

# ---- collect test list ----
TESTS=""
for mod in $SELECTED; do
  for f in $(find "$mod/src/test/java" -name '*SelfTest.java' 2>/dev/null | sort); do
    rel="${f#*/src/test/java/}"
    fqcn="${rel%.java}"
    fqcn="$(printf '%s' "$fqcn" | tr '/' '.')"
    if [ -n "$FILTER" ] && ! printf '%s' "$fqcn" | grep -Eq "$FILTER"; then continue; fi
    case "$TAG" in
      full) ;;
      fast) if has_nonfast_tag "$fqcn"; then continue; fi;;
      *) if ! tag_matches "$fqcn" "$TAG"; then continue; fi;;
    esac
    TESTS="$TESTS $mod|$fqcn"
  done
done

if [ "$LIST" = "1" ]; then
  for t in $TESTS; do echo "${t#*|}"; done
  exit 0
fi

# 仅真正开跑时才清空报告（--list 不能截断正在写入的 report）
mkdir -p "$ROOT/target"
: > "$REPORT"

total=0; passed=0; failed=0; timedout=0; failed_list=" "
if [ -z "${TESTS// /}" ]; then
  echo "no tests selected (tag=$TAG)" | tee -a "$REPORT"
  exit 0
fi

echo "running $(echo $TESTS | wc -w) self tests (tag=$TAG, timeout=${TIMEOUT}s, root=$ROOT)" | tee -a "$REPORT"
current_mod=""
CP=""
for entry in $TESTS; do
  mod="${entry%%|*}"
  fqcn="${entry#*|}"
  if [ "$mod" != "$current_mod" ]; then
    current_mod="$mod"
    CP="$(classpath_for "$mod")"
  fi
  total=$((total + 1))
  start=$(date +%s)
  out="$(timeout "$TIMEOUT" java -Dfile.encoding=UTF-8 -cp "$CP" "$fqcn" 2>&1)"
  code=$?
  dur=$(( $(date +%s) - start ))
  last="$(printf '%s\n' "$out" | grep -v '^[[:space:]]*$' | tail -1 | cut -c1-180)"
  if [ "$code" = "0" ]; then
    passed=$((passed + 1))
    printf '[PASS] %4ds %-72s %s\n' "$dur" "$fqcn" "$last" | tee -a "$REPORT"
  elif [ "$code" = "124" ]; then
    timedout=$((timedout + 1)); failed=$((failed + 1))
    failed_list="$failed_list$fqcn "
    printf '[TIMEOUT] %3ds %-69s %s\n' "$dur" "$fqcn" "$last" | tee -a "$REPORT"
    printf '%s\n' "$out" | tail -20 | sed 's/^/    | /' >> "$REPORT"
  else
    failed=$((failed + 1))
    failed_list="$failed_list$fqcn "
    printf '[FAIL] %4ds %-72s %s\n' "$dur" "$fqcn" "$last" | tee -a "$REPORT"
    printf '%s\n' "$out" | tail -20 | sed 's/^/    | /' >> "$REPORT"
  fi
done

echo "------------------------------------------------------------" | tee -a "$REPORT"
echo "selftest summary: total=$total passed=$passed failed=$failed timeout=$timedout (tag=$TAG)" | tee -a "$REPORT"
if [ "$failed" != "0" ]; then
  echo "failed:$failed_list" | tee -a "$REPORT"
  exit 1
fi
exit 0
