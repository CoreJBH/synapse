// Synapse Stage 1 — LifeHD-style two-tier HDC memory (implementation).

#include "hdc_memory.h"

#include <cstring>

#if defined(__ARM_NEON)
#include <arm_neon.h>
#endif

namespace synapse {
namespace {

constexpr int32_t kHdcValueMax = 127;
constexpr int kMergeDiv = 4;  // prototype moves 1/4 of the way to the cue

uint64_t isqrt64(uint64_t x) {
  if (x == 0) return 0;
  uint64_t g = x;
  for (;;) {
    uint64_t ng = (g + x / g) >> 1;
    if (ng >= g) break;
    g = ng;
  }
  return g;
}

int decodeUtf8Internal(const char* s, uint32_t* out, int maxOut) {
  if (!s) return 0;
  const unsigned char* p = (const unsigned char*)s;
  int n = 0;
  while (*p && n < maxOut) {
    uint32_t cp = 0;
    int extra = 0;
    if (*p < 0x80) {
      cp = *p;
    } else if ((*p & 0xE0) == 0xC0) {
      cp = *p & 0x1F;
      extra = 1;
    } else if ((*p & 0xF0) == 0xE0) {
      cp = *p & 0x0F;
      extra = 2;
    } else if ((*p & 0xF8) == 0xF0) {
      cp = *p & 0x07;
      extra = 3;
    } else {
      ++p;  // invalid lead byte: skip, keeps decoding deterministic
      continue;
    }
    ++p;
    for (int i = 0; i < extra; ++i) {
      if ((*p & 0xC0) != 0x80) break;
      cp = (cp << 6) | (*p & 0x3F);
      ++p;
    }
    if (cp == ' ' || cp == '\t' || cp == '\n' || cp == '\r') continue;
    out[n++] = cp;
  }
  return n;
}

// One token contributes its own +-1 vector. No positional permutation on
// purpose: shared n-grams must land on the same dimensions, which is what makes
// a paraphrase similar and an unrelated sentence different.
void appendToken(int32_t* acc, uint64_t tokenId, int seed) {
  // A local xorshift64* stream keeps this function free of any global state.
  // Seeding matches the Rng helper in snn_core.cpp exactly (mix64 then four
  // warm-up draws), so the vectors are unchanged from the Stage 0 encoder.
  uint64_t s = hdcMix64(tokenId ^ ((uint64_t)(uint32_t)seed * 0x9E3779B97F4A7C15ull)) | 1ull;
  for (int room = 0; room < 4; ++room) {
    s ^= s >> 12;
    s ^= s << 25;
    s ^= s >> 27;
  }
  for (int d = 0; d < kHdcDim; ++d) {
    s ^= s >> 12;
    s ^= s << 25;
    s ^= s >> 27;
    uint32_t r = (uint32_t)((s * 2685821657736338717ull) >> 32);
    acc[d] += (r & 1u) ? 1 : -1;
  }
}

// Every QA text is built here so the test, the gate suite and the Lab screen
// describe one experiment.
constexpr const char* kTaught = "내 강아지 이름은 콩이야";
constexpr const char* kCue = "강아지 이름이 뭐야?";        // strongest paraphrase group
constexpr const char* kCue2 = "강아지 이름 콩이";          // 617,187 ppm
constexpr const char* kUnrelated = "비트코인 시세 알려줘";  // measured -9,765 ppm

// Deterministic distinct text: 8 Hangul syllables drawn from the full block.
// Two generated strings share a bigram with probability ~1e-4, so a generated
// pair is reliably "novel" to the HDC tier.
void makeDistinctText(int index, char* out) {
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

uint64_t fnvBytes(uint64_t h, const void* p, size_t n) {
  const uint8_t* b = (const uint8_t*)p;
  for (size_t i = 0; i < n; ++i) {
    h ^= b[i];
    h *= 1099511628211ull;
  }
  return h;
}

}  // namespace

// -------------------------------------------------------------------- codec
int hdcDecodeUtf8(const char* s, uint32_t* out, int maxOut) {
  return decodeUtf8Internal(s, out, maxOut);
}

uint64_t hdcMix64(uint64_t x) {
  x ^= x >> 33;
  x *= 0xff51afd7ed558ccdull;
  x ^= x >> 33;
  x *= 0xc4ceb9fe1a85ec53ull;
  x ^= x >> 33;
  return x;
}

int32_t hdcDotScalarI8(const int8_t* a, const int8_t* b, int n) {
  // Identical value to the NEON path: integer addition is associative and no
  // partial sum can overflow int32 (|sum| <= 1024 * 127^2 = 16.5e6).
  int32_t s = 0;
  for (int i = 0; i < n; ++i) s += (int32_t)a[i] * (int32_t)b[i];
  return s;
}

int32_t hdcDotI8(const int8_t* a, const int8_t* b, int n) {
#if defined(__ARM_NEON)
  int32x4_t acc = vdupq_n_s32(0);
  int i = 0;
  for (; i + 16 <= n; i += 16) {
    int8x16_t va = vld1q_s8(a + i);
    int8x16_t vb = vld1q_s8(b + i);
    int16x8_t lo = vmull_s8(vget_low_s8(va), vget_low_s8(vb));
    int16x8_t hi = vmull_s8(vget_high_s8(va), vget_high_s8(vb));
    // vpadalq_s16 adds adjacent int16 pairs into int32 lanes: exact, no
    // saturation possible (max |pair| = 2 * 127 * 127 = 32,258).
    acc = vpadalq_s16(acc, lo);
    acc = vpadalq_s16(acc, hi);
  }
  // Horizontal sum of the four exact int32 lanes. Written with vadd_s32 /
  // vget_lane so the same code compiles on armv7 NEON as well as arm64.
  int32x2_t pairSum = vadd_s32(vget_low_s32(acc), vget_high_s32(acc));
  int32_t s = vget_lane_s32(pairSum, 0) + vget_lane_s32(pairSum, 1);
  for (; i < n; ++i) s += (int32_t)a[i] * (int32_t)b[i];
  return s;
#else
  return hdcDotScalarI8(a, b, n);
#endif
}

int8_t hdcSaturateI8(int32_t value) {
  if (value > kHdcValueMax) return (int8_t)kHdcValueMax;
  if (value < -kHdcValueMax) return (int8_t)-kHdcValueMax;
  return (int8_t)value;
}

int8_t hdcMergeStep(int8_t prototype, int8_t cue) {
  const int32_t diff = (int32_t)cue - (int32_t)prototype;
  int32_t delta = diff / kMergeDiv;
  if (delta == 0 && diff != 0) delta = (diff > 0) ? 1 : -1;
  return hdcSaturateI8((int32_t)prototype + delta);
}

void hdcEncodeText(const char* utf8, int seed, int8_t out[kHdcDim]) {
  uint32_t cps[kMaxTokens];
  int n = hdcDecodeUtf8(utf8, cps, kMaxTokens);
  int32_t acc[kHdcDim];
  std::memset(acc, 0, sizeof(acc));
  for (int i = 0; i < n; ++i) {
    appendToken(acc, hdcMix64((uint64_t)cps[i] + 0x51ED2701ull), seed);
    if (i + 1 < n) appendToken(acc, hdcMix64(((uint64_t)cps[i] << 32) ^ (uint64_t)cps[i + 1]), seed);
  }
  if (n == 0) {
    for (int d = 0; d < kHdcDim; ++d) out[d] = (d & 1) ? -1 : 1;
    return;
  }
  for (int d = 0; d < kHdcDim; ++d) out[d] = acc[d] >= 0 ? 1 : -1;
}

// -------------------------------------------------------------------- memory
void HdcMemory::init(int seed) {
  std::memset(this, 0, sizeof(*this));
  seed_ = seed;
  lastTier_ = 0;
  lastSlot_ = -1;
  lastTag_ = -1;
  nextTag_ = 1;
}

int32_t HdcMemory::normSq(const int8_t* hv) {
  int32_t s = 0;
  for (int d = 0; d < kHdcDim; ++d) s += (int32_t)hv[d] * (int32_t)hv[d];
  return s;
}

void HdcMemory::copyLabel(HdcSlot& s, const char* label) {
  std::memset(s.label, 0, sizeof(s.label));
  if (!label) return;
  int n = 0;
  while (label[n] && n < kHdcLabelLen - 1) {
    s.label[n] = label[n];
    ++n;
  }
}

HdcMemory::Best HdcMemory::findBest(const int8_t* hv) const {
  Best best{0, -1, 0};
  const int32_t nq = normSq(hv);
  if (nq <= 0) return best;
  for (int tier = 1; tier <= 2; ++tier) {
    const HdcSlot* slots = (tier == 1) ? wm_ : ltm_;
    const int cap = (tier == 1) ? kHdcWmCap : kHdcLtmCap;
    for (int i = 0; i < cap; ++i) {
      const HdcSlot& s = slots[i];
      if (!s.occupied || s.normSq <= 0) continue;
      const int64_t dot = hdcDotI8(hv, s.hv, kHdcDim);
      const uint64_t den = isqrt64((uint64_t)nq * (uint64_t)s.normSq);
      int32_t ppm = den ? (int32_t)((dot * 1000000) / (int64_t)den) : 0;
      if (ppm > 1000000) ppm = 1000000;
      if (ppm < -1000000) ppm = -1000000;
      // Strictly greater, so a tie is won by the earliest slot: deterministic.
      if (best.tier == 0 || ppm > best.ppm) {
        best.tier = tier;
        best.slot = i;
        best.ppm = ppm;
      }
    }
  }
  return best;
}

int HdcMemory::lruSlot(const HdcSlot* slots, int cap) {
  int best = 0;
  for (int i = 0; i < cap; ++i) {
    if (!slots[i].occupied) continue;
    if (best < 0 || !slots[best].occupied || slots[i].lastUsedStep < slots[best].lastUsedStep) {
      best = i;
    }
  }
  return best;
}

void HdcMemory::prepareSlot(HdcSlot& s, const int8_t* hv, const char* label) {
  std::memset(&s, 0, sizeof(s));
  std::memcpy(s.hv, hv, (size_t)kHdcDim);
  s.normSq = normSq(s.hv);
  s.tagId = nextTag_++;
  s.hits = 1;
  s.support = 1;
  s.lastUsedStep = step_;
  s.occupied = 1;
  copyLabel(s, label);
}

void HdcMemory::mergeInto(HdcSlot& s, const int8_t* hv) {
  for (int d = 0; d < kHdcDim; ++d) s.hv[d] = hdcMergeStep(s.hv[d], hv[d]);
  s.normSq = normSq(s.hv);
}

void HdcMemory::promote(int wmIndex) {
  int dst = -1;
  for (int i = 0; i < kHdcLtmCap; ++i) {
    if (!ltm_[i].occupied) {
      dst = i;
      break;
    }
  }
  if (dst < 0) {
    dst = lruSlot(ltm_, kHdcLtmCap);
    ++evictions_;
    --ltmUsed_;
  }
  std::memcpy(&ltm_[dst], &wm_[wmIndex], sizeof(HdcSlot));
  std::memset(&wm_[wmIndex], 0, sizeof(HdcSlot));
  --wmUsed_;
  ++ltmUsed_;
  ++promotions_;
  lastTier_ = 2;
  lastSlot_ = dst;
  lastTag_ = ltm_[dst].tagId;
}

int HdcMemory::remember(const int8_t* hv, const char* label) {
  const Best b = findBest(hv);
  lastMaxPpm_ = b.ppm;
  ++step_;

  if (b.tier != 0 && b.ppm >= kHdcMatchPpm) {
    HdcSlot& s = (b.tier == 1) ? wm_[b.slot] : ltm_[b.slot];
    mergeInto(s, hv);
    ++s.hits;
    ++s.support;
    s.lastUsedStep = step_;
    const int tag = s.tagId;
    lastNovelty_ = 0;
    lastTier_ = b.tier;
    lastSlot_ = b.slot;
    lastTag_ = tag;
    lastMatchPpm_ = b.ppm;
    if (b.tier == 1 && s.hits >= kHdcConsolidateHits) promote(b.slot);
    return tag;
  }

  // Novel: take a free WM slot, or evict the least recently used one.
  int idx = -1;
  for (int i = 0; i < kHdcWmCap; ++i) {
    if (!wm_[i].occupied) {
      idx = i;
      break;
    }
  }
  if (idx < 0) {
    idx = lruSlot(wm_, kHdcWmCap);
    ++evictions_;
    --wmUsed_;  // the slot being overwritten was occupied
  }
  prepareSlot(wm_[idx], hv, label);
  ++wmUsed_;
  lastNovelty_ = 1;
  lastTier_ = 1;
  lastSlot_ = idx;
  lastTag_ = wm_[idx].tagId;
  lastMatchPpm_ = b.ppm;
  return wm_[idx].tagId;
}

int HdcMemory::query(const int8_t* hv) {
  const Best b = findBest(hv);
  lastMaxPpm_ = b.ppm;
  lastTier_ = b.tier;
  lastSlot_ = b.slot;
  lastMatchPpm_ = b.ppm;
  lastTag_ = -1;
  if (b.tier == 1) lastTag_ = wm_[b.slot].tagId;
  if (b.tier == 2) lastTag_ = ltm_[b.slot].tagId;
  return b.ppm;
}

void HdcMemory::resetMatch() {
  lastTier_ = 0;
  lastSlot_ = -1;
  lastTag_ = -1;
  lastMatchPpm_ = 0;
}

const char* HdcMemory::lastMatchLabel() const {
  if (lastTier_ == 1 && lastSlot_ >= 0 && lastSlot_ < kHdcWmCap) return wm_[lastSlot_].label;
  if (lastTier_ == 2 && lastSlot_ >= 0 && lastSlot_ < kHdcLtmCap) return ltm_[lastSlot_].label;
  return "";
}

bool HdcMemory::containsTag(int tag) const {
  if (tag <= 0) return false;
  for (int i = 0; i < kHdcWmCap; ++i)
    if (wm_[i].occupied && wm_[i].tagId == tag) return true;
  for (int i = 0; i < kHdcLtmCap; ++i)
    if (ltm_[i].occupied && ltm_[i].tagId == tag) return true;
  return false;
}

uint64_t HdcMemory::stateHash() const {
  // Whole-object hash: init() zeroes every byte (padding included) and each
  // update only touches members, so the bytes are fully determined by state.
  return fnvBytes(1469598103934665603ull, this, sizeof(*this));
}

size_t HdcMemory::serialize(uint8_t* out, size_t cap) const {
  const size_t need = serializedSize();
  if (!out || cap < need) return 0;
  std::memcpy(out, "H2T1", 4);
  const int32_t bytes = (int32_t)sizeof(HdcMemory);
  std::memcpy(out + 4, &bytes, 4);
  std::memcpy(out + 8, this, sizeof(*this));
  return need;
}

bool HdcMemory::deserialize(const uint8_t* in, size_t len) {
  if (!in || len != serializedSize()) return false;
  if (std::memcmp(in, "H2T1", 4) != 0) return false;
  int32_t bytes = 0;
  std::memcpy(&bytes, in + 4, 4);
  if ((size_t)bytes != sizeof(HdcMemory)) return false;
  std::memcpy(this, in + 8, sizeof(*this));
  if (wmUsed_ < 0 || wmUsed_ > kHdcWmCap) return false;
  if (ltmUsed_ < 0 || ltmUsed_ > kHdcLtmCap) return false;
  if (lastTier_ < 0 || lastTier_ > 2) return false;
  if (lastTier_ == 1 && (lastSlot_ < 0 || lastSlot_ >= kHdcWmCap)) return false;
  if (lastTier_ == 2 && (lastSlot_ < 0 || lastSlot_ >= kHdcLtmCap)) return false;
  if (lastTier_ == 0) lastSlot_ = -1;
  wm_[kHdcWmCap - 1].label[kHdcLabelLen - 1] = '\0';
  ltm_[kHdcLtmCap - 1].label[kHdcLabelLen - 1] = '\0';
  return true;
}

// ---------------------------------------------------------------------- gate
HdcGateReport runHdcMemoryGate(int seed) {
  HdcGateReport g;
  std::memset(&g, 0, sizeof(g));
  g.reproRuns = 3;
  g.arenaOk = 1;

  int8_t taught[kHdcDim];
  hdcEncodeText(kTaught, seed, taught);

  // ---- novelty / duplicate / consolidation
  HdcMemory m;
  m.init(seed);
  const int tag1 = m.remember(taught, kTaught);
  g.wmAfterNovel = m.wmUsed();
  const int tag2 = m.remember(taught, kTaught);
  g.wmAfterDuplicate = m.wmUsed();
  g.maxSimPpm = m.lastMatchPpm();
  const bool dupSameSlot = (tag1 == tag2) && (m.lastMatchTier() == 1);
  m.remember(taught, kTaught);  // third hit -> WM -> LTM
  g.consolidateOk = (m.promotions() == 1 && m.ltmUsed() == 1 && m.wmUsed() == 0 &&
                     m.lastMatchTier() == 2 && dupSameSlot)
                        ? 1
                        : 0;
  g.wmUsed = m.wmUsed();
  g.ltmUsed = m.ltmUsed();
  g.promotions = m.promotions();
  g.evictions = m.evictions();

  // ---- novelty boundary: cosine just above / just below kHdcMatchPpm
  // With a ±1 prototype and a ±1 cue, flipping f dimensions gives exactly
  // 1,000,000 - 2f*1e6/1024 ppm. f=358 -> 300,781 (matches), f=359 -> 298,828
  // (novel), so the two cases straddle the 300,000 ppm threshold.
  {
    constexpr int kFlipsAbove = 358;
    constexpr int kFlipsBelow = 359;
    auto flip = [&](int8_t* out, int flips) {
      std::memcpy(out, taught, (size_t)kHdcDim);
      for (int i = 0; i < flips; ++i) out[i] = (int8_t)-out[i];
    };
    HdcMemory above;
    above.init(seed);
    const int tag0 = above.remember(taught, kTaught);
    int8_t cue[kHdcDim];
    flip(cue, kFlipsAbove);
    const int simAbove = above.query(cue);
    const int tagAbove = above.remember(cue, "boundary-above");
    const bool matched = (simAbove >= kHdcMatchPpm && simAbove < kHdcMatchPpm + 2000 &&
                          above.lastNovelty() == 0 && above.wmUsed() == 1 &&
                          tagAbove == tag0);

    HdcMemory below;
    below.init(seed);
    below.remember(taught, kTaught);
    flip(cue, kFlipsBelow);
    const int simBelow = below.query(cue);
    const int tagBelow = below.remember(cue, "boundary-below");
    const bool novel = (simBelow < kHdcMatchPpm && simBelow > kHdcMatchPpm - 2000 &&
                        below.lastNovelty() == 1 && below.wmUsed() == 2 && tagBelow != tag0);
    g.boundaryOk = (matched && novel) ? 1 : 0;
  }

  // ---- NEON vs scalar dot parity (on x86 both paths are the scalar one; on an
  // arm device this compares the real NEON path with the reference loop).
  {
    int8_t v[4][kHdcDim];
    hdcEncodeText(kTaught, seed, v[0]);
    hdcEncodeText(kCue, seed, v[1]);
    hdcEncodeText(kCue2, seed, v[2]);
    hdcEncodeText(kUnrelated, seed, v[3]);
    bool ok = true;
    for (int i = 0; i < 4; ++i) {
      for (int j = 0; j < 4; ++j) {
        const int32_t neon = hdcDotI8(v[i], v[j], kHdcDim);
        const int32_t scalar = hdcDotScalarI8(v[i], v[j], kHdcDim);
        if (neon != scalar) ok = false;
      }
    }
    g.dotParityOk = ok ? 1 : 0;
  }

  // ---- persistence round-trip (same object state -> same recall)
  {
    static uint8_t blob[HdcMemory::serializedSize()];
    const size_t n = m.serialize(blob, sizeof(blob));
    HdcMemory r;
    r.init(seed + 1);
    const bool loaded = (n == sizeof(blob)) && r.deserialize(blob, n);
    const bool sameHash = loaded && (r.stateHash() == m.stateHash());
    const int tagBefore = m.lastMatchTag();
    const int tagLoaded = r.lastMatchTag();
    const int ppmM = m.query(taught);
    const int ppmR = r.query(taught);
    g.persistOk = (sameHash && tagBefore == tagLoaded && ppmM == ppmR &&
                   r.lastMatchTag() == tagBefore)
                      ? 1
                      : 0;
  }

  // ---- WM LRU eviction: 65 novel items, the oldest must be gone
  {
    HdcMemory w;
    w.init(seed);
    int firstTag = 0, secondTag = 0, lastTag = 0;
    int evictBefore = 0;
    for (int i = 0; i < kHdcWmCap + 1; ++i) {
      char text[32];
      makeDistinctText(i, text);
      int8_t hv[kHdcDim];
      hdcEncodeText(text, seed, hv);
      const int tag = w.remember(hv, text);
      if (i == 0) firstTag = tag;
      if (i == 1) secondTag = tag;
      if (i == kHdcWmCap) lastTag = tag;
      evictBefore = w.evictions();
    }
    g.evictOk = (w.wmUsed() == kHdcWmCap && evictBefore == 1 && !w.containsTag(firstTag) &&
                 w.containsTag(secondTag) && w.containsTag(lastTag))
                    ? 1
                    : 0;
    int occupied = 0;
    for (int i = 0; i < kHdcWmCap; ++i)
      if (w.wmSlot(i).occupied) ++occupied;
    if (occupied != w.wmUsed()) g.arenaOk = 0;
  }

  // ---- LTM evacuation: 256 promotions fill LTM, the 257th evicts the oldest
  {
    HdcMemory l;
    l.init(seed);
    int firstTag = 0, lastTag = 0;
    for (int i = 0; i < kHdcLtmCap; ++i) {
      char text[32];
      makeDistinctText(1000 + i, text);
      int8_t hv[kHdcDim];
      hdcEncodeText(text, seed, hv);
      for (int rep = 0; rep < kHdcConsolidateHits; ++rep) {
        const int tag = l.remember(hv, text);
        if (i == 0 && rep == 0) firstTag = tag;
      }
    }
    const bool full = (l.ltmUsed() == kHdcLtmCap && l.wmUsed() == 0 &&
                       l.promotions() == kHdcLtmCap && l.evictions() == 0);
    for (int rep = 0; rep < kHdcConsolidateHits; ++rep) {
      char text[32];
      makeDistinctText(1000 + kHdcLtmCap, text);
      int8_t hv[kHdcDim];
      hdcEncodeText(text, seed, hv);
      const int tag = l.remember(hv, text);
      if (rep == 0) lastTag = tag;
    }
    const bool evicted = (l.ltmUsed() == kHdcLtmCap && l.wmUsed() == 0 &&
                          l.evictions() == 1 && !l.containsTag(firstTag) && l.containsTag(lastTag));
    if (!(full && evicted)) g.evictOk = 0;
    int wmOcc = 0, ltmOcc = 0;
    for (int i = 0; i < kHdcWmCap; ++i)
      if (l.wmSlot(i).occupied) ++wmOcc;
    for (int i = 0; i < kHdcLtmCap; ++i)
      if (l.ltmSlot(i).occupied) ++ltmOcc;
    if (wmOcc != l.wmUsed() || ltmOcc != l.ltmUsed()) g.arenaOk = 0;
  }

  // ---- 3 identical scripted runs -> identical state hash
  {
    uint64_t h[3] = {0, 0, 0};
    for (int run = 0; run < 3; ++run) {
      HdcMemory d;
      d.init(seed);
      int8_t hv[kHdcDim];
      // teach order: kTaught (x3, consolidates), comments, then a paraphrase.
      hdcEncodeText(kTaught, seed, hv);
      d.remember(hv, kTaught);
      d.remember(hv, kTaught);
      d.remember(hv, kTaught);
      hdcEncodeText(kCue2, seed, hv);
      d.remember(hv, kCue2);
      hdcEncodeText(kCue, seed, hv);
      d.remember(hv, kCue);
      hdcEncodeText(kUnrelated, seed, hv);
      d.remember(hv, kUnrelated);
      d.query(hv);
      h[run] = d.stateHash();
    }
    g.reproIdentical = 0;
    if (h[1] == h[0]) ++g.reproIdentical;
    if (h[2] == h[0]) ++g.reproIdentical;
  }

  g.pass = (g.reproIdentical == 2 && g.wmAfterNovel == 1 && g.wmAfterDuplicate == 1 &&
            g.consolidateOk == 1 && g.evictOk == 1 && g.persistOk == 1 &&
            g.boundaryOk == 1 && g.dotParityOk == 1 && g.arenaOk == 1)
               ? 1
               : 0;
  return g;
}

}  // namespace synapse
