#!/usr/bin/env sh
# Paraphrase benchmark for the memory network (see native-tests/recall_bench.cpp).
#
#   ./tools/recall_bench.sh groups.tsv [N ...]
#
# groups.tsv: one group per line, tab separated, the first column is taught and the
# rest are asked. The numbers in HANDOFF 5v use ParaKQC (Cho et al., LREC 2020,
# CC BY-SA 4.0, github.com/warnikchow/parakqc: 1,000 groups of 10). The corpus is not
# copied into this repository; tools/parakqc_split.py writes the two halves:
#
#   git clone --depth 1 https://github.com/warnikchow/parakqc /tmp/parakqc
#   python3 tools/parakqc_split.py /tmp/parakqc/data/paraKQC_v1.txt /tmp
#   ./tools/recall_bench.sh /tmp/parakqc_test.tsv
#
# Tune on parakqc_dev.tsv only. parakqc_test.tsv is for reporting.
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
CORE="$ROOT/app/src/main/cpp"
mkdir -p "$ROOT/build/cpp"
${CXX:-g++} -std=c++17 -O2 -I "$CORE" -o "$ROOT/build/cpp/recall_bench" \
  "$ROOT/native-tests/recall_bench.cpp" "$CORE/snn_core.cpp" "$CORE/assoc_net.cpp" \
  "$CORE/hdc_memory.cpp" "$CORE/reservoir.cpp" "$CORE/accel.cpp"
exec "$ROOT/build/cpp/recall_bench" "$@"
