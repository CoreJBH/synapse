// Synapse Stage 2 — LSM reservoir gate test (standalone, no Android).
//
//   g++ -std=c++17 -O2 -I app/src/main/cpp -o res_gate \
//       native-tests/reservoir_gate_test.cpp \
//       app/src/main/cpp/reservoir.cpp app/src/main/cpp/snn_core.cpp app/src/main/cpp/assoc_net.cpp \
//       app/src/main/cpp/hdc_memory.cpp app/src/main/cpp/accel.cpp
//   ./res_gate          # Kaya's five Stage 2 gates (10,000 steps, 3 runs)
//   ./res_gate --fast   # fast-check depth (1,000 steps, 2 runs) — not used in CI
//   ./res_gate -v       # also print every order pair's scores
//
// Exit code 0 means every gate passed. This binary replaces global operator
// new, so "zero heap allocation" is measured rather than asserted.

#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <cstdint>
#include <new>

#include "snn_core.h"
#include "reservoir.h"

using namespace synapse;

// ------------------------------------------------------- allocation counter
static long gNews = 0;

void* operator new(std::size_t n) {
  ++gNews;
  void* p = std::malloc(n ? n : 1);
  if (!p) throw std::bad_alloc();
  return p;
}
void* operator new[](std::size_t n) { return ::operator new(n); }
void operator delete(void* p) noexcept { std::free(p); }
void operator delete[](void* p) noexcept { std::free(p); }
void operator delete(void* p, std::size_t) noexcept { std::free(p); }
void operator delete[](void* p, std::size_t) noexcept { std::free(p); }

static int gFailures = 0;
static bool gVerbose = false;

static void check(bool ok, const char* what) {
  std::printf("  [%s] %s\n", ok ? "PASS" : "FAIL", what);
  if (!ok) ++gFailures;
}

static void checkEq(long got, long want, const char* what) {
  const bool ok = got == want;
  std::printf("  [%s] %s (got %ld, want %ld)\n", ok ? "PASS" : "FAIL", what, got, want);
  if (!ok) ++gFailures;
}

static void checkRange(long got, long lo, long hi, const char* what) {
  const bool ok = got >= lo && got <= hi;
  std::printf("  [%s] %s (got %ld, want %ld..%ld)\n", ok ? "PASS" : "FAIL", what, got, lo,
              hi);
  if (!ok) ++gFailures;
}

