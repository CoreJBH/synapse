// Synapse Stage A — acceleration gate: is the fast int8 dot the same answer?
//
//   g++ -std=c++17 -O2 -I app/src/main/cpp -o accel_gate \
//       native-tests/accel_gate_test.cpp \
//       app/src/main/cpp/snn_core.cpp app/src/main/cpp/assoc_net.cpp app/src/main/cpp/hdc_memory.cpp \
//       app/src/main/cpp/reservoir.cpp app/src/main/cpp/accel.cpp
//   ./accel_gate          # parity + state equality + benchmark
//   ./accel_gate -v       # print every input pattern's three answers
//
// Kaya's Stage A criterion ①: for the same seed and the same input the NEON
// (or portable-vector) body and the scalar reference must agree *bit for bit* —
// not approximately — on the kernel result, on a whole Engine script's state
// hash, on the HDC arena hash and on every weight the learning rule touches.
//
// On an arm64 phone this compares the real vdotq_s32 / vmull body; on the x86
// host it compares the pairwise body that stands in for it. Both are exact
// integer sums, so both must equal hdcDotScalarI8().
//
// Exit code 0 means every check passed. The binary replaces global operator
// new, so "zero heap allocation" is measured, not asserted.

#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <cstdint>
#include <new>

#include "accel.h"
#include "hdc_memory.h"
#include "reservoir.h"
#include "snn_core.h"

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

// int64 reference: 64-bit accumulation, so it cannot share a 32-bit overflow
// bug with either kernel.
static int64_t dotRef64(const int8_t* a, const int8_t* b, int n) {
  int64_t s = 0;
  for (int i = 0; i < n; ++i) s += (int64_t)a[i] * (int64_t)b[i];
  return s;
}

// A deterministic xorshift64* so the gate's inputs are the same every run.
struct GateRng {
  uint64_t s;
  explicit GateRng(uint64_t seed) : s(seed | 1ull) {}
  uint32_t next() {
    s ^= s >> 12;
    s ^= s << 25;
    s ^= s >> 27;
    return (uint32_t)((s * 2685821657736338717ull) >> 32);
  }
};

// Every weight the learning rule can touch, in one comparable buffer.
struct EngineFingerprint {
  uint64_t stateHash;
  uint64_t hdcHash;
  uint64_t resHash;
  int lastRecallSerial;
  int lastRecallScore;
  int hdcTier;
  int hdcTag;
  int ltp;
  int ltd;
  int16_t snnW[kL0 * kL1];
  int16_t resW[kResSynapses];
};

static void fingerprint(Engine& e, EngineFingerprint& f) {
  f.stateHash = e.stateHash();
  f.hdcHash = e.hdcMemory().stateHash();
  f.resHash = e.reservoir().stateHash();
  f.lastRecallSerial = e.lastRecallSerial();
  f.lastRecallScore = e.lastRecallScorePpm();
  f.hdcTier = e.hdcMatchTier();
  f.hdcTag = e.hdcMatchTag();
  f.ltp = e.ltpCount();
  f.ltd = e.ltdCount();
  for (int pre = 0; pre < kL0; ++pre)
    for (int post = 0; post < kL1; ++post) f.snnW[pre * kL1 + post] = e.weight(pre, post);
  for (int s = 0; s < kResSynapses; ++s) f.resW[s] = e.reservoir().weightAt(s);
}

static int snnWeightsEqual(const EngineFingerprint& a, const EngineFingerprint& b) {
  return std::memcmp(a.snnW, b.snnW, sizeof(a.snnW)) == 0 ? 1 : 0;
}
static int resWeightsEqual(const EngineFingerprint& a, const EngineFingerprint& b) {
  return std::memcmp(a.resW, b.resW, sizeof(a.resW)) == 0 ? 1 : 0;
}
static int firstWeightDiff(const EngineFingerprint& a, const EngineFingerprint& b) {
  for (int i = 0; i < kL0 * kL1; ++i)
    if (a.snnW[i] != b.snnW[i]) return i;
  return -1;
}

