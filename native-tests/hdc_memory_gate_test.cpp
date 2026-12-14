// Synapse Stage 1 — LifeHD 2-tier HDC memory gate test (standalone, no Android).
//
//   g++ -std=c++17 -O2 -o hdc_gate native-tests/hdc_memory_gate_test.cpp \
//       app/src/main/cpp/hdc_memory.cpp
//   ./hdc_gate
//
// Exit code 0 means every gate passed. -v also prints the measured cosine of
// every fixture cue so the novelty threshold is inspected, not trusted.

#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <cstdint>
#include <new>

#include "hdc_memory.h"

using namespace synapse;

// ------------------------------------------------------- allocation counter
// Replacing global operator new/delete here makes "zero heap allocation" a
// measured fact for this binary, not a claim from reading the code.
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

static void check(bool ok, const char* what) {
  std::printf("  [%s] %s\n", ok ? "PASS" : "FAIL", what);
  if (!ok) ++gFailures;
}

static void checkEq(long got, long want, const char* what) {
  const bool ok = got == want;
  std::printf("  [%s] %s (got %ld, want %ld)\n", ok ? "PASS" : "FAIL", what, got, want);
  if (!ok) ++gFailures;
}

static const char* kTaught = "내 강아지 이름은 콩이야";

static void makeDistinctText(int index, char* out) {
  uint32_t cp[8];
  uint64_t x = hdcMix64(0x9E3779B97F4A7C15ull * (uint64_t)(index + 1) + 0x5A17C0DEull);
  for (int k = 0; k < 8; ++k) {
    x = hdcMix64(x + (uint64_t)k);
    cp[k] = 0xAC00u + (uint32_t)(x % 11172u);
  }
  int o = 0;
  for (int k = 0; k < 8; ++k) {
    out[o++] = (char)(0xE0 | (cp[k] >> 12));
    out[o++] = (char)(0x80 | ((cp[k] >> 6) & 0x3F));
    out[o++] = (char)(0x80 | (cp[k] & 0x3F));
  }
  out[o] = '\0';
}

// Reference dot product with a 64-bit accumulator: the int8 helper must equal
// this exactly, which is the parity argument between the NEON and scalar paths.
static int64_t referenceDot(const int8_t* a, const int8_t* b, int n) {
  int64_t s = 0;
  for (int i = 0; i < n; ++i) s += (int32_t)a[i] * (int32_t)b[i];
  return s;
}

