// Synapse SNN/HDC core — Kaya QA gate test (standalone, no Android).
//
//   g++ -std=c++17 -O2 -o snn_gate native-tests/snn_qa_gate_test.cpp \
//       app/src/main/cpp/snn_core.cpp app/src/main/cpp/hdc_memory.cpp \
//       app/src/main/cpp/reservoir.cpp app/src/main/cpp/accel.cpp
//   ./snn_gate            # full gate: 10,000 steps, 3 identical runs
//   ./snn_gate --fast     # fast-check: 1,000 steps, 2 runs (never used in CI)
//
// Exit code 0 means every gate passed. -v also prints each cue's score so the
// recall threshold can be inspected, not just trusted.

#include <cstdio>
#include <cstring>
#include <cstdint>

#include "snn_core.h"

using namespace synapse;

static int gFailures = 0;

static void check(bool ok, const char* what) {
  std::printf("  [%s] %s\n", ok ? "PASS" : "FAIL", what);
  if (!ok) ++gFailures;
}

static void checkEq(long got, long want, const char* what) {
  bool ok = got == want;
  std::printf("  [%s] %s (got %ld, want %ld)\n", ok ? "PASS" : "FAIL", what, got, want);
  if (!ok) ++gFailures;
}

static void checkRange(long got, long lo, long hi, const char* what) {
  bool ok = got >= lo && got <= hi;
  std::printf("  [%s] %s (got %ld, want %ld..%ld)\n", ok ? "PASS" : "FAIL", what, got, lo,
              hi);
  if (!ok) ++gFailures;
}

static void printScores(const char* title, const char* const* items, int n) {
  std::printf("\n  %s\n", title);
  for (int i = 0; i < n; ++i) {
    Engine e;
    e.init(kSeedDefault);
    int serial = e.teach(qaCase().taught);
    int ppm = e.recall(items[i]);
    std::printf("    %2d  serial=%d score=%d ppm  %s\n", i + 1, e.lastRecallSerial(), ppm,
                items[i]);
    (void)serial;
  }
}

