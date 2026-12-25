// Synapse Stage A — golden replay: one fixed script, one recorded answer.
//
//   g++ -std=c++17 -O2 -I app/src/main/cpp -o golden_replay \
//       native-tests/golden_replay_test.cpp \
//       app/src/main/cpp/snn_core.cpp app/src/main/cpp/assoc_net.cpp app/src/main/cpp/hdc_memory.cpp \
//       app/src/main/cpp/reservoir.cpp app/src/main/cpp/accel.cpp
//   ./golden_replay                 # compare against native-tests/golden/replay_v046.txt
//   ./golden_replay --record        # rewrite that file (only after a deliberate change)
//
// Why it exists: the full gate proves everything but takes seconds, and the
// fast-check has to answer "did anything move?" in one or two. This binary runs
// one short, fully deterministic script through Stage 0/1/2 and prints the
// hashes and counters that pin it. `tools/run_cpp_tests.sh --fast` runs it on
// every pass; the full gate runs it too, so a stale golden file cannot hide.
//
// A mismatch is not automatically a bug — a deliberate arithmetic change also
// moves the golden. The rule is: record the new file in the same commit that
// changes the arithmetic, and say why in HANDOFF.md. Acceleration must never be
// the reason: NEON and scalar produce the same bits (accel_gate proves it).

#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <cstdint>

#include "accel.h"
#include "hdc_memory.h"
#include "reservoir.h"
#include "snn_core.h"

using namespace synapse;

namespace {

constexpr const char* kGoldenPath = "native-tests/golden/replay_v046.txt";

struct Replay {
  uint64_t engineHash;
  uint64_t hdcHash;
  uint64_t resHash;
  int64_t snnWeightSum;
  int64_t resWeightSum;
  int lastSerial;
  int lastScore;
  int hdcTier;
  int hdcTag;
  int64_t ltp;
  int64_t ltd;
  int memoryCount;
  int hdcWmUsed;
  int hdcLtmUsed;
  int recallAfter;  // cues that recall the taught memory (of 10)
  int kernelId;     // 0 scalar-only build, 1 vector build (informational)
};

// The one script. It touches every stage: STDP + HDC remember (teach x3), the
// reservoir driven by a stimulus, one read-only HDC query and ten recalls.
Replay run() {
  static Engine e;
  const QaCase& c = qaCase();
  e.init(kSeedDefault);
  for (int i = 0; i < 3; ++i) e.teach(c.taught);
  e.setStimulus(c.cues[0]);
  e.step(200);
  e.recall(c.cues[1]);
  int hits = 0;
  for (int i = 0; i < 10; ++i) {
    e.recall(c.cues[i]);
    if (e.lastRecallSerial() > 0) ++hits;
  }
  Replay r;
  r.engineHash = e.stateHash();
  r.hdcHash = e.hdcMemory().stateHash();
  r.resHash = e.reservoir().stateHash();
  int64_t snnSum = 0;
  for (int pre = 0; pre < kL0; ++pre)
    for (int post = 0; post < kL1; ++post) snnSum += e.weight(pre, post);
  int64_t resSum = 0;
  for (int s = 0; s < kResSynapses; ++s) resSum += e.reservoir().weightAt(s);
  r.snnWeightSum = snnSum;
  r.resWeightSum = resSum;
  r.lastSerial = e.lastRecallSerial();
  r.lastScore = e.lastRecallScorePpm();
  r.hdcTier = e.hdcMatchTier();
  r.hdcTag = e.hdcMatchTag();
  r.ltp = e.ltpCount();
  r.ltd = e.ltdCount();
  r.memoryCount = e.memoryCount();
  r.hdcWmUsed = e.hdcWmUsed();
  r.hdcLtmUsed = e.hdcLtmUsed();
  r.recallAfter = hits;
  r.kernelId = 1;
  return r;
}

int writeGolden(const Replay& r, const char* path) {
  FILE* f = std::fopen(path, "w");
  if (!f) {
    std::printf("  [FAIL] cannot open %s for writing\n", path);
    return 1;
  }
  std::fprintf(f, "# Synapse Stage A golden replay — regenerated only with an intentional\n");
  std::fprintf(f, "# arithmetic change; the commit that changes the arithmetic rewrites it.\n");
  std::fprintf(f, "format=1\n");
  std::fprintf(f,
               "script=teach(taught)x3 -> setStimulus(cue0) -> step(200) -> recall(cue1) -> "
               "recall(cue0..cue9)\n");
  std::fprintf(f, "seed=%d\n", kSeedDefault);
  std::fprintf(f, "engine_state_hash=%016llx\n", (unsigned long long)r.engineHash);
  std::fprintf(f, "hdc_state_hash=%016llx\n", (unsigned long long)r.hdcHash);
  std::fprintf(f, "reservoir_state_hash=%016llx\n", (unsigned long long)r.resHash);
  std::fprintf(f, "snn_weight_sum=%lld\n", (long long)r.snnWeightSum);
  std::fprintf(f, "reservoir_weight_sum=%lld\n", (long long)r.resWeightSum);
  std::fprintf(f, "last_recall_serial=%d\n", r.lastSerial);
  std::fprintf(f, "last_recall_score_ppm=%d\n", r.lastScore);
  std::fprintf(f, "hdc_match_tier=%d\n", r.hdcTier);
  std::fprintf(f, "hdc_match_tag=%d\n", r.hdcTag);
  std::fprintf(f, "ltp=%lld\n", (long long)r.ltp);
  std::fprintf(f, "ltd=%lld\n", (long long)r.ltd);
  std::fprintf(f, "memory_count=%d\n", r.memoryCount);
  std::fprintf(f, "hdc_wm_used=%d\n", r.hdcWmUsed);
  std::fprintf(f, "hdc_ltm_used=%d\n", r.hdcLtmUsed);
  std::fprintf(f, "recall_after=%d/10\n", r.recallAfter);
  std::fclose(f);
  std::printf("  recorded %s\n", path);
  return 0;
}

}  // namespace

