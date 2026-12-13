#!/usr/bin/env sh
# Kaya QA gate tests for the C++17 SNN/HDC core. No Android needed.
#
#   ./tools/run_cpp_tests.sh          # build + run every gate
#   ./tools/run_cpp_tests.sh -v       # also print each cue's raw score
#
# Uses g++ (Ubuntu / CI), then clang++, then a zig cc/c++ shim if neither is
# installed. Exit code 0 means all gates passed.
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
  "$ROOT/app/src/main/cpp/snn_core.cpp"

"$OUT/snn_gate" "$@"
