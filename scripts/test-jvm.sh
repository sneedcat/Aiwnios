#!/usr/bin/env bash
# Run the JVM desktop through the shared GUI workload harness.
# Usage: scripts/test-jvm.sh [shell|collision|talons|varoom|tinkwanios ...]
# AIWN_JVM_JAR uses an existing JAR; otherwise build the desktop JAR with Bazel.
# AIWN_TEST_OUT selects the parent directory for a fresh run's artifacts.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
if [[ ${1:-} == -h || ${1:-} == --help ]]; then
  sed -n '2,5p' "$0" | sed 's/^# //'
  exit 0
fi
CASES=()
PROMPT=false
if (( $# == 0 )); then PROMPT=true; fi
for name; do
  case "$name" in
    tinkwanios) PROMPT=true;;
    shell|collision|talons|varoom) CASES+=(--case "$name");;
    *) printf 'Unknown JVM workload: %s\n' "$name" >&2; exit 2;;
  esac
done
JAR=${AIWN_JVM_JAR:-}
if [[ -z "$JAR" ]]; then
  # shellcheck source=scripts/_bazel_common.sh
  source "$ROOT/scripts/_bazel_common.sh"
  (cd "$ROOT" && aiwn_bazel build //:aiwnios_jvm_jar)
  JAR="$ROOT/bazel-bin/runtime/jvm/AiwniosGraphics.jar"
fi
if [[ ! -f "$JAR" ]]; then
  printf 'Missing JVM JAR: %s\n' "$JAR" >&2
  exit 1
fi
OUT_BASE=${AIWN_TEST_OUT:-${TMPDIR:-/tmp}}
mkdir -p "$OUT_BASE"
OUT=$(mktemp -d "$OUT_BASE/gui-workloads-JVM.XXXXXX")
if [[ "$PROMPT" == true ]]; then
  # The headless prompt supports the language features without the desktop
  # DocNew context required by the original ClassRep demo.
  if [[ "$JAR" != /* ]]; then JAR="$PWD/$JAR"; fi
  python3 "$ROOT/tests/jvm_prompt.py" prepare --jar "$JAR" --work "$OUT/prompt"
  python3 "$ROOT/tests/jvm_prompt.py" run --work "$OUT/prompt" --drive "$OUT/prompt" \
    "$ROOT/tests/compat/TinkPrompt.HC" | tee "$OUT/prompt.log"
  printf '\n'
  [[ $(< "$OUT/prompt.log") == TINKWANIOS_PROMPT_PASS ]]
  if (( $# && ! ${#CASES[@]} )); then exit 0; fi
fi
printf 'JVM GUI results: %s\n' "$OUT"
exec python3 -B "$ROOT/tests/workload/run.py" --jar "$JAR" --out "$OUT" "${CASES[@]}"
