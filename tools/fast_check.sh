#!/usr/bin/env sh
# Stage A fast-check: the whole C++ gate suite at reduced depth plus the golden
# replay, in one or two seconds. Never a substitute for the full gate — CI runs
# ./tools/run_cpp_tests.sh (full) and then this, so drift on either side shows.
#
#   ./tools/fast_check.sh        # 1,000 steps, 2 runs, golden replay
#   ./tools/fast_check.sh -v     # same, with per-cue scores
exec "$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)/run_cpp_tests.sh" --fast "$@"
