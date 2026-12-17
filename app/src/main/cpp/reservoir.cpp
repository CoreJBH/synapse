// Synapse Stage 2 — LSM reservoir implementation. See reservoir.h.
//
// Step order, every timestep:
//   1. decaySynapses()   vector kernel: I_syn = ash8(I_syn * 0.586)
//   2. updateNoise()     scalar: 1024 values in [-kResNoiseQ8, +kResNoiseQ8]
//   3. updateMembranes() vector kernel: V -= ash8(V*leak); V += I_syn + drive
//                        + noise, then a shared scalar epilogue applies the
//                        refractory shunt, the adaptive threshold and the
//                        spike decision
//   4. deliverSpikes()   event-driven scalar: only firing neurons walk their
//                        16 CSR synapses (160-3,200 MAC/step at 1-20 % rate)
//   5. updateTraces()    vector kernel: r_i(t) leaky integration + slow
//                        baseline, feature = r - slow
//   6. readout feature accumulation (two-half temporal projection)
//
// The vector kernels have an arm_neon.h body and, on a host without NEON, a
// GCC/Clang vector-extension body with identical lane semantics. Everything
// data-dependent (spike order, CSR walk, RNG, thresholds) stays scalar in both
// paths, so "scalar vs vector" compares exactly the arithmetic that differs:
// the decay/integration rounding. On the phone the same code compiles to real
// NEON; reservoir_gate_test prints which body it ran.

#include "reservoir.h"

#include <cstring>
#include <cstdio>

#if defined(__ARM_NEON) || defined(__ARM_NEON__)
#include <arm_neon.h>
#define SY_RES_NEON 1
#else
#define SY_RES_NEON 0
#endif