int main(int argc, char** argv) {
  bool fast = false;
  for (int i = 1; i < argc; ++i) {
    if (std::strcmp(argv[i], "-v") == 0 || std::strcmp(argv[i], "--verbose") == 0) {
      gVerbose = true;
    }
    if (std::strcmp(argv[i], "--fast") == 0) fast = true;
  }
  const int seed = kSeedDefault;
  // Stage A: full gate is 40 windows x 250 = 10,000 steps and 3 runs; the
  // fast-check runs 4 windows (1,000 steps) and 2 runs of the same checks.
  const int kWindows = fast ? 4 : 40;
  const int kRepro = fast ? 2 : 3;
  std::printf("Synapse Stage 2 reservoir gates — seed %d (%s)\n", seed,
              fast ? "FAST-CHECK" : "FULL-GATE");
  std::printf("=========================================================\n");

  // ---------------------------------------------------------------- [0] arena
  std::printf("\n[0] arena and layout\n");
  check((long)sizeof(Reservoir) == (long)Reservoir::arenaBytes(), "arenaBytes == sizeof");
  check((long)sizeof(Reservoir) < 256 * 1024, "arena under the 256 KB Stage 2 ceiling");
  check((long)sizeof(Reservoir) < 64 * 1024 * 1024, "arena under the 64 MB budget");
  checkEq(kResN, 1024, "reservoir neurons");
  checkEq(kResE, 819, "excitatory neurons (80 %)");
  checkEq(kResI, 205, "inhibitory neurons (20 %)");
  checkEq(kResSynapses, 16384, "CSR synapses (k = 16)");
  checkEq(layout::kReservoirTelemetry, 38352, "Stage 2 telemetry starts at 38352");
  checkEq(layout::kReservoirTelemetry + 48, layout::kCounter64,
          "Stage 2 block ends where the int64 counter block begins");
  checkEq(layout::kCounter64 + layout::kCounter64Bytes, layout::kTotalBytes,
          "int64 counter block ends exactly at the buffer end");
  checkEq(layout::kHdcTelemetry + 48, layout::kReservoirTelemetry,
          "Stage 1 block ends where Stage 2 begins (no overlap)");

  // ------------------------------------------------- [1] determinism + parity
  std::printf("\n[1] determinism and scalar/vector bit-parity\n");
  ReservoirGateReport r;
  long allocs = 0;
  {
    const long before = gNews;
    r = runReservoirGate(seed, kWindows, kRepro);
    allocs = gNews - before;
  }
  checkEq(r.reproRuns, kRepro, "identical runs executed");
  checkEq(r.reproIdentical, kRepro - 1, "every run reached the same state hash");
  if (gVerbose) {
    for (int i = 0; i < 3; ++i) {
      std::printf("       hash[%d] = %016llx\n", i, (unsigned long long)r.reproHash[i]);
    }
  }
  check(r.parityV == 1, "V_mem bit-identical: scalar kernel == vector kernel, every step");
  check(r.parityTrace == 1, "r_i(t) and slow trace bit-identical");
  check(r.parityReadout == 1, "readout dot product bit-identical");
  std::printf("       vector body: %s (%d array comparisons)\n",
              r.vectorPathNeon ? "arm_neon.h" : "vector-extension shim (no NEON on this host)",
              r.parityChecks);
  checkEq(allocs, 0, "heap allocations during the whole gate suite");

  // --------------------------------------------------- [2] rate and stability
  std::printf("\n[2] firing rate and stability over %d steps\n", kWindows * 250);
  checkEq(r.stepsRun, kWindows * 250, "steps executed (no gaps)");
  checkRange(r.meanRatePpm, 10000, 200000, "mean firing rate inside 1 %..20 %");
  std::printf("       rate ppm: mean %d, window min %d, window max %d\n", r.meanRatePpm,
              r.minRatePpm, r.maxRatePpm);
  checkEq(r.silentWindows, 0, "no 250-step window is completely silent");
  checkEq(r.droppedSpikes, 0, "no spike dropped by the event budget");
  checkEq(r.saturations, 0, "no membrane / synaptic saturation");

  // ------------------------------------------------ [3] order-sensitive readout
  std::printf("\n[3] order-sensitive sequence separation\n");
  checkRange(r.orderSeparated, 9, 10, "pairs separated (A->B vs B->A)");
  if (gVerbose) {
    std::printf("       last pair: A->B classified %d, B->A classified %d, margin %d ppm\n",
                r.lastClassA, r.lastClassB, r.minMarginPpm);
  }
  check(r.lastClassA == 0 || r.lastClassA < 0, "A->B probe lands in class 0 or not at all");
  check(r.lastClassB == 1 || r.lastClassB < 0, "B->A probe lands in class 1 or not at all");

  // ------------------------------------------------- [4] spectral radius + E/I
  std::printf("\n[4] spectral radius and E/I balance\n");
  checkRange(r.rhoPpm, 880000, 920000, "rho (operator gain) measured in 0.88..0.92");
  checkRange(r.rhoVerifyPpm, 880000, 920000, "rho re-measured from a different start vector");
  checkRange(r.eiRatioQ8, 972, 1075, "mean |w_I| / |w_E| in 3.8..4.2");
  std::printf("       rho %d ppm (verify %d), E/I %d/256 = %.2f\n", r.rhoPpm,
              r.rhoVerifyPpm, r.eiRatioQ8, r.eiRatioQ8 / 256.0);
  check(r.daleOk == 1, "Dale's law: every E synapse > 0 and every I synapse < 0");

  // ------------------------------------------------ [5] buffer isolation & 1:1
  std::printf("\n[5] buffer isolation and Brain 1:1 telemetry\n");
  {
    static Engine e;
    e.init(seed);
    e.teach(qaCase().taught);
    e.setStimulus(qaCase().cues[0]);
    e.step(300);
    static uint8_t snap[layout::kTotalBytes];
    std::memset(snap, 0xAA, sizeof(snap));
    const int32_t zero = 0;
    std::memcpy(snap, &zero, 4);  // seqlock word is engine-owned
    e.writeSnapshot(snap);

    int32_t vc = 0;
    std::memcpy(&vc, snap, 4);
    check((vc & 1) == 0 && vc > 0, "seqlock even after the write");

    const int32_t* ht = (const int32_t*)(snap + layout::kHdcTelemetry);
    checkEq(ht[0], e.hdcWmUsed(), "Stage 1 block 38304 still carries wmUsed");
    checkEq(ht[2], e.hdcLtmUsed(), "Stage 1 block 38308.. still carries ltmUsed");
    checkEq(ht[6], e.hdcPromotions(), "Stage 1 block still carries promotions");
    checkEq(ht[9], (int32_t)sizeof(HdcMemory), "Stage 1 block still carries hdcRamBytes");
    checkEq(ht[11], e.hdcMatchTag(), "Stage 1 block still carries lastTag");

    const int32_t* rt = (const int32_t*)(snap + layout::kReservoirTelemetry);
    const Reservoir& rs = e.reservoir();
    checkEq(rt[0], kResN, "38352 resNeurons");
    checkEq(rt[1], kResSynapses, "38356 resSynapses");
    checkEq(rt[2], rs.activeCount(), "38360 resActiveCount == runtime");
    checkEq(rt[3], rs.meanRatePpm(), "38364 resMeanRatePpm == runtime");
    checkEq(rt[4], rs.rhoPpm(), "38368 resRhoPpm == runtime");
    checkEq(rt[5], rs.eiRatioQ8(), "38372 resEiRatioQ8 == runtime");
    checkEq(rt[6], rs.lastScorePpm(), "38376 resReadoutScorePpm == runtime");
    checkEq(rt[7], rs.lastClass(), "38380 resLastOrderClass == runtime");
    checkEq(rt[8], (int32_t)sizeof(Reservoir), "38384 resArenaBytes == sizeof");
    checkEq(rt[9], rs.totalSteps(), "38388 resTotalSteps == runtime");
    checkEq(rt[10], rs.saturations(), "38392 resSaturations == runtime");
    std::printf("       38396 resStepUs = %d us (measured wall clock, not state)\n", rt[11]);

    // Nothing before 38352 moved: the Stage 0 telemetry block is still there.
    const int32_t* tel = (const int32_t*)(snap + layout::kTelemetry);
    checkEq(tel[0], 0, "Stage 0 telemetry gapSteps untouched (38272)");
    checkEq(tel[2], e.saturations(), "Stage 0 telemetry saturations (38280)");

    // A Stage 2 write must not disturb the Stage 1 seqlock discipline: read the
    // HDC block twice and require the same bytes.
    static uint8_t snap2[layout::kTotalBytes];
    std::memcpy(snap2, snap, sizeof(snap));
    e.writeSnapshot(snap2);
    const bool stable = std::memcmp(snap + layout::kHdcTelemetry,
                                    snap2 + layout::kHdcTelemetry, 48) == 0;
    check(stable, "Stage 1 block bytes identical after a second snapshot");
  }

  // ---------------------------------------------------- [6] persistence round-trip
  std::printf("\n[6] persistence: the reservoir rides in SYN1 v4\n");
  {
    static Engine a;
    a.init(seed);
    a.teach(qaCase().taught);
    a.step(200);
    static uint8_t blob[kSerializedCap];
    const size_t n = a.serialize(blob, sizeof(blob));
    check(n > 0 && n < kSerializedCap, "serialize produced a blob inside the cap");
    std::printf("       serialized state = %zu B\n", n);

    static Engine b;
    b.init(seed);
    check(b.deserialize(blob, n), "deserialize accepted the blob");
    checkEq((long)b.reservoir().totalSteps(), (long)a.reservoir().totalSteps(),
            "reservoir step count survived the round-trip");
    checkEq((long)b.reservoir().stateHash(), (long)a.reservoir().stateHash(),
            "reservoir state hash survived the round-trip (weights + traces + rng)");

    static uint8_t bad[kSerializedCap];
    std::memcpy(bad, blob, n);
    bad[0] = 'X';
    check(!b.deserialize(bad, n), "wrong magic rejected");
    check(!b.deserialize(blob, n - 8), "truncated blob rejected");
    std::memcpy(bad, blob, n);
    bad[n / 2] ^= 0x5A;
    check(!b.deserialize(bad, n), "checksum-flipped blob rejected");
  }

  // ------------------------------------------------------------------ verdict
  std::printf("\n=========================================================\n");
  if (gFailures == 0) {
    std::printf("ALL STAGE 2 RESERVOIR GATES PASS  (seed %d, arena %d B, %d synapses)\n",
                seed, Reservoir::arenaBytes(), Reservoir::synapseCount());
    return 0;
  }
  std::printf("%d CHECK(S) FAILED\n", gFailures);
  return 1;
}