int main(int argc, char** argv) {
  bool verbose = false;
  bool fast = false;
  for (int i = 1; i < argc; ++i) {
    if (std::strcmp(argv[i], "-v") == 0 || std::strcmp(argv[i], "--verbose") == 0)
      verbose = true;
    if (std::strcmp(argv[i], "--fast") == 0) fast = true;
  }
  // Stage A: one place decides the depth. Full gate = 10,000 steps / 3 runs;
  // fast-check = 1,000 steps / 2 runs, same checks, same seed.
  const int kSteps = fast ? 1000 : 10000;
  const int kRepro = fast ? 2 : 3;

  std::printf("Synapse SNN/HDC core v0.2 — Kaya QA gate (seed=%d, %s)\n", kSeedDefault,
              fast ? "FAST-CHECK" : "FULL-GATE");
  std::printf("=========================================================\n");

  // ---- buffer contract -------------------------------------------------
  std::printf("\n[0] snapshot buffer contract\n");
  checkEq(layout::kTotalBytes, 38400, "ByteBuffer.allocateDirect size");
  checkEq(layout::kVmem + kNeurons * 4, layout::kTheta, "V_mem ends where theta starts");
  checkEq(layout::kTheta + kNeurons * 4, layout::kSpikeMask, "theta ends where mask starts");
  checkEq(layout::kRing + kRingCap * layout::kRingStride, layout::kDwTable,
          "spike ring ends where dW starts");
  checkEq(layout::kDwTable + kDwCap * layout::kDwStride, layout::kWeightGrid,
          "dW table ends where grid starts");
  check(layout::kTelemetry + 32 <= layout::kTotalBytes, "telemetry fits inside the buffer");

  // ---- (1) reproducibility --------------------------------------------
  std::printf("\n[1] reproducibility (%d runs, seed=42, identical input)\n", kRepro);
  uint64_t h[3];
  int sat = 0;
  for (int r = 0; r < kRepro; ++r) {
    Engine e;
    e.init(42);
    e.teach(qaCase().taught);
    e.setStimulus("재현성 검증 입력");
    e.step(500);
    e.recall(qaCase().cues[2]);
    h[r] = e.stateHash();
    sat += e.saturations();
    std::printf("    run %d hash=%016llx ltp=%d ltd=%d\n", r + 1,
                (unsigned long long)h[r], e.ltpCount(), e.ltdCount());
  }
  check(h[0] == h[1] && (kRepro < 3 || h[1] == h[2]),
        "runs identical: V_mem, spikes, dW, weights");
  checkEq(sat, 0, "int32 V_mem/theta saturations (0 error)");
  {
    Engine e;
    e.init(42);
    e.teach(qaCase().taught);
    e.step(500);
    int bad = 0;
    for (int n = 0; n < kNeurons; ++n)
      if (e.vmem(n) > 400000 || e.vmem(n) < -400000) ++bad;
    for (int pre = 0; pre < kL0; ++pre)
      for (int post = 0; post < kL1; ++post)
        if (e.weight(pre, post) > 512 || e.weight(pre, post) < -512) ++bad;
    checkEq(bad, 0, "int16 weight bounds + int32 V_mem bounds (0 error)");
  }
  {
    // Same seed but a different instruction must differ: proves the hash is
    // sensitive to state, not a constant.
    Engine a, b;
    a.init(42);
    b.init(43);
    a.step(50);
    b.step(50);
    check(a.stateHash() != b.stateHash(), "different seed -> different state");
  }

  // ---- (2) zero-gap / zero-drop ---------------------------------------
  std::printf("\n[2] zero-gap / zero-drop over %d timesteps\n", kSteps);
  {
    Engine e;
    e.init(42);
    e.teach(qaCase().taught);
    e.setStimulus("synapse core self test");
    int seq0 = e.sequenceId();
    e.step(kSteps);
    checkEq(e.sequenceId() - seq0, kSteps, "sequenceId advanced exactly the step budget");
    checkEq(e.timestep(), e.sequenceId(), "timestep == sequenceId (no gap)");
    checkEq(e.stepGaps(), 0, "stepGaps == 0");
    checkEq(e.droppedEvents(), 0, "droppedEvents == 0");
    std::printf("    ringWraps=%d (display history wrap, not a processing drop)\n",
                e.ringWraps());
    check(e.ringWraps() > 0, "spike ring actually wrapped (stream was live)");
  }
  {
    Engine e;
    e.init(42);
    int dropped = e.debugOverflow(1024 + 777);
    checkEq(dropped, 777, "overflow test: exactly the excess is counted");
    uint8_t snap[layout::kTotalBytes];
    std::memset(snap, 0, sizeof(snap));
    e.writeSnapshot(snap);
    int32_t fromBuffer = 0;
    std::memcpy(&fromBuffer, snap + layout::kDroppedEvents, 4);
    checkEq(fromBuffer, dropped, "snapshot droppedEvents == core droppedEvents");
    int32_t vc = 0;
    std::memcpy(&vc, snap + layout::kVersionCounter, 4);
    checkEq(vc % 2, 0, "seqlock versionCounter is even after a write");
  }

  // ---- (3) 1-memory learn / recall + ablation -------------------------
  std::printf("\n[3] 1-memory learn / recall / ablation\n");
  int serial = -1;
  int before = 0, after = 0, reload = 0, unrelated = 0, ablation = 0;
  {
    Engine fresh;
    fresh.init(42);
    for (int i = 0; i < 10; ++i) {
      fresh.recall(qaCase().cues[i]);
      if (fresh.lastRecallSerial() == 1) ++before;
    }
  }
  checkRange(before, 0, 1, "before learning: recalls <= 1/10");

  {
    Engine e;
    e.init(42);
    serial = e.teach(qaCase().taught);
    check(serial == 1, "teach() formed memory #1");
    for (int i = 0; i < 10; ++i) {
      int ppm = e.recall(qaCase().cues[i]);
      bool hit = e.lastRecallSerial() == serial;
      if (hit) ++after;
      if (verbose) std::printf("    cue %2d ppm=%d hit=%d\n", i + 1, ppm, (int)hit);
    }
    for (int i = 0; i < 10; ++i) {
      int ppm = e.recall(qaCase().unrelated[i]);
      if (e.lastRecallSerial() == serial) ++unrelated;
      if (verbose) std::printf("    unrelated %2d ppm=%d\n", i + 1, ppm);
    }
  }
  checkRange(after, 9, 10, "after learning: recalls >= 9/10");
  checkRange(unrelated, 0, 1, "unrelated cue false recall <= 1/10");

  {
    Engine e;
    e.init(42);
    e.teach(qaCase().taught);
    static uint8_t state[kSerializedCap];
    size_t n = e.serialize(state, sizeof(state));
    check(n > 0, "serialize() produced a state blob");
    std::printf("    state blob = %zu B (SNN + HDC 2-tier)\n", n);
    Engine r;
    r.init(42);
    check(r.deserialize(state, n), "deserialize() accepted the blob");
    for (int i = 0; i < 10; ++i) {
      r.recall(qaCase().cues[i]);
      if (r.lastRecallSerial() == 1) ++reload;
    }
    checkRange(reload, 9, 10, "after reload (app restart): recalls >= 9/10");
    bool corrupt = r.deserialize(state, n - 8) == false;
    check(corrupt, "truncated state blob is rejected");
  }

  {
    Engine e;
    e.init(42);
    e.setLearningEnabled(false);
    int s = e.teach(qaCase().taught);
    checkEq(s, -1, "learning OFF: teach() refuses to form a memory");
    checkEq(e.memoryCount(), 0, "learning OFF: memoryCount == 0");
    for (int i = 0; i < 10; ++i) {
      e.recall(qaCase().cues[i]);
      if (e.lastRecallSerial() == 1) ++ablation;
    }
  }
  checkRange(ablation, 0, 1, "learning-OFF ablation: recalls <= 1/10");

  if (verbose) {
    printScores("cue scores (fresh engine, teach then recall)", qaCase().cues, 10);
    printScores("unrelated cue scores", qaCase().unrelated, 10);
  }

  // ---- whole-suite report from the core (what the Lab screen shows) ----
  std::printf("\n[4] core runQaGate() — same suite the Lab screen runs\n");
  GateReport g = runQaGate(42, kSteps, kRepro);
  std::printf(
      "    pass=%d reproIdentical=%d/%d sat=%d int32err=%d int16err=%d\n"
      "    steps=%d gap=%d drop=%d wraps=%d overflow=%d/%d\n"
      "    recall before=%d after=%d reload=%d unrelated=%d ablation=%d\n"
      "    ltp=%d ltd=%d memories=%d\n"
      "    hdc pass=%d repro=%d wm=%d ltm=%d prom=%d evict=%d\n"
      "    hdc novelty=%d consolidate=%d evict=%d persist=%d ablation=%d integration=%d\n"
      "    hdc boundary=%d dotParity=%d arena=%d corrupt=%d\n",
      g.pass, g.reproIdentical, kRepro - 1, g.reproSaturations, g.reproInt32Errors,
      g.reproInt16Errors,
      g.stepsRun, g.stepGaps, g.droppedEvents, g.ringWraps, g.overflowDropped,
      g.overflowBuffer, g.recallBefore, g.recallAfter, g.recallAfterReload,
      g.recallUnrelated, g.recallAblation, g.ltp, g.ltd, g.memoryCount, g.hdcPass,
      g.hdcReproIdentical, g.hdcWmUsed, g.hdcLtmUsed, g.hdcPromotions, g.hdcEvictions,
      g.hdcNoveltyOk, g.hdcConsolidateOk, g.hdcEvictOk, g.hdcPersistOk, g.hdcAblationOk,
      g.hdcIntegrationOk, g.hdcBoundaryOk, g.hdcDotParityOk, g.hdcArenaOk, g.hdcCorruptOk);
  check(g.pass == 1, "runQaGate() reports pass");

  // ---- (5) Stage 1 through the Engine + snapshot telemetry ------------
  std::printf("\n[5] LifeHD 2-tier HDC through Engine::teach/recall\n");
  {
    Engine e;
    e.init(42);
    int s1 = e.teach(qaCase().taught);
    checkEq(e.hdcWmUsed(), 1, "first teach -> 1 WM slot");
    checkEq(e.hdcLtmUsed(), 0, "first teach -> no LTM slot yet");    int s2 = e.teach(qaCase().taught);
    checkEq(e.hdcWmUsed(), 1, "second teach reinforces the same WM slot");
    int s3 = e.teach(qaCase().taught);
    checkEq(e.hdcPromotions(), 1, "third teach promotes WM -> LTM");
    checkEq(e.hdcLtmUsed(), 1, "LTM holds the consolidated item");
    checkEq(e.hdcWmUsed(), 0, "WM slot released after consolidation");
    check(s1 > 0 && s2 > 0 && s3 > 0, "SNN memories still formed on every teach");

    int ppm = e.recall(qaCase().cues[0]);
    checkEq(e.hdcMatchTier(), 2, "recall queries the 2-tier store and matches LTM");
    check(e.hdcMatchTag() > 0, "recall reports a stable HDC tag");
    check(e.hdcMatchPpm() >= kHdcMatchPpm, "recall HDC similarity clears the threshold");
    (void)ppm;

    // The raw telemetry block must carry the same numbers to Kotlin: Brain prints
    // these exact fields, so the profiler and the runtime are 1:1.
    uint8_t snap[layout::kTotalBytes];
    std::memset(snap, 0, sizeof(snap));
    e.writeSnapshot(snap);
    int32_t tel[12];
    std::memcpy(tel, snap + layout::kHdcTelemetry, sizeof(tel));
    checkEq(tel[0], e.hdcWmUsed(), "buffer wmUsed == core wmUsed");
    checkEq(tel[1], kHdcWmCap, "buffer wmCap");
    checkEq(tel[2], e.hdcLtmUsed(), "buffer ltmUsed == core ltmUsed");
    checkEq(tel[3], kHdcLtmCap, "buffer ltmCap");
    checkEq(tel[4], e.hdcLastNovelty(), "buffer novelty flag == core");
    checkEq(tel[5], e.hdcLastMaxPpm(), "buffer lastMaxPpm");
    checkEq(tel[6], e.hdcPromotions(), "buffer promotions == core");
    checkEq(tel[7], e.hdcEvictions(), "buffer evictions == core");
    checkEq(tel[8], kHdcDim, "buffer hdcDim");
    checkEq(tel[9], (int)sizeof(HdcMemory), "buffer hdcRamBytes");
    checkEq(tel[10], e.hdcMatchTier(), "buffer last tier");
    checkEq(tel[11], e.hdcMatchTag(), "buffer last tag == core");
    int32_t droppedFromBuffer = 0;
    std::memcpy(&droppedFromBuffer, snap + layout::kDroppedEvents, 4);
    checkEq(droppedFromBuffer, e.droppedEvents(), "buffer droppedEvents == core");
    check(layout::kHdcTelemetry + 48 <= layout::kTotalBytes,
          "HDC telemetry block fits in the reserved padding");
  }

  std::printf("\n=========================================================\n");
  if (gFailures == 0) {
    std::printf("ALL GATES PASS\n");
    return 0;
  }
  std::printf("%d CHECK(S) FAILED\n", gFailures);
  return 1;
}