int main(int argc, char** argv) {
  bool record = false;
  for (int i = 1; i < argc; ++i) {
    if (std::strcmp(argv[i], "--record") == 0) record = true;
  }
  std::printf("Synapse Stage A golden replay — seed %d, kernel %s\n", kSeedDefault,
              accel::buildName());
  std::printf("=========================================================\n");

  const Replay r = run();
  std::printf("       engine %016llx  hdc %016llx  res %016llx\n",
              (unsigned long long)r.engineHash, (unsigned long long)r.hdcHash,
              (unsigned long long)r.resHash);
  std::printf("       snn wsum %lld  res wsum %lld  recall %d/10  ltp %lld  ltd %lld\n",
              (long long)r.snnWeightSum, (long long)r.resWeightSum, r.recallAfter,
              (long long)r.ltp, (long long)r.ltd);

  if (record) return writeGolden(r, kGoldenPath);

  // ---- compare, field by field, so a failure names the field that moved ----
  FILE* f = std::fopen(kGoldenPath, "r");
  if (!f) {
    std::printf("  [FAIL] golden file missing: %s (record one with --record)\n", kGoldenPath);
    return 1;
  }
  char line[512];
  int checked = 0;
  int bad = 0;
  char wantEngine[64] = {0}, wantHdc[64] = {0}, wantRes[64] = {0};
  char wantSnn[64] = {0}, wantResW[64] = {0};
  int wantSerial = 0, wantScore = 0, wantTier = 0, wantTag = 0;
  long long wantLtp = 0, wantLtd = 0;
  int wantMem = 0, wantWm = 0, wantLtm = 0, wantRecall = 0;
  while (std::fgets(line, sizeof(line), f)) {
    if (line[0] == '#' || line[0] == '\n') continue;
    char key[96] = {0};
    char value[256] = {0};
    if (std::sscanf(line, "%95[^=]=%255[^\n]", key, value) != 2) continue;
    if (std::strcmp(key, "engine_state_hash") == 0) std::snprintf(wantEngine, sizeof(wantEngine), "%s", value);
    else if (std::strcmp(key, "hdc_state_hash") == 0) std::snprintf(wantHdc, sizeof(wantHdc), "%s", value);
    else if (std::strcmp(key, "reservoir_state_hash") == 0) std::snprintf(wantRes, sizeof(wantRes), "%s", value);
    else if (std::strcmp(key, "snn_weight_sum") == 0) std::snprintf(wantSnn, sizeof(wantSnn), "%s", value);
    else if (std::strcmp(key, "reservoir_weight_sum") == 0) std::snprintf(wantResW, sizeof(wantResW), "%s", value);
    else if (std::strcmp(key, "last_recall_serial") == 0) wantSerial = std::atoi(value);
    else if (std::strcmp(key, "last_recall_score_ppm") == 0) wantScore = std::atoi(value);
    else if (std::strcmp(key, "hdc_match_tier") == 0) wantTier = std::atoi(value);
    else if (std::strcmp(key, "hdc_match_tag") == 0) wantTag = std::atoi(value);
    else if (std::strcmp(key, "ltp") == 0) wantLtp = std::strtoll(value, nullptr, 10);
    else if (std::strcmp(key, "ltd") == 0) wantLtd = std::strtoll(value, nullptr, 10);
    else if (std::strcmp(key, "memory_count") == 0) wantMem = std::atoi(value);
    else if (std::strcmp(key, "hdc_wm_used") == 0) wantWm = std::atoi(value);
    else if (std::strcmp(key, "hdc_ltm_used") == 0) wantLtm = std::atoi(value);
    else if (std::strcmp(key, "recall_after") == 0) wantRecall = std::atoi(value);
  }
  std::fclose(f);

  char got[64];
  std::snprintf(got, sizeof(got), "%016llx", (unsigned long long)r.engineHash);
  std::printf("  [%s] engine_state_hash %s\n", std::strcmp(got, wantEngine) == 0 ? "PASS" : "FAIL", got);
  if (std::strcmp(got, wantEngine) != 0) ++bad;
  ++checked;
  std::snprintf(got, sizeof(got), "%016llx", (unsigned long long)r.hdcHash);
  std::printf("  [%s] hdc_state_hash %s\n", std::strcmp(got, wantHdc) == 0 ? "PASS" : "FAIL", got);
  if (std::strcmp(got, wantHdc) != 0) ++bad;
  ++checked;
  std::snprintf(got, sizeof(got), "%016llx", (unsigned long long)r.resHash);
  std::printf("  [%s] reservoir_state_hash %s\n", std::strcmp(got, wantRes) == 0 ? "PASS" : "FAIL", got);
  if (std::strcmp(got, wantRes) != 0) ++bad;
  ++checked;
  std::snprintf(got, sizeof(got), "%lld", (long long)r.snnWeightSum);
  std::printf("  [%s] snn_weight_sum %s\n", std::strcmp(got, wantSnn) == 0 ? "PASS" : "FAIL", got);
  if (std::strcmp(got, wantSnn) != 0) ++bad;
  ++checked;
  std::snprintf(got, sizeof(got), "%lld", (long long)r.resWeightSum);
  std::printf("  [%s] reservoir_weight_sum %s\n", std::strcmp(got, wantResW) == 0 ? "PASS" : "FAIL", got);
  if (std::strcmp(got, wantResW) != 0) ++bad;
  ++checked;

  struct IntField {
    const char* name;
    long long got;
    long long want;
  } ints[] = {
      {"last_recall_serial", r.lastSerial, wantSerial},
      {"last_recall_score_ppm", r.lastScore, wantScore},
      {"hdc_match_tier", r.hdcTier, wantTier},
      {"hdc_match_tag", r.hdcTag, wantTag},
      {"ltp", (long long)r.ltp, wantLtp},
      {"ltd", (long long)r.ltd, wantLtd},
      {"memory_count", r.memoryCount, wantMem},
      {"hdc_wm_used", r.hdcWmUsed, wantWm},
      {"hdc_ltm_used", r.hdcLtmUsed, wantLtm},
      {"recall_after", r.recallAfter, wantRecall},
  };
  for (const IntField& field : ints) {
    const bool ok = field.got == field.want;
    std::printf("  [%s] %s = %lld (golden %lld)\n", ok ? "PASS" : "FAIL", field.name,
                field.got, field.want);
    if (!ok) ++bad;
    ++checked;
  }

  std::printf("\n=========================================================\n");
  if (bad == 0) {
    std::printf("GOLDEN REPLAY MATCHES  (%d fields, %s)\n", checked, kGoldenPath);
    return 0;
  }
  std::printf("%d OF %d GOLDEN FIELDS DIFFER — if the arithmetic changed on purpose, re-record\n",
              bad, checked);
  std::printf("with: ./build/cpp/golden_replay --record\n");
  return 1;
}