// One fixed script — the same one golden_replay_test pins — run under a forced
// kernel so the only difference between the two runs is the dot body.
static void runScript(Engine& e, EngineFingerprint& f) {
  const QaCase& c = qaCase();
  e.init(kSeedDefault);
  e.teach(c.taught);
  e.setStimulus(c.cues[0]);
  e.step(200);
  e.recall(c.cues[1]);
  e.teach(c.taught);
  e.teach(c.taught);
  e.recall(c.cues[9]);
  fingerprint(e, f);
}

int main(int argc, char** argv) {
  for (int i = 1; i < argc; ++i) {
    if (std::strcmp(argv[i], "-v") == 0 || std::strcmp(argv[i], "--verbose") == 0) {
      gVerbose = true;
    }
  }

  std::printf("Synapse Stage A acceleration gates — dot kernel: %s\n", accel::buildName());
  std::printf("=========================================================\n");

  // -------------------------------------------------------- [0] the build
  std::printf("\n[0] build and kernel identity\n");
  std::printf("       accel::build() = %s\n", accel::buildName());
  std::printf("       sizeof(HdcMemory) = %zu, sizeof(Reservoir) = %zu\n", sizeof(HdcMemory),
              sizeof(Reservoir));
  check(accel::build() == accel::activeBuild(), "active build matches the compiled body");
  if (accel::build() == accel::Build::ScalarFallback) {
    // Honest about what this host can prove: x86 has no hand-tuned body (its
    // compiler already vectorises the plain loop), so the NEON-vs-scalar
    // comparison only becomes real in the aarch64 build or on the phone.
    std::printf("       note: this host has no separate SIMD body; run the aarch64 build\n");
    std::printf("       (-target aarch64-linux-musl -mcpu=cortex_a76) or the Lab gate on\n");
    std::printf("       the phone to compare the real NEON body with the reference.\n");
  }
  check(accel::setForcedKernel(accel::Kernel::Auto) == accel::Kernel::Auto,
        "forced kernel starts at Auto");

  // ------------------------------------------------- [1] kernel bit parity
  std::printf("\n[1] dot kernel vs scalar reference (bit parity)\n");
  {
    static int8_t a[2048];
    static int8_t b[2048];
    const int lengths[] = {0, 1, 3, 4, 7, 15, 16, 17, 31, 32, 63, 64, 255, 1023, 1024, 1025, 2048};
    int checks = 0;
    int bad = 0;

    // Pattern 0: the real data (±1 hypervector terms).
    // Pattern 1: the clamp edges, ±127 and -128 (the int8 minimum).
    // Pattern 2: full-range noise from a fixed seed.
    // Pattern 3: a + b == 0 pairs, so the exact answer is 0.
    for (int pattern = 0; pattern < 4; ++pattern) {
      GateRng r(0x5A17C0DEull + (uint64_t)pattern * 7919ull);
      for (int i = 0; i < 2048; ++i) {
        switch (pattern) {
          case 0:
            a[i] = (int8_t)((r.next() & 1u) ? 1 : -1);
            b[i] = (int8_t)((r.next() & 1u) ? 1 : -1);
            break;
          case 1:
            a[i] = (int8_t)((int)(r.next() % 256u) - 128);
            b[i] = (i & 1) ? (int8_t)-128 : (int8_t)127;
            break;
          case 3:
            a[i] = (int8_t)((int)(r.next() % 256u) - 128);
            b[i] = (int8_t)-a[i];
            break;
          default:
            a[i] = (int8_t)((int)(r.next() % 256u) - 128);
            b[i] = (int8_t)((int)(r.next() % 256u) - 128);
            break;
        }
      }
      for (int li = 0; li < (int)(sizeof(lengths) / sizeof(lengths[0])); ++li) {
        const int n = lengths[li];
        const int32_t scalar = accel::dotI8Scalar(a, b, n);
        const int32_t vector = accel::dotI8Vector(a, b, n);
        const int64_t ref = dotRef64(a, b, n);
        accel::setForcedKernel(accel::Kernel::Scalar);
        const int32_t viaAutoScalar = accel::dotI8(a, b, n);
        accel::setForcedKernel(accel::Kernel::Vector);
        const int32_t viaAutoVector = accel::dotI8(a, b, n);
        accel::setForcedKernel(accel::Kernel::Auto);
        const int32_t viaAuto = accel::dotI8(a, b, n);
        const int32_t hdcWrapped = hdcDotI8(a, b, n);
        const int32_t hdcScalar = hdcDotScalarI8(a, b, n);
        ++checks;
        const bool ok = scalar == vector && (int64_t)scalar == ref &&
                        viaAutoScalar == scalar && viaAutoVector == vector &&
                        viaAuto == scalar && hdcWrapped == scalar && hdcScalar == scalar;
        if (!ok) {
          ++bad;
          std::printf("       MISMATCH pattern %d n %d: scalar %d vector %d ref %lld auto %d\n",
                      pattern, n, scalar, vector, (long long)ref, viaAuto);
        } else if (gVerbose) {
          std::printf("       pattern %d n %4d: %d (all bodies agree)\n", pattern, n, scalar);
        }
      }
    }
    std::printf("       %d kernel comparisons over 4 input patterns x 17 lengths\n", checks);
    checkEq(bad, 0, "scalar == vector == int64 reference, every pattern and length");
    checkEq((long)accel::Kernel::Auto, (long)accel::forcedKernel(),
            "kernel override restored to Auto");
  }

  // ---------------------------------------------------- [2] whole-engine equality
  std::printf("\n[2] same seed, same script: scalar build vs vector build\n");
  static Engine eScalar;
  static Engine eVector;
  static EngineFingerprint fScalar;
  static EngineFingerprint fVector;
  long allocs = 0;
  {
    const long before = gNews;
    accel::setForcedKernel(accel::Kernel::Scalar);
    runScript(eScalar, fScalar);
    accel::setForcedKernel(accel::Kernel::Vector);
    runScript(eVector, fVector);
    accel::setForcedKernel(accel::Kernel::Auto);
    allocs = gNews - before;
  }
  check(fScalar.stateHash == fVector.stateHash, "Engine state hash identical");
  check(fScalar.hdcHash == fVector.hdcHash, "HDC arena hash identical (WM + LTM, every byte)");
  check(fScalar.resHash == fVector.resHash, "reservoir state hash identical");
  checkEq(fScalar.lastRecallSerial, fVector.lastRecallSerial, "last recall serial identical");
  checkEq(fScalar.lastRecallScore, fVector.lastRecallScore, "last recall score identical (ppm)");
  checkEq(fScalar.hdcTier, fVector.hdcTier, "HDC match tier identical");
  checkEq(fScalar.hdcTag, fVector.hdcTag, "HDC match tag identical");
  checkEq(fScalar.ltp, fVector.ltp, "LTP event count identical");
  checkEq(fScalar.ltd, fVector.ltd, "LTD event count identical");
  check(snnWeightsEqual(fScalar, fVector) == 1,
        "all 15,360 SNN weights bit-identical after 3 teaches");
  if (!snnWeightsEqual(fScalar, fVector)) {
    std::printf("       first differing weight index: %d\n", firstWeightDiff(fScalar, fVector));
  }
  check(resWeightsEqual(fScalar, fVector) == 1,
        "all 16,384 reservoir weights bit-identical");
  checkEq(allocs, 0, "heap allocations across both whole-engine runs");

  // ------------------------------------------- [3] learning delta, not just state
  std::printf("\n[3] one learning step: the weight change itself\n");
  {
    static Engine s1;
    static Engine v1;
    accel::setForcedKernel(accel::Kernel::Scalar);
    s1.init(kSeedDefault);
    const int serialS = s1.teach(qaCase().taught);
    accel::setForcedKernel(accel::Kernel::Vector);
    v1.init(kSeedDefault);
    const int serialV = v1.teach(qaCase().taught);
    accel::setForcedKernel(accel::Kernel::Auto);
    checkEq(serialS, serialV, "teach() returned the same memory serial");
    int diffs = 0;
    int64_t sumAbs = 0;
    for (int pre = 0; pre < kL0; ++pre) {
      for (int post = 0; post < kL1; ++post) {
        const int d = (int)s1.weight(pre, post) - (int)v1.weight(pre, post);
        if (d != 0) ++diffs;
        sumAbs += d < 0 ? -d : d;
      }
    }
    checkEq(diffs, 0, "every taught weight delta identical (15,360 weights)");
    checkEq((long)sumAbs, 0, "sum |delta difference| == 0");
    checkEq(s1.hdcMemory().stateHash(), (long)v1.hdcMemory().stateHash(),
            "HDC memory state hash identical after one teach");
  }

  // ------------------------------------------------------------ [4] benchmark
  std::printf("\n[4] measured cost on this host (the phone runs its own NEON body)\n");
  {
    static int8_t a[kHdcDim];
    static int8_t b[kHdcDim];
    GateRng r(0xDEADBEEFCAFEull);
    for (int i = 0; i < kHdcDim; ++i) {
      a[i] = (int8_t)((r.next() & 1u) ? 1 : -1);
      b[i] = (int8_t)((r.next() & 1u) ? 1 : -1);
    }
    // Warm up (also keeps the first-call page faults out of the measurement).
    volatile int32_t sink = 0;
    for (int i = 0; i < 2000; ++i) sink += accel::dotI8Vector(a, b, kHdcDim);

    using Clock = std::chrono::steady_clock;
    const int reps = 200000;
    auto measure = [&](accel::Kernel k) -> double {
      accel::setForcedKernel(k);
      const auto t0 = Clock::now();
      for (int i = 0; i < reps; ++i) sink += accel::dotI8(a, b, kHdcDim);
      const auto t1 = Clock::now();
      return std::chrono::duration<double, std::nano>(t1 - t0).count() / (double)reps;
    };
    const double nsScalar = measure(accel::Kernel::Scalar);
    const double nsVector = measure(accel::Kernel::Vector);
    accel::setForcedKernel(accel::Kernel::Auto);

    std::printf("       dot(1024) scalar : %8.2f ns/call\n", nsScalar);
    std::printf("       dot(1024) %-6s : %8.2f ns/call\n", accel::buildName(), nsVector);
    std::printf("       speedup          : %8.2fx\n", nsScalar / nsVector);
    std::printf("       1 stimulus projection (160 dots) : %.1f us -> %.1f us\n",
                160.0 * nsScalar / 1000.0, 160.0 * nsVector / 1000.0);
    check(nsVector > 0.0, "vector body measured a positive cost");

    // The same measurement through the engine, so the benchmark is not only a
    // micro-loop: one presentation really does 160 row dots.
    auto engineMeasure = [&](accel::Kernel k) -> double {
      static Engine e;
      e.init(kSeedDefault);
      accel::setForcedKernel(k);
      const int n = 200;
      const auto t0 = Clock::now();
      for (int i = 0; i < n; ++i) e.setStimulus(qaCase().cues[i % 10]);
      const auto t1 = Clock::now();
      accel::setForcedKernel(accel::Kernel::Auto);
      return std::chrono::duration<double, std::micro>(t1 - t0).count() / (double)n;
    };
    const double usSetStimScalar = engineMeasure(accel::Kernel::Scalar);
    const double usSetStimVector = engineMeasure(accel::Kernel::Vector);
    std::printf("       Engine::setStimulus (encode + 160-dot projection) : %.1f us -> %.1f us\n",
                usSetStimScalar, usSetStimVector);
    check(usSetStimVector > 0.0, "engine-level measurement ran");
    (void)sink;
  }

  // ------------------------------------------------------------------ verdict
  std::printf("\n=========================================================\n");
  if (gFailures == 0) {
    std::printf("ALL STAGE A ACCELERATION GATES PASS  (kernel %s, seed %d)\n",
                accel::buildName(), kSeedDefault);
    return 0;
  }
  std::printf("%d CHECK(S) FAILED\n", gFailures);
  return 1;
}