int main(int argc, char** argv) {
  bool verbose = false;
  for (int i = 1; i < argc; ++i)
    if (std::strcmp(argv[i], "-v") == 0 || std::strcmp(argv[i], "--verbose") == 0)
      verbose = true;

  std::printf("Synapse Stage 1 — LifeHD 2-tier HDC memory gate (dim=%d)\n", kHdcDim);
  std::printf("============================================================\n");

  // ---- 0. fixed-arena layout -------------------------------------------
  std::printf("\n[0] fixed-arena layout\n");
  std::printf("    sizeof(HdcSlot)=%zu  sizeof(HdcMemory)=%zu bytes (%.0f KiB)\n",
              sizeof(HdcSlot), sizeof(HdcMemory), sizeof(HdcMemory) / 1024.0);
  checkEq(sizeof(HdcSlot) % 16, 0, "HdcSlot is a multiple of 16 bytes (NEON alignment)");
  check((long)sizeof(HdcMemory) >=
            (long)(kHdcWmCap + kHdcLtmCap) * (long)sizeof(HdcSlot),
        "both tiers live inside HdcMemory (no external buffers)");
  check((long)sizeof(HdcMemory) < 512 * 1024, "2-tier store stays under 512 KiB");
  checkEq(HdcMemory::serializedSize(), (long)(8 + sizeof(HdcMemory)),
          "serialized HDC blob = 8-byte header + arena");

  // ---- 1. encoder + dot product determinism ------------------------------
  std::printf("\n[1] encoder / dot determinism\n");
  {
    int8_t a[kHdcDim], b[kHdcDim], a2[kHdcDim];
    hdcEncodeText(kTaught, 42, a);
    hdcEncodeText(kTaught, 42, a2);
    hdcEncodeText("강아지 이름 콩이", 42, b);
    check(std::memcmp(a, a2, kHdcDim) == 0, "same text+seed -> identical hypervector");
    const int32_t dot1 = hdcDotI8(a, b, kHdcDim);
    const int32_t dot2 = hdcDotI8(a, b, kHdcDim);
    checkEq(dot1, dot2, "int32 dot is stable across calls");
    checkEq((long)dot1, (long)referenceDot(a, b, kHdcDim),
            "int8 dot equals the 64-bit reference (NEON/scalar parity)");
    int8_t c[kHdcDim];
    hdcEncodeText("오늘 날씨 어때", 42, c);
    check(hdcDotI8(a, c, kHdcDim) < hdcDotI8(a, b, kHdcDim),
          "taught vs paraphrase dot > taught vs unrelated dot");
  }

  // ---- 1b. int8 saturation / merge edge cases ---------------------------
  std::printf("\n[1b] int8 saturation / bounded merge\n");
  {
    checkEq(hdcSaturateI8(0), 0, "saturate 0");
    checkEq(hdcSaturateI8(127), 127, "saturate max stays");
    checkEq(hdcSaturateI8(128), 127, "saturate 128 -> 127");
    checkEq(hdcSaturateI8(100000), 127, "saturate far above -> 127");
    checkEq(hdcSaturateI8(-127), -127, "saturate min stays");
    checkEq(hdcSaturateI8(-128), -127, "saturate -128 -> -127");
    checkEq(hdcSaturateI8(-100000), -127, "saturate far below -> -127");

    checkEq(hdcMergeStep(127, 127), 127, "merge at +max toward +max");
    checkEq(hdcMergeStep(127, -1), 95, "merge at +max toward -1 (bounded 1/4 step)");
    checkEq(hdcMergeStep(-127, 1), -95, "merge at -max toward +1");
    checkEq(hdcMergeStep(0, 1), 1, "merge moves at least one LSB upward");
    checkEq(hdcMergeStep(0, -1), -1, "merge moves at least one LSB downward");
    checkEq(hdcMergeStep(1, 0), 0, "merge moves one LSB toward 0");
    checkEq(hdcMergeStep(127, 126), 126, "merge near +max stays in range");
    checkEq(hdcMergeStep(-127, -126), -126, "merge near -max stays in range");

    bool inRange = true, between = true;
    for (int p = -127; p <= 127; p += 7) {
      for (int c = -127; c <= 127; c += 7) {
        const int r = hdcMergeStep((int8_t)p, (int8_t)c);
        if (r < -127 || r > 127) inRange = false;
        const int lo = p < c ? p : c;
        const int hi = p < c ? c : p;
        if (r < lo || r > hi) between = false;
      }
    }
    check(inRange, "sweep: every merge result stays inside int8 [-127,127]");
    check(between, "sweep: every merge result stays between prototype and cue");
  }

  // ---- 1c. int32 dot: NEON vs scalar parity -----------------------------
  std::printf("\n[1c] int8 dot parity (NEON / scalar)\n");
  {
    int8_t v[5][kHdcDim];
    hdcEncodeText(kTaught, 42, v[0]);
    hdcEncodeText("강아지 이름이 뭐야?", 42, v[1]);
    hdcEncodeText("비트코인 시세 알려줘", 42, v[2]);
    hdcEncodeText("", 42, v[3]);
    uint64_t s = 0x1234567890ABCDEFull;
    for (int d = 0; d < kHdcDim; ++d) {
      s = hdcMix64(s + (uint64_t)d);
      v[4][d] = (int8_t)((int32_t)(s % 255u) - 127);
    }
    bool allEqual = true;
    long checked = 0;
    for (int i = 0; i < 5; ++i) {
      for (int j = 0; j < 5; ++j) {
        const int32_t fast = hdcDotI8(v[i], v[j], kHdcDim);
        const int32_t ref = hdcDotScalarI8(v[i], v[j], kHdcDim);
        if (fast != ref) allEqual = false;
        ++checked;
      }
    }
    std::printf("    %ld vector pairs compared (%s build)\n", checked,
#if defined(__ARM_NEON)
                "NEON"
#else
                "scalar"
#endif
    );
    check(allEqual, "hdcDotI8 == pure scalar reference on every pair (bit-identical int32)");
  }

  // ---- 2. novelty detection ----------------------------------------------
  std::printf("\n[2] novelty detection (WM)\n");
  {
    HdcMemory m;
    m.init(42);
    int8_t taught[kHdcDim];
    hdcEncodeText(kTaught, 42, taught);
    const int tag = m.remember(taught, kTaught);
    checkEq(m.wmUsed(), 1, "first observation allocates exactly one WM slot");
    checkEq(m.lastNovelty(), 1, "novelty flag set on the new slot");
    checkEq(m.ltmUsed(), 0, "nothing in LTM yet");

    const int tagAgain = m.remember(taught, kTaught);
    checkEq(m.wmUsed(), 1, "repeating the same input spawns no duplicate slot");
    checkEq(tagAgain, tag, "repeat matched the same tag");
    check(m.lastMatchPpm() >= kHdcMatchPpm, "exact repeat similarity >= novelty threshold");

    // Fresh store: a paraphrase must reinforce the slot, an unrelated sentence
    // must open a second one. (In the store above the paraphrase was already
    // the 3rd hit and consolidated, which section [3] covers.)
    HdcMemory p;
    p.init(42);
    const int pTag = p.remember(taught, kTaught);
    int8_t cue[kHdcDim];
    hdcEncodeText("강아지 이름이 뭐야?", 42, cue);
    const int cueTag = p.remember(cue, "강아지 이름이 뭐야?");
    const int paraphrasePpm = p.lastMatchPpm();
    checkEq(p.wmUsed(), 1, "paraphrase updated the existing cluster (no new slot)");
    checkEq(cueTag, pTag, "paraphrase kept the same tag");
    check(paraphrasePpm >= kHdcMatchPpm, "paraphrase similarity >= novelty threshold");

    int8_t other[kHdcDim];
    hdcEncodeText("비트코인 시세 알려줘", 42, other);
    const int otherTag = p.remember(other, "비트코인 시세 알려줘");
    checkEq(p.wmUsed(), 2, "unrelated sentence allocated a second WM slot");
    check(otherTag != pTag, "unrelated sentence got a different tag");
    check(p.lastMatchPpm() < kHdcMatchPpm, "unrelated similarity sits below the threshold");

    if (verbose) {
      std::printf("    paraphrase sim=%d ppm  unrelated sim=%d ppm  threshold=%d ppm\n",
                  paraphrasePpm, p.lastMatchPpm(), kHdcMatchPpm);
    }
  }

  // ---- 2b. novelty boundary ---------------------------------------------
  std::printf("\n[2b] novelty boundary (threshold %d ppm)\n", kHdcMatchPpm);
  {
    int8_t taught[kHdcDim];
    hdcEncodeText(kTaught, 42, taught);
    auto flip = [&](int8_t* out, int flips) {
      std::memcpy(out, taught, kHdcDim);
      for (int i = 0; i < flips; ++i) out[i] = (int8_t)-out[i];
    };

    HdcMemory a;
    a.init(42);
    const int tagA0 = a.remember(taught, kTaught);
    int8_t cue[kHdcDim];
    flip(cue, 358);
    const int simAbove = a.query(cue);
    const int tagA = a.remember(cue, "boundary-above");
    std::printf("   358 flipped dims -> %d ppm\n", simAbove);
    checkEq(simAbove, 300781, "358 flips -> exactly 300,781 ppm");
    check(simAbove >= kHdcMatchPpm, "just above the line is a match");
    checkEq(a.lastNovelty(), 0, "just above the line allocated nothing");
    checkEq(a.wmUsed(), 1, "just above the line kept one WM slot");
    checkEq(tagA, tagA0, "just above the line kept the tag");

    HdcMemory b;
    b.init(42);
    const int tagB0 = b.remember(taught, kTaught);
    flip(cue, 359);
    const int simBelow = b.query(cue);
    const int tagB = b.remember(cue, "boundary-below");
    std::printf("   359 flipped dims -> %d ppm\n", simBelow);
    checkEq(simBelow, 298828, "359 flips -> exactly 298,828 ppm");
    check(simBelow < kHdcMatchPpm, "just below the line is novel");
    checkEq(b.lastNovelty(), 1, "just below the line allocated a WM slot");
    checkEq(b.wmUsed(), 2, "just below the line added a second WM slot");
    check(tagB != tagB0, "just below the line got a new tag");
  }

  // ---- 3. consolidation WM -> LTM ----------------------------------------
  std::printf("\n[3] consolidation (WM -> LTM at %d hits)\n", kHdcConsolidateHits);
  {
    HdcMemory m;
    m.init(42);
    int8_t taught[kHdcDim];
    hdcEncodeText(kTaught, 42, taught);
    m.remember(taught, kTaught);
    m.remember(taught, kTaught);
    checkEq(m.wmUsed(), 1, "two observations still in WM");
    checkEq(m.ltmUsed(), 0, "not promoted before the 3rd hit");
    const int tag = m.remember(taught, kTaught);
    checkEq(m.promotions(), 1, "third observation promoted the item");
    checkEq(m.ltmUsed(), 1, "LTM now holds the item");
    checkEq(m.wmUsed(), 0, "WM slot freed after promotion");
    checkEq(m.lastMatchTier(), 2, "promotion left the match pointing at LTM");
    checkEq(m.lastMatchTag(), tag, "tag survived the promotion");
    check(std::strcmp(m.lastMatchLabel(), kTaught) == 0, "label survived the promotion");

    const int tag4 = m.remember(taught, kTaught);
    checkEq(tag4, tag, "further hits reinforce the LTM slot, not a new WM slot");
    checkEq(m.wmUsed(), 0, "no WM duplicate after consolidation");
    checkEq(m.ltmSlot(0).hits, kHdcConsolidateHits + 1, "plasticity counter kept counting");
  }

  // ---- 4. WM LRU eviction ------------------------------------------------
  std::printf("\n[4] WM LRU eviction (cap %d)\n", kHdcWmCap);
  {
    HdcMemory m;
    m.init(42);
    int firstTag = 0, secondTag = 0, newestTag = 0;
    for (int i = 0; i < kHdcWmCap + 1; ++i) {
      char text[32];
      makeDistinctText(i, text);
      int8_t hv[kHdcDim];
      hdcEncodeText(text, 42, hv);
      const int tag = m.remember(hv, text);
      if (i == 0) firstTag = tag;
      if (i == 1) secondTag = tag;
      if (i == kHdcWmCap) newestTag = tag;
    }
    checkEq(m.wmUsed(), kHdcWmCap, "WM stays at capacity");
    checkEq(m.evictions(), 1, "exactly one eviction for the 65th item");
    check(!m.containsTag(firstTag), "least recently used slot was evicted");
    check(m.containsTag(secondTag), "next-oldest slot retained");
    check(m.containsTag(newestTag), "newest slot retained");
    int occupied = 0;
    for (int i = 0; i < kHdcWmCap; ++i)
      if (m.wmSlot(i).occupied) ++occupied;
    checkEq(occupied, m.wmUsed(), "WM occupied slots == wmUsed (no arena overflow)");
  }

  // ---- 5. LTM LRU eviction -----------------------------------------------
  std::printf("\n[5] LTM LRU eviction (cap %d)\n", kHdcLtmCap);
  {
    HdcMemory m;
    m.init(42);
    int firstTag = 0;
    for (int i = 0; i < kHdcLtmCap; ++i) {
      char text[32];
      makeDistinctText(1000 + i, text);
      int8_t hv[kHdcDim];
      hdcEncodeText(text, 42, hv);
      for (int rep = 0; rep < kHdcConsolidateHits; ++rep) {
        const int tag = m.remember(hv, text);
        if (i == 0 && rep == 0) firstTag = tag;
      }
    }
    checkEq(m.ltmUsed(), kHdcLtmCap, "LTM filled to capacity");
    checkEq(m.wmUsed(), 0, "WM drained by consolidation");
    checkEq(m.promotions(), kHdcLtmCap, "one promotion per item");
    checkEq(m.evictions(), 0, "no eviction while LTM had a free slot");

    int newestTag = 0;
    char text[32];
    makeDistinctText(1000 + kHdcLtmCap, text);
    int8_t hv[kHdcDim];
    hdcEncodeText(text, 42, hv);
    for (int rep = 0; rep < kHdcConsolidateHits; ++rep) {
      const int tag = m.remember(hv, text);
      if (rep == 0) newestTag = tag;
    }
    checkEq(m.ltmUsed(), kHdcLtmCap, "LTM stays at capacity");
    checkEq(m.evictions(), 1, "promotion into a full LTM evicted one slot");
    check(!m.containsTag(firstTag), "oldest LTM item was evicted");
    check(m.containsTag(newestTag), "newly promoted item retained");
    int wmOcc = 0, ltmOcc = 0;
    for (int i = 0; i < kHdcWmCap; ++i)
      if (m.wmSlot(i).occupied) ++wmOcc;
    for (int i = 0; i < kHdcLtmCap; ++i)
      if (m.ltmSlot(i).occupied) ++ltmOcc;
    checkEq(wmOcc, m.wmUsed(), "WM occupied slots == wmUsed after 257 promotions");
    checkEq(ltmOcc, m.ltmUsed(), "LTM occupied slots == ltmUsed after 257 promotions");
  }

  // ---- 6. persistence round-trip ----------------------------------------
  std::printf("\n[6] persistence round-trip\n");
  {
    HdcMemory m;
    m.init(42);
    int8_t taught[kHdcDim];
    hdcEncodeText(kTaught, 42, taught);
    m.remember(taught, kTaught);
    m.remember(taught, kTaught);
    m.remember(taught, kTaught);
    int8_t cue[kHdcDim];
    hdcEncodeText("강아지 이름 콩이", 42, cue);
    m.remember(cue, "강아지 이름 콩이");

    static uint8_t blob[HdcMemory::serializedSize()];
    const size_t n = m.serialize(blob, sizeof(blob));
    checkEq((long)n, (long)sizeof(blob), "serialize wrote the whole arena");
    HdcMemory r;
    r.init(1);  // different seed: the blob must carry everything
    check(r.deserialize(blob, n), "deserialize accepted the blob");
    checkEq((long)r.stateHash(), (long)m.stateHash(), "restored state hash is identical");
    const int ppmM = m.query(taught);
    const int ppmR = r.query(taught);
    checkEq(ppmR, ppmM, "restored recall score is identical");
    checkEq(r.lastMatchTag(), m.lastMatchTag(), "restored match tag is identical");
    checkEq(r.ltmUsed(), m.ltmUsed(), "restored LTM occupancy is identical");
    checkEq(r.promotions(), m.promotions(), "restored promotion counter is identical");

    // Corrupt / truncated blobs must be rejected, not half-loaded.
    blob[8 + 64] ^= 0xFF;
    HdcMemory bad;
    bad.init(42);
    check(!bad.deserialize(blob, n - 4), "truncated blob rejected");
    blob[8 + 64] ^= 0xFF;
    uint8_t wrongMagic[HdcMemory::serializedSize()];
    std::memcpy(wrongMagic, blob, n);
    wrongMagic[0] = 'X';
    check(!bad.deserialize(wrongMagic, n), "wrong-magic blob rejected");
  }

  // ---- 7. query is read-only --------------------------------------------
  std::printf("\n[7] query is read-only (ablation-safe)\n");
  {
    HdcMemory m;
    m.init(42);
    int8_t taught[kHdcDim];
    hdcEncodeText(kTaught, 42, taught);
    m.remember(taught, kTaught);
    const int32_t hits0 = m.wmSlot(0).hits;
    const uint64_t used0 = m.wmSlot(0).lastUsedStep;
    const int promotions0 = m.promotions();
    const int evictions0 = m.evictions();
    int8_t cue[kHdcDim];
    hdcEncodeText("콩이", 42, cue);
    for (int i = 0; i < 10; ++i) m.query(cue);
    checkEq(m.wmSlot(0).hits, hits0, "query did not change hit count");
    checkEq((long)m.wmSlot(0).lastUsedStep, (long)used0, "query did not change the LRU key");
    checkEq(m.promotions(), promotions0, "query did not promote");
    checkEq(m.evictions(), evictions0, "query did not evict");
  }

  // ---- 8. zero heap allocation ------------------------------------------
  std::printf("\n[8] zero heap allocation after init()\n");
  {
    HdcMemory m;
    m.init(42);
    int8_t hv[kHdcDim];
    // Warm up anything the C++ runtime allocates lazily (none expected here).
    hdcEncodeText(kTaught, 42, hv);
    m.remember(hv, kTaught);
    const long before = gNews;
    int32_t sink = 0;
    for (int i = 0; i < 300; ++i) {
      char text[32];
      makeDistinctText(i, text);
      hdcEncodeText(text, 42, hv);
      sink += m.remember(hv, text);      // novelty, merge, consolidation, eviction
      sink += m.query(hv);               // scan of both tiers
      if ((i % 7) == 0) m.resetMatch();
    }
    const long after = gNews;
    checkEq(after - before, 0, "300x remember+query performed 0 heap allocations");
    check(sink != 0, "workload produced non-zero work (sink)");
  }

  // ---- 9. scripted suite (same one the Lab screen folds in) --------------
  std::printf("\n[9] runHdcMemoryGate()\n");
  {
    HdcGateReport g = runHdcMemoryGate(42);
    std::printf(
        "    pass=%d repro=%d/2 wmNovel=%d wmDup=%d consolidate=%d evict=%d persist=%d\n"
        "    boundary=%d dotParity=%d arena=%d\n"
        "    wm=%d ltm=%d promotions=%d evictions=%d maxSim=%d ppm\n",
        g.pass, g.reproIdentical, g.wmAfterNovel, g.wmAfterDuplicate, g.consolidateOk,
        g.evictOk, g.persistOk, g.boundaryOk, g.dotParityOk, g.arenaOk, g.wmUsed,
        g.ltmUsed, g.promotions, g.evictions, g.maxSimPpm);
    checkEq(g.reproRuns, 3, "reproducibility ran 3 times");
    checkEq(g.reproIdentical, 2, "3 runs produced identical HDC state hashes");
    checkEq(g.wmAfterNovel, 1, "novel input -> one WM slot");
    checkEq(g.wmAfterDuplicate, 1, "duplicate input -> still one WM slot");
    checkEq(g.consolidateOk, 1, "consolidation gate");
    checkEq(g.evictOk, 1, "LRU eviction gate (WM and LTM)");
    checkEq(g.persistOk, 1, "persistence gate");
    checkEq(g.boundaryOk, 1, "novelty boundary gate");
    checkEq(g.dotParityOk, 1, "dot parity gate");
    checkEq(g.arenaOk, 1, "fixed arena gate");
    checkEq(g.pass, 1, "runHdcMemoryGate reports pass");
  }

  // ---- 10. per-cue measurements (informational, -v) ----------------------
  if (verbose) {
    std::printf("\n[cue cosine vs the taught hypervector, seed 42]\n");
    const char* cues[] = {"강아지 이름이 뭐야?", "우리 강아지 이름", "콩이", "강아지 이름 알려줘",
                          "내 강아지 이름은?", "강아지 키우는 거 이름", "이름 뭐였지 강아지",
                          "콩이 맞아?", "우리 집 강아지 이름 기억해?", "강아지 이름 콩이"};
    const char* unrelated[] = {"오늘 날씨 어때", "비트코인 시세 알려줘", "내일 회의 몇 시야",
                               "고양이 사료 추천", "주식 시장 전망", "택배 언제 와",
                               "파이썬 리스트 정렬", "서울 지하철 막차", "커피 원두 추천",
                               "노래 추천해줘"};
    int8_t taught[kHdcDim], v[kHdcDim];
    hdcEncodeText(kTaught, 42, taught);
    for (int i = 0; i < 10; ++i) {
      hdcEncodeText(cues[i], 42, v);
      HdcMemory m;
      m.init(42);
      m.remember(taught, kTaught);
      m.query(v);
      std::printf("    cue %2d %7d ppm  %s\n", i + 1, m.lastMatchPpm(), cues[i]);
    }
    for (int i = 0; i < 10; ++i) {
      hdcEncodeText(unrelated[i], 42, v);
      HdcMemory m;
      m.init(42);
      m.remember(taught, kTaught);
      m.query(v);
      std::printf("    unrel %2d %7d ppm  %s\n", i + 1, m.lastMatchPpm(), unrelated[i]);
    }
  }

  std::printf("\n============================================================\n");
  if (gFailures == 0) {
    std::printf("ALL HDC GATES PASS\n");
    return 0;
  }
  std::printf("%d CHECK(S) FAILED\n", gFailures);
  return 1;
}
