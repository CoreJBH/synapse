#!/usr/bin/env sh
# Kaya QA gate tests for the C++17 core. No Android needed.
#
#   ./tools/run_cpp_tests.sh          # build + run every gate
#   ./tools/run_cpp_tests.sh -v       # also print each cue's raw score
#
# Three binaries:
#   snn_gate  — Stage 0 SNN/HDC + Kaya 5 gates, now including the Engine-level
#               Stage 1 integration/ablation/persistence gates and the Stage 2
#               buffer-isolation gate.
#   hdc_gate  — Stage 1 LifeHD 2-tier HDC memory: novelty, consolidation, LRU
#               eviction (WM and LTM), persistence, determinism, zero heap.
#   res_gate  — Stage 2 LSM reservoir (Kaya's five Stage 2 gates): determinism,
#               scalar/vector parity, firing rate, order separation, rho/E-I,
#               38352..38400 buffer isolation, zero heap.
#   autorun_gate — Auto Run's own Stage 1 recall stage: before / after / reload /
#               unrelated, from a clean engine and from a dirty one.
#
# Uses g++ (Ubuntu / CI), then clang++, then a zig cc/c++ shim if neither is
# installed. Exit code 0 means all gates in both binaries passed.
set -eu

ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
OUT="$ROOT/build/cpp"
mkdir -p "$OUT"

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
# shellcheck disable=SC2086
$CXX -std=c++17 -O2 -Wall -Wextra -I "$ROOT/app/src/main/cpp" \
  -o "$OUT/snn_gate" \
  "$ROOT/native-tests/snn_qa_gate_test.cpp" \
  "$ROOT/app/src/main/cpp/snn_core.cpp" \
  "$ROOT/app/src/main/cpp/hdc_memory.cpp" \
  "$ROOT/app/src/main/cpp/reservoir.cpp"

# shellcheck disable=SC2086
$CXX -std=c++17 -O2 -Wall -Wextra -I "$ROOT/app/src/main/cpp" \
  -o "$OUT/hdc_gate" \
  "$ROOT/native-tests/hdc_memory_gate_test.cpp" \
  "$ROOT/app/src/main/cpp/hdc_memory.cpp"

# shellcheck disable=SC2086
$CXX -std=c++17 -O2 -Wall -Wextra -I "$ROOT/app/src/main/cpp" \
  -o "$OUT/res_gate" \
  "$ROOT/native-tests/reservoir_gate_test.cpp" \
  "$ROOT/app/src/main/cpp/reservoir.cpp" \
  "$ROOT/app/src/main/cpp/snn_core.cpp" \
  "$ROOT/app/src/main/cpp/hdc_memory.cpp"

# shellcheck disable=SC2086
$CXX -std=c++17 -O2 -Wall -Wextra -I "$ROOT/app/src/main/cpp" \
  -o "$OUT/autorun_gate" \
  "$ROOT/native-tests/autorun_gate_test.cpp" \
  "$ROOT/app/src/main/cpp/snn_core.cpp" \
  "$ROOT/app/src/main/cpp/hdc_memory.cpp" \
  "$ROOT/app/src/main/cpp/reservoir.cpp"

"$OUT/snn_gate" "$@"
"$OUT/hdc_gate" "$@"
"$OUT/res_gate" "$@"
"$OUT/autorun_gate" "$@"
