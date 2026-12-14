// Synapse Stage 1 — LifeHD-style two-tier HDC associative memory.
//
// Working Memory (WM, 64 slots) holds what was just seen; items that are seen
// repeatedly (>= kHdcConsolidateHits matches) are consolidated into Long-Term
// Memory (LTM, 256 slots). Both tiers evict their least-recently-used slot when
// full, so the store forgets instead of growing without bound.
//
// Fixed-point contract (same as the SNN core: no float anywhere)
// -------------------------------------------------------------
//   hypervector element : int8_t, quantized to [-127, 127]
//   similarity          : int32_t parts-per-million, integer isqrt
//   dot product         : int32_t, exact in scalar and NEON paths
//                         (|sum| <= 1024 * 127 * 127 = 16.5e6 << INT32_MAX,
//                          and integer addition is associative, so the NEON
//                          pairwise accumulation is bit-identical to scalar)
//
// Nothing is allocated after init(): both tiers live inside HdcMemory, whose
// whole footprint is fixed at compile time (~389 KB including labels).

#pragma once

#include <cstdint>
#include <cstddef>

namespace synapse {

// ---------------------------------------------------------------- dimensions
constexpr int kHdcDim             = 1024;  // hypervector dimensions (= bytes, int8)
constexpr int kHdcWmCap           = 64;    // Working Memory slots
constexpr int kHdcLtmCap          = 256;   // Long-Term Memory slots
constexpr int kHdcConsolidateHits = 3;     // a WM item seen this often moves to LTM
constexpr int kHdcLabelLen        = 160;   // UTF-8 payload label kept per slot
constexpr int kMaxTokens          = 96;    // tokens taken from one input string

// Novelty threshold, measured on the QA fixture with seed 42 (cosine ppm):
//   paraphrases of the taught fact 287,109 .. 617,187
//   unrelated sentences                0 .. 215,000 (max: 214,843)
// 300,000 sits inside the measured gap: one weak paraphrase (287,109) is
// treated as novel by the HDC tier while every unrelated sentence is.
constexpr int kHdcMatchPpm = 300000;

// ---------------------------------------------------------------- codec
// Deterministic text -> bipolar (+-1) hypervector, identical to the encoder the
// SNN layer already used: UTF-8 codepoints -> unigrams + adjacent bigrams, each
// hashed to a +-1 vector, bundled, sign taken.
void hdcEncodeText(const char* utf8, int seed, int8_t out[kHdcDim]);

// UTF-8 -> codepoints, whitespace dropped. Returns the count (<= maxOut).
int hdcDecodeUtf8(const char* utf8, uint32_t* out, int maxOut);

// Shared 64-bit mixer (xorshift-style finalizer) used by the encoder and the
// core RNG seeding, so a build on any CPU hashes identically.
uint64_t hdcMix64(uint64_t x);

// Exact int8 dot product. NEON (arm64/armv7) and scalar return the same int32.
int32_t hdcDotI8(const int8_t* a, const int8_t* b, int n);

// Pure scalar reference dot (never uses NEON). On arm64 the gate compares it
// with hdcDotI8 and requires bit-identical int32 results.
int32_t hdcDotScalarI8(const int8_t* a, const int8_t* b, int n);

// int8 saturation and the bounded one-step merge the prototype uses. Exposed
// so the gate can test the clamp edges directly instead of hoping a workload
// reaches them.
int8_t hdcSaturateI8(int32_t value);
int8_t hdcMergeStep(int8_t prototype, int8_t cue);

// ---------------------------------------------------------------- slots
// 16-byte aligned so a NEON vld1q_s8 of hv[] never straddles a cache line in a
// way that differs between elements, and so slot addresses stay aligned.
struct alignas(16) HdcSlot {
  int8_t   hv[kHdcDim];          // quantized prototype, int8 [-127, 127]
  int32_t  tagId;                // stable id assigned when the slot was created
  int32_t  hits;                 // presentations that matched this prototype
  int32_t  support;              // total presentations folded in (== hits now)
  int32_t  normSq;               // sum(hv^2), cached so cosine is one dot + isqrt
  uint64_t lastUsedStep;         // LRU key, from HdcMemory::step_
  char     label[kHdcLabelLen];  // payload preview (UTF-8, NUL-terminated)
  uint8_t  occupied;             // 0 = free slot
  uint8_t  pad[7];               // sizeof(HdcSlot) == 1216 (16 * 76)
};

static_assert(offsetof(HdcSlot, hv) == 0, "hv must start the slot (NEON alignment)");
static_assert(sizeof(HdcSlot) % 16 == 0, "HdcSlot must stay 16-byte aligned");

// Result of the pure HDC gate suite (runHdcMemoryGate). Folded into GateReport.
struct HdcGateReport {
  int pass;
  int reproRuns;        // 3
  int reproIdentical;   // runs whose state hash matched run 0 (2 required)
  int wmAfterNovel;     // WM occupancy after one novel item (1 required)
  int wmAfterDuplicate; // WM occupancy after the identical item again (1 required)
  int consolidateOk;    // 3rd hit promoted WM -> LTM, WM slot freed
  int evictOk;          // 65th novel item evicted the LRU WM slot
  int persistOk;        // serialize -> new object -> deserialize -> same recall
  int boundaryOk;       // 300,781 ppm matches, 298,828 ppm is novel
  int dotParityOk;      // hdcDotI8 == pure scalar reference (NEON vs scalar)
  int arenaOk;          // occupied slots == wmUsed/ltmUsed after churn
  int wmUsed;           // end state of the scripted run
  int ltmUsed;
  int promotions;
  int evictions;
  int maxSimPpm;        // similarity of the fixture's strongest paraphrase
};

// ---------------------------------------------------------------- memory
class HdcMemory {
 public:
  // Clear both tiers. No allocation: everything is already inside `this`.
  void init(int seed);

