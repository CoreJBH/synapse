// Synapse — Auto Run Stage 1 recall gate (standalone, no Android).
//
//   zig c++ -std=c++17 -O2 -o autorun_gate native-tests/autorun_gate_test.cpp
//       app/src/main/cpp/snn_core.cpp app/src/main/cpp/assoc_net.cpp app/src/main/cpp/hdc_memory.cpp
//       app/src/main/cpp/reservoir.cpp
//   ./autorun_gate
//
// This is the one-touch Auto Run's own recall stage, on the real engine:
//
//   reset -> count false recalls BEFORE teaching            (want 0/10)
//   teach the fixture three times                           (HDC: WM -> LTM)
//   recall the ten cues                                     (want >= 9/10)
//   save -> reset -> load -> recall the ten cues again       (want >= 9/10)
//   recall ten unrelated cues                               (want <= 1/10)
//
// JBH's on-device run reported `before 10/10, after 0/10, reload 0/10` on an
// engine that was healthy. Both halves of that are reproduced and gated here:
//
//   * "before" had counted the *misses* of a clean engine, so 10/10 meant
//     "found nothing ten times" — printed as if recall had worked;
//   * "after" compared every cue with the third teach's serial. Teaching the
//     same text three times leaves THREE SNN memories (serials 1, 2, 3), and a
//     cue ties on a slot: the phone answered serial 1 for every cue, the host
//     answers serial 3 for most, so an equality check against serial 3 scored
//     0/10 on the phone and 5/10 here.
//
// The run must also hold from a dirty engine (a previous session already taught
// things and stepped) — that is what the reset at the top of Auto Run is for.
//
// Exit code 0 means every gate passed.

#include <cstdio>
#include <cstring>
#include <cstdint>
#include <set>

#include "snn_core.h"

using namespace synapse;

static int gFailures = 0;

static void check(bool ok, const char* what) {
  std::printf("  [%s] %s\n", ok ? "PASS" : "FAIL", what);
  if (!ok) ++gFailures;
}

static void checkRange(long got, long lo, long hi, const char* what) {
  bool ok = got >= lo && got <= hi;
  std::printf("  [%s] %s (got %ld, want %ld..%ld)\n", ok ? "PASS" : "FAIL", what, got, lo, hi);
  if (!ok) ++gFailures;
}

// ---------------------------------------------------------------- the Auto Run policy
static const int kRepeats = 3;

static int countFalseRecalls(Engine& e, const char* const* cues, int n) {
  int hits = 0;
  for (int i = 0; i < n; ++i) {
    e.recall(cues[i]);
    if (e.lastRecallSerial() >= 0) ++hits;
  }
  return hits;
}

static std::set<int> teachFixture(Engine& e, const char* text) {
  std::set<int> taught;
  for (int i = 0; i < kRepeats; ++i) {
    int serial = e.teach(text);
    if (serial > 0) taught.insert(serial);
  }
  return taught;
}

static int countTaughtRecalls(Engine& e, const char* const* cues, int n,
                              const std::set<int>& taught) {
  int hits = 0;
  for (int i = 0; i < n; ++i) {
    e.recall(cues[i]);
    if (taught.count(e.lastRecallSerial()) > 0) ++hits;
  }
  return hits;
}

// The rule the first device build used: every cue must equal the LAST teach.
static int countLastSerialRecalls(Engine& e, const char* const* cues, int n, int last) {
  int hits = 0;
  for (int i = 0; i < n; ++i) {
    e.recall(cues[i]);
    if (e.lastRecallSerial() == last) ++hits;
  }
  return hits;
}

