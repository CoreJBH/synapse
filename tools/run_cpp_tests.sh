#!/usr/bin/env sh
# Kaya QA gate tests for the C++17 core. No Android needed.
#
#   ./tools/run_cpp_tests.sh            # FULL GATE: every suite, 10,000 steps
#   ./tools/run_cpp_tests.sh -v         # full gate + each cue's raw score
#   ./tools/fast_check.sh               # FAST-CHECK: same suites, 1,000 steps + golden
#
# Stage A splits the two jobs on purpose (Kaya's criterion ③): the fast-check is
# a 1-3 s regression answer for a working session, and the full gate is what CI
# and a release run. `--fast` never replaces the full gate — build.yml runs the
# full gate and then the fast-check as an extra step, so a fast-check that has
# drifted shows up next to the gate it cannot cover.
#
# The binaries:
#   snn_gate      — Stage 0 SNN/HDC + Kaya 5 gates, the Engine-level Stage 1
#                   integration/ablation/persistence gates and the Stage 2
#                   buffer-isolation gate.
#   assoc_gate    — the event-driven memory network: against HDC on reworded
#                   questions, keeping and forgetting, the bound on work per
#                   recall, newer answers, saving and damaged files, zero heap.
#   hdc_gate      — Stage 1 LifeHD 2-tier HDC memory: novelty, consolidation,
#                   LRU eviction (WM and LTM), persistence, determinism, zero heap.
#   res_gate      — Stage 2 LSM reservoir: determinism, scalar/vector parity,
#                   firing rate, order separation, rho/E-I, buffer isolation.
#   autorun_gate  — Auto Run's own Stage 1 recall stage.
#   accel_gate    — Stage A: int8 dot kernel vs scalar reference (bit parity),
#                   whole-engine state equality and the measured cost.
#   golden_replay — Stage A: one fixed script against a recorded answer, so a
#                   regression names the hash that moved.
#   teacher_gate  — Stage B follow-up: the on-device teacher's prompt and answer
#                   shaping — the GBNF handed to llama.cpp matches the schema the
#                   Kotlin parser enforces, an oversized field is clipped without
#                   breaking UTF-8, and a truncated answer is not a verdict.
#   teacher_logprob_gate — v0.6.4: the teacher's *measurement* — a schema token is
#                   not evidence (only the `correction` value is averaged), and a
#                   token's log-probability is taken over the candidates the
#                   grammar and top-k left, not over the raw vocabulary.
#
# Uses g++ (Ubuntu / CI), then clang++, then a zig cc/c++ shim if neither is
# installed. Exit code 0 means every gate in every binary passed.
set -eu

ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
OUT="$ROOT/build/cpp"
mkdir -p "$OUT"

MODE=full
VERBOSE=
FAST_FLAG=
for arg in "$@"; do
  case "$arg" in
    --fast|--fast-check|fast-check) MODE=fast; FAST_FLAG=--fast ;;
    --full|--full-gate) MODE=full; FAST_FLAG= ;;
    -v|--verbose) VERBOSE=-v ;;
    *) echo "unknown argument: $arg" >&2; exit 2 ;;
  esac
done

if [ -n "${CXX:-}" ]; then
  :
elif command -v g++ >/dev/null 2>&1; then
  CXX=g++
elif command -v clang++ >/dev/null 2>&1; then
  CXX=clang++
elif command -v zig >/dev/null 2>&1; then
  CXX="zig c++"
else
  echo "no C++17 compiler found (need g++ or clang++)" >&2
  exit 2
fi

echo "compiler: $CXX"
echo "mode:     $MODE"

CORE="$ROOT/app/src/main/cpp"
SRC="$CORE/snn_core.cpp $CORE/assoc_net.cpp $CORE/hdc_memory.cpp $CORE/reservoir.cpp $CORE/accel.cpp"

# build <binary> <test source>... — one compile, quiet unless it fails.
build() {
  name=$1
  shift
  # shellcheck disable=SC2086
  $CXX -std=c++17 -O2 -Wall -Wextra -I "$CORE" -o "$OUT/$name" "$@"
}

now_ms() {
  # `date +%s%N` is GNU; fall back to seconds if a shell/OS lacks %N.
  ns=$(date +%s%N 2>/dev/null || echo "")
  case "$ns" in
    *N*|"") echo 0 ;;
    *) echo $((ns / 1000000)) ;;
  esac
}

build snn_gate "$ROOT/native-tests/snn_qa_gate_test.cpp" $SRC
build assoc_gate "$ROOT/native-tests/assoc_gate_test.cpp" $SRC
build hdc_gate "$ROOT/native-tests/hdc_memory_gate_test.cpp" $CORE/hdc_memory.cpp $CORE/accel.cpp
build res_gate "$ROOT/native-tests/reservoir_gate_test.cpp" $SRC
build autorun_gate "$ROOT/native-tests/autorun_gate_test.cpp" $SRC
build accel_gate "$ROOT/native-tests/accel_gate_test.cpp" $SRC
build golden_replay "$ROOT/native-tests/golden_replay_test.cpp" $SRC
# The teacher's shaping is pure C++ (no llama.cpp, no JNI), so the phone's
# prompt builder is the one this gate compiles.
build teacher_gate "$ROOT/native-tests/teacher_prompt_test.cpp" "$CORE/teacher_prompt.cpp"
# Same trick for the measurement side (v0.6.4): the classifier and the post-mask
# log-probability are pure C++17, so the phone's numbers are the tested ones.
build teacher_logprob_gate "$ROOT/native-tests/teacher_logprob_gate_test.cpp" "$CORE/teacher_logprob.cpp"

run() {
  name=$1
  shift
  start=$(now_ms)
  # shellcheck disable=SC2086
  "$OUT/$name" $FAST_FLAG $VERBOSE "$@"
  end=$(now_ms)
  if [ "$start" -gt 0 ] && [ "$end" -gt 0 ]; then
    echo "  ($name: $((end - start)) ms)"
  fi
}

run snn_gate
run assoc_gate
run hdc_gate
run res_gate
run autorun_gate
run accel_gate
run golden_replay
run teacher_gate
run teacher_logprob_gate

echo
echo "========================================================="
if [ "$MODE" = fast ]; then
  echo "FAST-CHECK PASSED (not a substitute for the full gate: run ./tools/run_cpp_tests.sh)"
else
  echo "FULL GATE PASSED"
fi