  // Observe one encoded hypervector.
  //   * max cosine >= kHdcMatchPpm -> reinforce that slot (and consolidate a WM
  //     slot on its kHdcConsolidateHits-th hit).
  //   * otherwise -> allocate a WM slot, evicting the LRU WM slot if full.
  // Returns the slot's stable tagId (> 0).
  int remember(const int8_t* hv, const char* label);

  // Read-only similarity probe: returns the best cosine over both tiers and
  // records the match (tier/slot/tag/ppm). It never changes a slot.
  int query(const int8_t* hv);

  // Forget the last match (used when a recall has nothing to score).
  void resetMatch();

  // ------------------------------------------------------------- telemetry
  int wmUsed() const { return wmUsed_; }
  int ltmUsed() const { return ltmUsed_; }
  int promotions() const { return promotions_; }
  int evictions() const { return evictions_; }
  int lastNovelty() const { return lastNovelty_; }   // 1 = the last remember was novel
  int32_t lastMaxPpm() const { return lastMaxPpm_; }
  int lastMatchTier() const { return lastTier_; }    // 0 none, 1 WM, 2 LTM
  int lastMatchSlot() const { return lastSlot_; }
  int lastMatchTag() const { return lastTag_; }
  int32_t lastMatchPpm() const { return lastMatchPpm_; }
  const char* lastMatchLabel() const;

  // ------------------------------------------------------------- inspect
  const HdcSlot& wmSlot(int i) const { return wm_[i]; }
  const HdcSlot& ltmSlot(int i) const { return ltm_[i]; }
  bool containsTag(int tag) const;                   // test helper

  // ------------------------------------------------------------- persistence
  uint64_t stateHash() const;
  static constexpr size_t serializedSize() { return 8 + sizeof(HdcMemory); }
  size_t serialize(uint8_t* out, size_t cap) const;
  bool deserialize(const uint8_t* in, size_t len);

 private:
  struct Best {
    int tier;    // 0 none, 1 WM, 2 LTM
    int slot;
    int32_t ppm;
  };
  Best findBest(const int8_t* hv) const;
  static int lruSlot(const HdcSlot* slots, int cap);
  void prepareSlot(HdcSlot& s, const int8_t* hv, const char* label);
  static void mergeInto(HdcSlot& s, const int8_t* hv);
  static int32_t normSq(const int8_t* hv);
  void promote(int wmIndex);
  void copyLabel(HdcSlot& s, const char* label);

  HdcSlot  wm_[kHdcWmCap];
  HdcSlot  ltm_[kHdcLtmCap];
  int32_t  wmUsed_;
  int32_t  ltmUsed_;
  int32_t  nextTag_;
  int32_t  promotions_;
  int32_t  evictions_;
  int32_t  seed_;
  int32_t  lastTier_;
  int32_t  lastSlot_;
  int32_t  lastTag_;
  int32_t  lastNovelty_;
  int32_t  lastMatchPpm_;
  int32_t  lastMaxPpm_;
  uint64_t step_;
};

// The Stage 1 gate suite on a fresh HdcMemory. Deterministic and allocation-free.
HdcGateReport runHdcMemoryGate(int seed);

}  // namespace synapse