namespace synapse {
namespace {

constexpr int64_t kQ16 = 1 << 16;
constexpr int32_t kResBlobMagic = 0x534C3252;  // 'R','2','L','S'

// Arithmetic right shift (floor) — the exact integer meaning of vshrq_n_s32.
// Written explicitly so the scalar reference never depends on the compiler's
// choice for >> on a negative value.
inline int32_t ash(int32_t x, int k) {
  return x >= 0 ? (int32_t)(x >> k)
                : (int32_t)(-((((int64_t)0 - (int64_t)x) + ((int64_t)1 << k) - 1) >> k));
}
inline int32_t ash8(int32_t x) { return ash(x, 8); }

inline int32_t clampI32(int32_t v, int32_t lo, int32_t hi, int32_t* sat) {
  if (v < lo) {
    if (sat) ++*sat;
    return lo;
  }
  if (v > hi) {
    if (sat) ++*sat;
    return hi;
  }
  return v;
}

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

// xorshift64*, the same generator the SNN core uses, kept local so
// reservoir.cpp does not depend back on snn_core.h.
struct ResRng {
  uint64_t s;
  void seed(uint64_t x) {
    s = hdcMix64(x ^ 0x9E3779B97F4A7C15ull) | 1ull;
    for (int i = 0; i < 4; ++i) next();
  }
  uint32_t next() {
    s ^= s >> 12;
    s ^= s << 25;
    s ^= s >> 27;
    return (uint32_t)((s * 2685821657736338717ull) >> 32);
  }
};

struct Hasher {
  uint64_t h = 1469598103934665603ull;
  void bytes(const void* p, size_t n) {
    const uint8_t* b = (const uint8_t*)p;
    for (size_t i = 0; i < n; ++i) {
      h ^= b[i];
      h *= 1099511628211ull;
    }
  }
};

// ------------------------------------------------------------ vector layer
// One kernel body, two backends. Every operation is element-wise and exact
// (add, subtract, multiply by a constant, arithmetic shift), so lane order and
// the horizontal sum cannot change the integer result.
#if SY_RES_NEON
using SyV4 = int32x4_t;
inline SyV4 sySet1(int32_t k) { return vdupq_n_s32(k); }
inline SyV4 syLoad(const int32_t* p) { return vld1q_s32(p); }
inline void syStore(int32_t* p, SyV4 v) { vst1q_s32(p, v); }
inline SyV4 syAdd(SyV4 a, SyV4 b) { return vaddq_s32(a, b); }
inline SyV4 sySub(SyV4 a, SyV4 b) { return vsubq_s32(a, b); }
inline SyV4 syMul(SyV4 a, SyV4 b) { return vmulq_s32(a, b); }
inline SyV4 syMulK(SyV4 a, int32_t k) { return vmulq_n_s32(a, k); }
inline SyV4 syShr8(SyV4 a) { return vshrq_n_s32(a, 8); }
inline SyV4 syShr7(SyV4 a) { return vshrq_n_s32(a, 7); }
inline SyV4 syShr6(SyV4 a) { return vshrq_n_s32(a, 6); }
inline SyV4 syMin(SyV4 a, SyV4 b) { return vminq_s32(a, b); }
inline SyV4 syMax(SyV4 a, SyV4 b) { return vmaxq_s32(a, b); }
inline int32_t syHsum(SyV4 a) {
  const int32x2_t lo = vadd_s32(vget_low_s32(a), vget_high_s32(a));
  const int32x2_t s = vpadd_s32(lo, lo);
  return vget_lane_s32(s, 0);
}
#else
// GCC/Clang vector extension: the same four-lane int32 arithmetic NEON does.
// The shift is written with floor semantics so the fallback cannot flatter the
// comparison against the scalar path.
using SyV4 = int32_t __attribute__((vector_size(16)));
inline SyV4 sySet1(int32_t k) { return SyV4{k, k, k, k}; }
inline SyV4 syLoad(const int32_t* p) { return *(const SyV4*)(const void*)p; }
inline void syStore(int32_t* p, SyV4 v) { *(SyV4*)(void*)p = v; }
inline SyV4 syAdd(SyV4 a, SyV4 b) { return a + b; }
inline SyV4 sySub(SyV4 a, SyV4 b) { return a - b; }
inline SyV4 syMul(SyV4 a, SyV4 b) { return a * b; }
inline SyV4 syMulK(SyV4 a, int32_t k) { return a * sySet1(k); }
inline SyV4 syShr(SyV4 a, int k) {
  SyV4 out;
  for (int i = 0; i < 4; ++i) out[i] = ash(a[i], k);
  return out;
}
inline SyV4 syShr8(SyV4 a) { return syShr(a, 8); }
inline SyV4 syShr7(SyV4 a) { return syShr(a, 7); }
inline SyV4 syShr6(SyV4 a) { return syShr(a, 6); }
inline SyV4 syMin(SyV4 a, SyV4 b) {
  SyV4 out;
  for (int i = 0; i < 4; ++i) out[i] = a[i] < b[i] ? a[i] : b[i];
  return out;
}
inline SyV4 syMax(SyV4 a, SyV4 b) {
  SyV4 out;
  for (int i = 0; i < 4; ++i) out[i] = a[i] > b[i] ? a[i] : b[i];
  return out;
}
inline int32_t syHsum(SyV4 a) { return a[0] + a[1] + a[2] + a[3]; }
#endif

// ------------------------------------------------------------ kernels
// (definitions live at file scope so both step paths call the same code)
void kDecayScalar(int32_t* iSyn) {
  for (int i = 0; i < kResN; ++i) iSyn[i] = ash8(iSyn[i] * kResSynDecayQ8);
}
void kDecayVector(int32_t* iSyn) {
  for (int i = 0; i < kResN; i += 4) {
    syStore(iSyn + i, syShr8(syMulK(syLoad(iSyn + i), kResSynDecayQ8)));
  }
}

void kMembraneScalar(const int32_t* iSyn, const int32_t* drive, const int32_t* noise,
                     int32_t* v) {
  for (int i = 0; i < kResN; ++i) {
    int32_t vv = v[i];
    vv -= ash8(vv * kResLeakQ8);
    vv += iSyn[i];
    vv += drive[i];
    vv += noise[i];
    v[i] = vv;
  }
}
void kMembraneVector(const int32_t* iSyn, const int32_t* drive, const int32_t* noise,
                     int32_t* v) {
  for (int i = 0; i < kResN; i += 4) {
    SyV4 vv = syLoad(v + i);
    vv = sySub(vv, syShr8(syMulK(vv, kResLeakQ8)));
    vv = syAdd(vv, syLoad(iSyn + i));
    vv = syAdd(vv, syLoad(drive + i));
    vv = syAdd(vv, syLoad(noise + i));
    syStore(v + i, vv);
  }
}

void kTraceScalar(const int32_t* fired, int32_t* trace, int32_t* traceSlow,
                  int32_t* feature) {
  for (int i = 0; i < kResN; ++i) {
    int32_t t = ash8(trace[i] * kResTraceDecayQ8);
    if (fired[i]) t += kResTraceGain;
    trace[i] = t;
    const int32_t d = t - traceSlow[i];
    traceSlow[i] += ash(d, kResSlowShift);
    int32_t f = t - traceSlow[i];
    if (f > kResFeatClamp) f = kResFeatClamp;
    if (f < -kResFeatClamp) f = -kResFeatClamp;
    feature[i] = f;
  }
}
void kTraceVector(const int32_t* fired, int32_t* trace, int32_t* traceSlow,
                  int32_t* feature) {
  const SyV4 lo = sySet1(-kResFeatClamp);
  const SyV4 hi = sySet1(kResFeatClamp);
  for (int i = 0; i < kResN; i += 4) {
    SyV4 t = syShr8(syMulK(syLoad(trace + i), kResTraceDecayQ8));
    // The spike decision is scalar; the gain is assembled lane by lane.
    const SyV4 gain = SyV4{(int32_t)fired[i], (int32_t)fired[i + 1],
                           (int32_t)fired[i + 2], (int32_t)fired[i + 3]};
    t = syAdd(t, syMulK(gain, kResTraceGain));
    syStore(trace + i, t);
    SyV4 slow = syLoad(traceSlow + i);
    slow = syAdd(slow, syShr7(sySub(t, slow)));
    syStore(traceSlow + i, slow);
    SyV4 f = sySub(t, slow);
    f = syMax(f, lo);
    f = syMin(f, hi);
    syStore(feature + i, f);
  }
}

int32_t kDotScalar(const int32_t* a, const int32_t* b, int n) {
  int32_t s = 0;
  for (int i = 0; i < n; ++i) s += ash(a[i], kReadoutShift) * ash(b[i], kReadoutShift);
  return s;
}

// Readout accumulation: seqAcc += feature, one int32 lane at a time. Exact
// integer addition, so the vector body (vaddq_s32 on the phone, the vector
// extension shim on a host) can never disagree with the scalar one.
void kAccumScalar(int32_t* acc, const int32_t* feature) {
  for (int i = 0; i < kResN; ++i) acc[i] += feature[i];
}
void kAccumVector(int32_t* acc, const int32_t* feature) {
  for (int i = 0; i < kResN; i += 4) {
    syStore(acc + i, syAdd(syLoad(acc + i), syLoad(feature + i)));
  }
}
int32_t kDotVector(const int32_t* a, const int32_t* b, int n) {
  SyV4 acc = sySet1(0);
  for (int i = 0; i < n; i += 4) {
    acc = syAdd(acc, syMul(syShr6(syLoad(a + i)), syShr6(syLoad(b + i))));
  }
  return syHsum(acc);
}

// cosine of two int32 vectors, parts-per-million, integer only
int32_t cosinePpmI32(const int32_t* a, const int32_t* b, int n) {
  int64_t dot = 0, na = 0, nb = 0;
  for (int i = 0; i < n; ++i) {
    const int64_t x = ash(a[i], kReadoutShift);
    const int64_t y = ash(b[i], kReadoutShift);
    dot += x * y;
    na += x * x;
    nb += y * y;
  }
  if (na == 0 || nb == 0) return 0;
  const uint64_t den = isqrt64((uint64_t)na * (uint64_t)nb);
  if (den == 0) return 0;
  return (int32_t)((dot * 1000000) / (int64_t)den);
}

}  // namespace

// =====================================================================
// init
// =====================================================================
void Reservoir::init(int seed) {
  std::memset((void*)this, 0, sizeof(*this));
  seed_ = seed;
  buildTopology(seed);
  buildWeights();

  // Spectral-radius calibration: measure with the same integer power iteration
  // the gate uses, re-scale, measure again from a different start vector. The
  // weights are linear in the scale, so the second measurement lands on the
  // target; the loop only absorbs int16 quantization.
  const int64_t targetQ16 = (int64_t)kResRhoTargetPpm * kQ16 / 1000000;
  int64_t e = rhoQ16(0x5A17C0DEull ^ (uint64_t)(uint32_t)seed, kResRhoIters);
  for (int attempt = 0; attempt < 4 && e > 0; ++attempt) {
    int64_t diff = e - targetQ16;
    if (diff < 0) diff = -diff;
    if (diff * 100 <= targetQ16) break;  // within 1 % of 0.90
    scaleWeights((int32_t)targetQ16, (int32_t)e);
    e = rhoQ16(0xA11CE000ull + (uint64_t)(uint32_t)seed * 7u + (uint64_t)attempt,
               kResRhoIters);
  }
  rhoPpm_ = e > 0 ? (int32_t)((e * 1000000) / kQ16) : 0;

  // E/I balance actually present in the matrix, Q8.8: mean|w_I| / mean|w_E|.
  {
    int64_t sumE = 0, sumI = 0;
    int32_t nE = 0, nI = 0;
    for (int src = 0; src < kResN; ++src) {
      for (int32_t s = rowPtr[src]; s < rowPtr[src + 1]; ++s) {
        const int32_t w = weightsQ8[s];
        if (w >= 0) {
          sumE += w;
          ++nE;
        } else {
          sumI += -w;
          ++nI;
        }
      }
    }
    eiRatioQ8_ = (nE > 0 && nI > 0 && sumE > 0)
                     ? (int32_t)((sumI * 256 * nE) / (sumE * nI))
                     : 0;
  }

  resetNeuronState();
  readoutReset();
  resetCounters();
  ResRng r;
  r.seed(0xBADC0FFEEull ^ (uint64_t)(uint32_t)seed);
  rngState_ = r.s;
}

void Reservoir::resetNeuronState() {
  std::memset(v, 0, sizeof(v));
  std::memset(theta, 0, sizeof(theta));
  std::memset(iSyn, 0, sizeof(iSyn));
  std::memset(trace, 0, sizeof(trace));
  std::memset(traceSlow, 0, sizeof(traceSlow));
  std::memset(drive, 0, sizeof(drive));
  std::memset(noise, 0, sizeof(noise));
  std::memset(feature, 0, sizeof(feature));
  std::memset(fired, 0, sizeof(fired));
  std::memset(refract, 0, sizeof(refract));
  for (int i = 0; i < kResN; ++i) theta[i] = kResThreshQ8;
  pendingActive_ = 0;
}

void Reservoir::resetCounters() {
  steps_ = 0;
  spikesTotal_ = 0;
  lastActive_ = 0;
  pendingActive_ = 0;
  dropped_ = 0;
  saturations_ = 0;
  silent_ = 0;
  stepMicros_ = 0;
  seqSteps_ = 0;
  seqActive_ = 0;
  seqHalf_ = 0;
  cnt0_ = 0;
  cnt1_ = 0;
  lastClass_ = -1;
  lastScore_ = 0;
  vectorStep_ = 0;
}

void Reservoir::buildTopology(int seed) {
  ResRng r;
  r.seed(0x10AD5EEDull ^ (uint64_t)(uint32_t)seed);
  rowPtr[0] = 0;
  for (int src = 0; src < kResN; ++src) {
    const int base = src * kResK;
    int n = 0;
    while (n < kResK) {
      const int t = (int)(r.next() % (uint32_t)kResN);
      if (t == src) continue;
      bool dup = false;
      for (int q = 0; q < n; ++q) {
        if (colIdx[base + q] == (int16_t)t) {
          dup = true;
          break;
        }
      }
      if (dup) continue;
      colIdx[base + n] = (int16_t)t;
      ++n;
    }
    rowPtr[src + 1] = base + kResK;
  }
}

void Reservoir::buildWeights() {
  ResRng r;
  r.seed(0x57E1F00Dull + (uint64_t)(uint32_t)seed_ * 1315423911ull);
  for (int src = 0; src < kResN; ++src) {
    const bool excitatory = src < kResE;
    const int32_t base = excitatory ? kResWeQ8 : (kResWeQ8 * kResEiRatioQ8) / 256;
    for (int32_t s = rowPtr[src]; s < rowPtr[src + 1]; ++s) {
      // +-25 % heterogeneity, so the pool is not a rank-one matrix.
      const int32_t jitter = 192 + (int32_t)(r.next() % 129u);  // 0.75 .. 1.25
      int32_t mag = (base * jitter) >> 8;
      if (mag < 1) mag = 1;
      weightsQ8[s] = (int16_t)(excitatory ? mag : -mag);
    }
  }
}

void Reservoir::scaleWeights(int32_t num, int32_t den) {
  if (num <= 0 || den <= 0) return;
  for (int s = 0; s < kResSynapses; ++s) {
    const int32_t w = weightsQ8[s];
    const int32_t mag = w >= 0 ? w : -w;
    int32_t scaled = (int32_t)(((int64_t)mag * num + den / 2) / den);
    if (scaled < 1) scaled = 1;
    if (scaled > 4096) scaled = 4096;
    weightsQ8[s] = (int16_t)(w >= 0 ? scaled : -scaled);
  }
}

int64_t Reservoir::rhoQ16(uint64_t startSeed, int iters) const {
  // Power iteration on W^T W, integer only, int64 Q16.16.
  //
  // What this measures, precisely: sigma_max(W), the recurrent operator gain.
  // It is the quantity the pool is scaled to, and it behaves like the spectral
  // radius of a random pool (circular law) — but the two are NOT the same for a
  // balanced E/I pool: the all-positive excitatory rows and all-negative
  // inhibitory rows make the matrix strongly non-normal, so the largest
  // EIGENVALUE magnitude sits well below sigma_max. Measured offline with
  // numpy on the shipped seed-42 matrix: sigma_max 0.900 vs |lambda|max 0.232
  // (ratio 0.258). Both numbers are recorded in HANDOFF.md; the pool is
  // subcritical, which is what "no divergence" in gate 2 asks for.
  //
  // Why W^T W and not W: the dominant eigenvalue of this pool is a complex
  // conjugate pair, so a plain power iteration on W oscillates instead of
  // settling (measured: 0.78 .. 1.17 after 20 steps on W). W^T W is symmetric
  // positive semi-definite, so its power iteration converges monotonically.
  //
  // Vectors are kept at L2 norm 2^16, so ||W^T (Wx / ||Wx||)|| is sigma in
  // Q16.16 once divided by the Q8.8 weight scale. Values are shifted >> 4
  // before squaring so the sum of squares stays far from INT64_MAX even before
  // the weights are scaled down.
  int64_t x[kResN];
  int64_t y[kResN];
  int64_t z[kResN];
  ResRng r;
  r.seed(startSeed);
  const int64_t unit = kQ16 / 32;  // +-1 start vector with L2 norm ~2^16
  for (int i = 0; i < kResN; ++i) x[i] = (r.next() & 1u) ? unit : -unit;
  int64_t sigmaQ16 = 0;
  for (int it = 0; it < iters; ++it) {
    std::memset(y, 0, sizeof(y));
    for (int src = 0; src < kResN; ++src) {
      const int64_t xs = x[src];
      if (xs == 0) continue;
      for (int32_t s = rowPtr[src]; s < rowPtr[src + 1]; ++s) {
        y[colIdx[s]] += (int64_t)weightsQ8[s] * xs;
      }
    }
    uint64_t sy = 0;
    for (int i = 0; i < kResN; ++i) {
      const int64_t p = y[i] >> 4;
      sy += (uint64_t)(p * p);
    }
    const uint64_t ny = isqrt64(sy);
    if (ny == 0) return 0;
    for (int i = 0; i < kResN; ++i) y[i] = ((y[i] >> 4) * kQ16) / (int64_t)ny;
    std::memset(z, 0, sizeof(z));
    for (int src = 0; src < kResN; ++src) {
      int64_t acc = 0;
      for (int32_t s = rowPtr[src]; s < rowPtr[src + 1]; ++s) {
        acc += (int64_t)weightsQ8[s] * y[colIdx[s]];
      }
      z[src] = acc;
    }
    uint64_t sz = 0;
    for (int i = 0; i < kResN; ++i) {
      const int64_t p = z[i] >> 4;
      sz += (uint64_t)(p * p);
    }
    // ||y|| == 2^16 (true norm 1) and weights are Q8.8, so the integer field
    // carries z_true * 2^24: sigma in Q16.16 is ||z|| / 2^8.
    sigmaQ16 = ((int64_t)isqrt64(sz) * 16) / 256;
    const uint64_t nz = isqrt64(sz);
    if (sigmaQ16 == 0 || nz == 0) return 0;
    for (int i = 0; i < kResN; ++i) x[i] = ((z[i] >> 4) * kQ16) / (int64_t)nz;
  }
  return sigmaQ16;
}

// =====================================================================
// input
// =====================================================================
void Reservoir::setInput(const int8_t* hv) {
  if (!hv) {
    clearInput();
    return;
  }
  for (int i = 0; i < kResN; ++i) {
    drive[i] = (hv[i] >= 0 ? kResInQ8 : -kResInQ8);
  }
}

void Reservoir::clearInput() { std::memset(drive, 0, sizeof(drive)); }

// =====================================================================
// step
// =====================================================================
void Reservoir::stepScalar() { stepCommon(false); }
void Reservoir::stepVector() { stepCommon(true); }
void Reservoir::step() {
  // The vector body exists on every build: arm_neon.h on the phone, the
  // vector-extension shim on a host without NEON. Same arithmetic either way.
  stepVector();
}

void Reservoir::stepCommon(bool vector) {
  vectorStep_ = vector ? 1 : 0;
  ++steps_;
  decaySynapses();
  updateNoise();
  updateMembranes();
  deliverSpikes();
  updateTraces();
  updateReadoutFeature();
}

void Reservoir::updateNoise() {
  ResRng r;
  r.s = rngState_;
  const int32_t amp = kResNoiseQ8;
  const uint32_t span = (uint32_t)(2 * amp + 1);
  for (int i = 0; i < kResN; ++i) noise[i] = (int32_t)(r.next() % span) - amp;
  rngState_ = r.s;
}

void Reservoir::decaySynapses() {
  if (vectorStep_) {
    kDecayVector(iSyn);
  } else {
    kDecayScalar(iSyn);
  }
}

void Reservoir::updateMembranes() {
  if (vectorStep_) {
    kMembraneVector(iSyn, drive, noise, v);
  } else {
    kMembraneScalar(iSyn, drive, noise, v);
  }
  // Shared scalar epilogue: saturation guard, refractory shunt, adaptive
  // threshold relaxation, spike decision. Identical in both paths.
  int32_t active = 0;
  for (int i = 0; i < kResN; ++i) {
    if (v[i] >= kResVCeilQ8) {
      v[i] = kResVCeilQ8;
      ++saturations_;
    } else if (v[i] <= -kResVCeilQ8) {
      v[i] = -kResVCeilQ8;
      ++saturations_;
    }
    if (refract[i] > 0) {
      --refract[i];
      v[i] = kResResetQ8;
      fired[i] = 0;
      continue;
    }
    if (theta[i] > kResThreshQ8) {
      theta[i] -= ((theta[i] - kResThreshQ8) >> 6) + 1;
      if (theta[i] < kResThreshQ8) theta[i] = kResThreshQ8;
    }
    if (v[i] >= theta[i]) {
      fired[i] = 1;
      ++active;
    } else {
      fired[i] = 0;
    }
  }
  pendingActive_ = active;
}

void Reservoir::deliverSpikes() {
  int32_t active = pendingActive_;
  if (active > kResSpikeBudget) {
    // Fixed event budget: keep the lowest ids, count the rest as drops.
    int32_t seen = 0;
    for (int i = 0; i < kResN; ++i) {
      if (!fired[i]) continue;
      if (seen >= kResSpikeBudget) {
        fired[i] = 0;
        ++dropped_;
      }
      ++seen;
    }
    active = kResSpikeBudget;
  }
  for (int src = 0; src < kResN; ++src) {
    if (!fired[src]) continue;
    v[src] = kResResetQ8;
    refract[src] = kResRefracSteps;
    theta[src] += kResThetaBumpQ8;
    if (theta[src] > kResThetaMaxQ8) theta[src] = kResThetaMaxQ8;
    for (int32_t s = rowPtr[src]; s < rowPtr[src + 1]; ++s) {
      const int t = colIdx[s];
      iSyn[t] = clampI32(iSyn[t] + (int32_t)weightsQ8[s], -kResISynCeilQ8,
                         kResISynCeilQ8, &saturations_);
    }
  }
  lastActive_ = active;
  spikesTotal_ += active;
  if (active == 0) ++silent_;
}

void Reservoir::updateTraces() {
  if (vectorStep_) {
    kTraceVector(fired, trace, traceSlow, feature);
  } else {
    kTraceScalar(fired, trace, traceSlow, feature);
  }
}

void Reservoir::updateReadoutFeature() {
  if (!seqActive_) return;
  if (seqSteps_ < seqHalf_) {
    if (vectorStep_) {
      kAccumVector(seqAcc0, feature);
    } else {
      kAccumScalar(seqAcc0, feature);
    }
    ++cnt0_;
  } else {
    if (vectorStep_) {
      kAccumVector(seqAcc1, feature);
    } else {
      kAccumScalar(seqAcc1, feature);
    }
    ++cnt1_;
  }
  ++seqSteps_;
}

// =====================================================================
// readout
// =====================================================================
void Reservoir::readoutReset() {
  std::memset(proto, 0, sizeof(proto));
  std::memset(protoAcc, 0, sizeof(protoAcc));
  std::memset(protoCount, 0, sizeof(protoCount));
  std::memset(seqAcc0, 0, sizeof(seqAcc0));
  std::memset(seqAcc1, 0, sizeof(seqAcc1));
  std::memset(roFeat, 0, sizeof(roFeat));
  cnt0_ = 0;
  cnt1_ = 0;
  seqSteps_ = 0;
  seqActive_ = 0;
  seqHalf_ = 0;
  lastClass_ = -1;
  lastScore_ = 0;
}

void Reservoir::sequenceBegin(int segmentSteps) {
  resetNeuronState();
  std::memset(seqAcc0, 0, sizeof(seqAcc0));
  std::memset(seqAcc1, 0, sizeof(seqAcc1));
  cnt0_ = 0;
  cnt1_ = 0;
  seqSteps_ = 0;
  seqHalf_ = segmentSteps > 0 ? segmentSteps : 1;
  seqActive_ = 1;
}

void Reservoir::sequenceEnd() { seqActive_ = 0; }

void Reservoir::buildRoFeature() {
  const int32_t n0 = cnt0_ > 0 ? cnt0_ : 1;
  const int32_t n1 = cnt1_ > 0 ? cnt1_ : 1;
  for (int i = 0; i < kResN; ++i) {
    int32_t f0 = seqAcc0[i] / n0;
    int32_t f1 = seqAcc1[i] / n1;
    if (f0 > kResFeatClamp) f0 = kResFeatClamp;
    if (f0 < -kResFeatClamp) f0 = -kResFeatClamp;
    if (f1 > kResFeatClamp) f1 = kResFeatClamp;
    if (f1 < -kResFeatClamp) f1 = -kResFeatClamp;
    roFeat[i] = f0;
    roFeat[kResN + i] = f1;
  }
}

void Reservoir::sequenceLearn(int classId) {
  if (classId < 0 || classId >= kResClasses) return;
  buildRoFeature();
  int32_t* acc = protoAcc + classId * kResFeatDim;
  for (int i = 0; i < kResFeatDim; ++i) acc[i] += roFeat[i];
  ++protoCount[classId];
}

void Reservoir::readoutFinalize() {
  for (int c = 0; c < kResClasses; ++c) {
    const int32_t n = protoCount[c] > 0 ? protoCount[c] : 1;
    int32_t* p = proto + c * kResFeatDim;
    const int32_t* acc = protoAcc + c * kResFeatDim;
    for (int i = 0; i < kResFeatDim; ++i) {
      int32_t vv = acc[i] / n;
      if (vv > kResFeatClamp) vv = kResFeatClamp;
      if (vv < -kResFeatClamp) vv = -kResFeatClamp;
      p[i] = vv;
    }
  }
}

int32_t Reservoir::readoutDotScalarAt(int cls) const {
  if (cls < 0 || cls >= kResClasses) return 0;
  return kDotScalar(roFeat, proto + cls * kResFeatDim, kResFeatDim);
}

int32_t Reservoir::readoutDotVectorAt(int cls) const {
  if (cls < 0 || cls >= kResClasses) return 0;
  return kDotVector(roFeat, proto + cls * kResFeatDim, kResFeatDim);
}

int Reservoir::readoutScore(int classId) const {
  if (classId < 0 || classId >= kResClasses) return 0;
  return cosinePpmI32(roFeat, proto + classId * kResFeatDim, kResFeatDim);
}

int Reservoir::readoutClassify() {
  buildRoFeature();
  int best = -1;
  int32_t bestPpm = -2000000;
  for (int c = 0; c < kResClasses; ++c) {
    const int32_t ppm = cosinePpmI32(roFeat, proto + c * kResFeatDim, kResFeatDim);
    if (ppm > bestPpm) {
      bestPpm = ppm;
      best = c;
    }
  }
  lastClass_ = best;
  lastScore_ = bestPpm;
  return best;
}

// =====================================================================
// telemetry / inspection / persistence
// =====================================================================
int Reservoir::meanRatePpm() const {
  if (steps_ <= 0) return 0;
  return (int)(((int64_t)spikesTotal_ * 1000000) / ((int64_t)steps_ * kResN));
}

uint64_t Reservoir::stateHash() const {
  Hasher h;
  h.bytes(v, sizeof(v));
  h.bytes(theta, sizeof(theta));
  h.bytes(iSyn, sizeof(iSyn));
  h.bytes(trace, sizeof(trace));
  h.bytes(traceSlow, sizeof(traceSlow));
  h.bytes(weightsQ8, sizeof(weightsQ8));
  h.bytes(&rngState_, sizeof(rngState_));
  const int32_t c[6] = {steps_, spikesTotal_, dropped_, saturations_, silent_, rhoPpm_};
  h.bytes(c, sizeof(c));
  return h.h;
}

size_t Reservoir::serialize(uint8_t* out, size_t cap) const {
  const size_t need = serializedSize();
  if (!out || cap < need) return 0;
  int32_t head[4];
  head[0] = kResBlobMagic;
  head[1] = 1;
  head[2] = (int32_t)sizeof(Reservoir);
  head[3] = 0;
  std::memcpy(out, head, sizeof(head));
  std::memcpy(out + kResBlobPrefix, (const void*)this, sizeof(Reservoir));
  return need;
}

bool Reservoir::deserialize(const uint8_t* in, size_t len) {
  if (!in || len != serializedSize()) return false;
  int32_t head[4];
  std::memcpy(head, in, sizeof(head));
  if (head[0] != kResBlobMagic || head[1] != 1 ||
      head[2] != (int32_t)sizeof(Reservoir)) {
    return false;
  }
  const uint8_t* body = in + kResBlobPrefix;
  // Validate the incoming blob before touching this reservoir: read the fields
  // straight out of the buffer, without building a 166 KB temporary.
  int32_t seedV = 0, rhoV = 0, rp0 = 0, rpN = 0;
  std::memcpy(&seedV, body + offsetof(Reservoir, seed_), 4);
  std::memcpy(&rhoV, body + offsetof(Reservoir, rhoPpm_), 4);
  std::memcpy(&rp0, body + offsetof(Reservoir, rowPtr), 4);
  std::memcpy(&rpN, body + offsetof(Reservoir, rowPtr) + sizeof(int32_t) * kResN, 4);
  if (rp0 != 0 || rpN != kResSynapses) return false;
  if (rhoV < 0 || rhoV > 4000000) return false;
  if (seedV < -1000000 || seedV > 1000000) return false;
  for (int i = 0; i < kResN; ++i) {
    int32_t a = 0, b = 0;
    std::memcpy(&a, body + offsetof(Reservoir, rowPtr) + sizeof(int32_t) * i, 4);
    std::memcpy(&b, body + offsetof(Reservoir, rowPtr) + sizeof(int32_t) * (i + 1), 4);
    if (b - a != kResK) return false;
  }
  for (int s = 0; s < kResSynapses; ++s) {
    int16_t t = 0;
    std::memcpy(&t, body + offsetof(Reservoir, colIdx) + sizeof(int16_t) * s, 2);
    if (t < 0 || t >= kResN) return false;
  }
  std::memcpy((void*)this, body, sizeof(Reservoir));
  vectorStep_ = 1;
  return true;
}

// =====================================================================
// gate suite
// =====================================================================
namespace {

struct OrderPair {
  const char* a;
  const char* b;
};

// Ten pairs that differ ONLY in the order of the two tokens. A bag-of-words
// hypervector of "a b" and "b a" is literally the same vector (HDC bundling is
// commutative), so Stage 1 cannot separate them by construction.
const OrderPair kOrderPairs[10] = {
    {"alpha", "beta"},  {"gamma", "delta"},  {"red", "blue"},
    {"north", "south"}, {"summer", "winter"}, {"river", "mountain"},
    {"dog", "cat"},     {"light", "dark"},    {"콩이", "밥"},
    {"빨강", "파랑"},
};

void presentToken(Reservoir& r, const char* text, int seed, int steps) {
  int8_t hv[kHdcDim];
  hdcEncodeText(text, seed, hv);
  r.setInput(hv);
  for (int t = 0; t < steps; ++t) r.step();
}

void runSequence(Reservoir& r, const char* first, const char* second, int seed,
                 int segSteps) {
  r.sequenceBegin(segSteps);
  presentToken(r, first, seed, segSteps);
  presentToken(r, second, seed, segSteps);
  r.sequenceEnd();
}

}  // namespace

int reservoirVectorPathNeon() { return SY_RES_NEON; }

ReservoirGateReport runReservoirGate(int seed, int windows, int reproRuns) {
  ReservoirGateReport g;
  std::memset(&g, 0, sizeof(g));
  g.vectorPathNeon = SY_RES_NEON;
  g.orderPairs = 10;
  if (windows < 1) windows = 1;
  if (windows > 40) windows = 40;
  if (reproRuns < 2) reproRuns = 2;
  if (reproRuns > 3) reproRuns = 3;
  // static: the arena is ~166 KB, keep four of them off the stack.
  static Reservoir r0;
  static Reservoir r1;
  static Reservoir r2;
  static Reservoir r3;

  // ------------------------------------------------- (1) determinism + (2) rate
  // Three identical 10,000-step runs must reach the same state hash. Run 0 is
  // scored per 250-step window so dead windows and bursts are visible.
  {
    int minRate = 1000001, maxRate = -1, silentWindows = 0;
    for (int run = 0; run < reproRuns; ++run) {
      Reservoir& r = (run == 0) ? r0 : (run == 1) ? r1 : r2;
      r.init(seed);
      int prevSpikes = 0;
      for (int k = 0; k < windows; ++k) {  // windows x 250 steps
        const OrderPair& p = kOrderPairs[k % 10];
        presentToken(r, (k & 1) ? p.b : p.a, seed, 250);
        if (run == 0) {
          const int window = r.totalSpikes() - prevSpikes;
          const int ratePpm =
              (int)(((int64_t)window * 1000000) / (250 * (int64_t)kResN));
          if (ratePpm < minRate) minRate = ratePpm;
          if (ratePpm > maxRate) maxRate = ratePpm;
          if (window == 0) ++silentWindows;
        }
        prevSpikes = r.totalSpikes();
      }
      g.reproHash[run] = r.stateHash();
      if (run > 0 && g.reproHash[run] == g.reproHash[0]) ++g.reproIdentical;
    }
    g.reproRuns = reproRuns;
    g.stepsRun = r0.totalSteps();
    g.meanRatePpm = r0.meanRatePpm();
    g.minRatePpm = minRate < 0 ? 0 : minRate;
    g.maxRatePpm = maxRate < 0 ? 0 : maxRate;
    g.silentWindows = silentWindows;
    g.droppedSpikes = r0.droppedSpikes();
    g.saturations = r0.saturations();
  }

  // ------------------------------------------------- (3) scalar vs vector parity
  {
    Reservoir& a = r1;
    Reservoir& b = r2;
    a.init(seed);
    b.init(seed);
    bool vOk = true, traceOk = true;
    int checks = 0;
    for (int k = 0; k < 8; ++k) {
      const OrderPair& p = kOrderPairs[k];
      int8_t hv[kHdcDim];
      hdcEncodeText((k & 1) ? p.b : p.a, seed, hv);
      a.setInput(hv);
      b.setInput(hv);
      for (int t = 0; t < 64; ++t) {
        a.stepScalar();
        b.stepVector();
        ++checks;
        if (std::memcmp(a.v, b.v, sizeof(a.v)) != 0) vOk = false;
        if (std::memcmp(a.trace, b.trace, sizeof(a.trace)) != 0) traceOk = false;
        if (std::memcmp(a.traceSlow, b.traceSlow, sizeof(a.traceSlow)) != 0) {
          traceOk = false;
        }
      }
    }
    // Same readout training on both, then both dot kernels on the same vector.
    a.readoutReset();
    b.readoutReset();
    for (int rep = 0; rep < 2; ++rep) {
      const int seg = 12 + 4 * rep;
      runSequence(a, kOrderPairs[0].a, kOrderPairs[0].b, seed, seg);
      runSequence(b, kOrderPairs[0].a, kOrderPairs[0].b, seed, seg);
      a.sequenceLearn(0);
      b.sequenceLearn(0);
      runSequence(a, kOrderPairs[0].b, kOrderPairs[0].a, seed, seg);
      runSequence(b, kOrderPairs[0].b, kOrderPairs[0].a, seed, seg);
      a.sequenceLearn(1);
      b.sequenceLearn(1);
    }
    a.readoutFinalize();
    b.readoutFinalize();
    runSequence(a, kOrderPairs[0].a, kOrderPairs[0].b, seed, 14);
    runSequence(b, kOrderPairs[0].a, kOrderPairs[0].b, seed, 14);
    bool dotOk = true;
    for (int c = 0; c < kResClasses; ++c) {
      ++checks;
      if (a.readoutDotScalarAt(c) != b.readoutDotVectorAt(c)) dotOk = false;
    }
    g.parityV = vOk ? 1 : 0;
    g.parityTrace = traceOk ? 1 : 0;
    g.parityReadout = dotOk ? 1 : 0;
    g.parityChecks = checks;
  }

  // ------------------------------------------------- (4) order-sensitive readout
  {
    Reservoir& r = r3;
    int separated = 0;
    int minMargin = 2000000;
    g.lastClassA = -1;
    g.lastClassB = -1;
    for (int i = 0; i < 10; ++i) {
      const OrderPair& p = kOrderPairs[i];
      r.readoutReset();
      runSequence(r, p.a, p.b, seed, 12);
      r.sequenceLearn(0);
      runSequence(r, p.a, p.b, seed, 16);
      r.sequenceLearn(0);
      runSequence(r, p.b, p.a, seed, 12);
      r.sequenceLearn(1);
      runSequence(r, p.b, p.a, seed, 16);
      r.sequenceLearn(1);
      r.readoutFinalize();

      runSequence(r, p.a, p.b, seed, 14);
      const int clsA = r.readoutClassify();
      const int marginA = r.readoutScore(0) - r.readoutScore(1);
      runSequence(r, p.b, p.a, seed, 14);
      const int clsB = r.readoutClassify();
      const int marginB = r.readoutScore(0) - r.readoutScore(1);
      if (clsA == 0 && clsB == 1 && marginA > 0 && marginB < 0) {
        ++separated;
        const int m = marginA < -marginB ? marginA : -marginB;
        if (m < minMargin) minMargin = m;
      }
      g.lastClassA = clsA;
      g.lastClassB = clsB;
    }
    g.orderSeparated = separated;
    g.minMarginPpm = minMargin > 1000000 ? 0 : minMargin;
  }

  // ------------------------------------------------- (5) spectral radius + E/I
  {
    Reservoir& r = r0;
    g.rhoPpm = r.rhoPpm();
    const int64_t verify =
        r.rhoQ16(0x7777DEAD00000000ull + (uint64_t)(uint32_t)seed, kResRhoIters);
    g.rhoVerifyPpm = verify > 0 ? (int32_t)((verify * 1000000) / 65536) : 0;
    g.eiRatioQ8 = r.eiRatioQ8();
    int daleOk = 1;
    for (int src = 0; src < kResN; ++src) {
      const bool exc = src < kResE;
      for (int s = r.rowStart(src); s < r.rowStart(src + 1); ++s) {
        const int16_t w = r.weightAt(s);
        if (exc && w <= 0) daleOk = 0;
        if (!exc && w >= 0) daleOk = 0;
      }
    }
    g.daleOk = daleOk;
    g.arenaBytes = Reservoir::arenaBytes();
  }

  g.pass = (g.reproIdentical == reproRuns - 1 && g.parityV == 1 && g.parityTrace == 1 &&
            g.parityReadout == 1 && g.stepsRun == windows * 250 && g.meanRatePpm >= 10000 &&
            g.meanRatePpm <= 200000 && g.silentWindows == 0 && g.droppedSpikes == 0 &&
            g.saturations == 0 && g.orderSeparated >= 9 && g.rhoPpm >= kResRhoLoPpm &&
            g.rhoPpm <= kResRhoHiPpm && g.rhoVerifyPpm >= kResRhoLoPpm &&
            g.rhoVerifyPpm <= kResRhoHiPpm && g.eiRatioQ8 >= 972 &&
            g.eiRatioQ8 <= 1075 && g.daleOk == 1)
               ? 1
               : 0;
  return g;
}

}  // namespace synapse