int main() {
  const QaCase& c = qaCase();
  const char* const* cues = c.cues;   // 10 paraphrases of the taught fact
  const char* const* unrelated = c.unrelated;
  const int n = 10;

  std::printf("Synapse Auto Run — Stage 1 recall gate (seed=%d)\n", kSeedDefault);
  std::printf("=========================================================\n");

  // ---- [1] clean engine, the exact one-tap order -------------------------
  std::printf("\n[1] clean engine: before / after / reload / unrelated\n");
  static Engine clean;
  clean.init(kSeedDefault);
  clean.reset(kSeedDefault);

  const int beforeFalse = countFalseRecalls(clean, cues, n);
  checkRange(beforeFalse, 0, 1, "false recalls before teaching");

  const std::set<int> taught = teachFixture(clean, c.taught);
  checkRange((long)taught.size(), 1, 1, "three teaches of one sentence strengthened one memory");
  check(clean.hdcWmUsed() == 0 && clean.hdcLtmUsed() == 1,
        "3rd teach promoted the HDC slot WM -> LTM");

  const int after = countTaughtRecalls(clean, cues, n, taught);
  checkRange(after, 9, 10, "recall after teaching (any taught memory)");

  const int oldRule = countLastSerialRecalls(clean, cues, n, *taught.rbegin());
  std::printf("       old rule (== last teach #%d) would have scored %d/10\n", *taught.rbegin(),
              oldRule);
  check(oldRule <= after, "the taught-set rule never scores below the old equality rule");

  const int unrelatedHits = countTaughtRecalls(clean, unrelated, n, taught);
  checkRange(unrelatedHits, 0, 1, "unrelated cues must not recall a taught memory");

  static uint8_t blob[kSerializedCap];
  const size_t blobLen = clean.serialize(blob, sizeof(blob));
  check(blobLen > 0, "state serialized");
  static Engine reloaded;
  reloaded.init(kSeedDefault);
  check(reloaded.deserialize(blob, blobLen), "state deserialized into a fresh engine");
  const int reload = countTaughtRecalls(reloaded, cues, n, taught);
  checkRange(reload, 9, 10, "recall after save + reload");

  // ---- [2] dirty engine: a previous session already taught and stepped ----
  std::printf("\n[2] dirty engine, then the same Auto Run reset\n");
  static Engine dirty;
  dirty.init(7);
  dirty.teach("예전에 배운 것");
  dirty.teach(c.taught);
  dirty.teach("또 다른 것");
  dirty.step(500);

  // Without the reset the "before" count is meaningless — that is why Auto Run
  // resets first, and this proves the situation is real rather than theoretical.
  const int staleHits = countFalseRecalls(dirty, cues, n);
  std::printf("       a dirty engine without the reset answered %d/10 cues from old memories\n",
              staleHits);
  check(staleHits >= 1, "a previously-taught engine really does answer before teaching");

  dirty.reset(kSeedDefault);
  const int dirtyBefore = countFalseRecalls(dirty, cues, n);
  checkRange(dirtyBefore, 0, 1, "false recalls after the Auto Run reset");

  const std::set<int> dirtyTaught = teachFixture(dirty, c.taught);
  checkRange((long)dirtyTaught.size(), 1, 1, "dirty engine: three teaches, one memory");
  const int dirtyAfter = countTaughtRecalls(dirty, cues, n, dirtyTaught);
  checkRange(dirtyAfter, 9, 10, "dirty engine: recall after teaching");

  // ---- [3] STDP OFF: teach refuses, so nothing can be recalled ------------
  std::printf("\n[3] learning OFF (ablation): teach refuses, recall must be 0/10\n");
  static Engine off;
  off.init(kSeedDefault);
  off.setLearningEnabled(false);
  const std::set<int> none = teachFixture(off, c.taught);
  check(none.empty(), "teach() formed no memory");
  const int offHits = countTaughtRecalls(off, cues, n, none);
  checkRange(offHits, 0, 0, "recall after a refused teach");

  std::printf("\n=========================================================\n");
  if (gFailures == 0) {
    std::printf("ALL AUTO RUN STAGE 1 RECALL GATES PASS\n");
    return 0;
  }
  std::printf("%d AUTO RUN GATE(S) FAILED\n", gFailures);
  return 1;
}
