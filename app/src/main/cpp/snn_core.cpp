#include "snn_core.h"

#include <chrono>
#include <cstring>

#include "accel.h"

namespace synapse {

namespace {

// ------------------------------------------------------------- constants
constexpr int32_t kRestUv       = -70000;  // -70 mV
constexpr int32_t kThreshUv     = -50000;  // -50 mV
constexpr int32_t kResetUv      = -65000;  // -65 mV
constexpr int32_t kVCeilingUv   = 400000;  // |V| beyond this is a defect
constexpr int     kRefractoryMs = 2;
constexpr int16_t kWeightMax    = 512;
constexpr int32_t kWeightUnitUv = 110;     // 1 weight LSB -> 110 uV of drive
constexpr int     kTraceCap     = 2048;
constexpr int32_t kAplus        = 4;
constexpr int32_t kAminus       = 4;
constexpr int32_t kThetaBumpUv  = 6000;
constexpr int32_t kThetaMaxUv   = kThreshUv + 18000;
constexpr int     kWtaMax       = 8;
constexpr int32_t kStimScale    = 300;
constexpr int32_t kStimCeilUv   = 40000;
constexpr int32_t kDriveCeilUv  = 30000;
constexpr int     kEventQueueCap = 1024;
constexpr int32_t kMemoryHdcScale = 32;

// Recall decision: weighted SNN assembly overlap + HDC cosine.
constexpr int32_t kRecallThresholdPpm = 420000;

// LTP counts as assembly membership; we keep the strongest kAssemblyK.
constexpr int32_t kSigMinCount = 1;

inline int32_t clampI32(int64_t v, int32_t lo, int32_t hi, int* sat) {
  if (v < (int64_t)lo) {
    if (sat) (*sat)++;
    return lo;
  }
  if (v > (int64_t)hi) {
    if (sat) (*sat)++;
    return hi;
  }
  return (int32_t)v;
}

// v0.6.8 — counters saturate at INT64_MAX instead of overflowing (the signed
// 32-bit wrap that turned LTP/LTD negative on a phone at t=1.59e9).
inline int64_t satInc64(int64_t v) { return v >= INT64_MAX ? INT64_MAX : v + 1; }

// A legacy int32 header mirror: never negative, capped at INT32_MAX.
inline int32_t satI32(int64_t v) {
  if (v <= 0) return 0;
  if (v >= (int64_t)INT32_MAX) return INT32_MAX;
  return (int32_t)v;
}

inline int32_t clampI64ToI32(int64_t v) {
  if (v > (int64_t)INT32_MAX) return INT32_MAX;
  if (v < (int64_t)INT32_MIN) return INT32_MIN;
  return (int32_t)v;
}

uint64_t mix64(uint64_t x) { return hdcMix64(x); }

void rngSeed64(Rng& r, uint64_t x) {
  r.s = mix64(x) | 1ull;
  for (int i = 0; i < 4; ++i) r.next();
}

// Deterministic integer square root (no floating point anywhere).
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

int32_t cosinePpm(const int8_t* q, const int16_t* m) {
  int64_t dot = 0, nq = 0, nm = 0;
  for (int d = 0; d < kHdcDim; ++d) {
    dot += (int32_t)q[d] * (int32_t)m[d];
    nq += (int32_t)q[d] * (int32_t)q[d];
    nm += (int32_t)m[d] * (int32_t)m[d];
  }
  if (nq == 0 || nm == 0) return 0;
  uint64_t denom = isqrt64((uint64_t)nq * (uint64_t)nm);
  if (denom == 0) return 0;
  return (int32_t)((dot * 1000000) / (int64_t)denom);
}

// Random +-1 projection from 1024 HDC dimensions onto the 160 L0 neurons.
// Generated once from a fixed constant: identical in every process and build.
const int8_t* projectionTable() {
  static int8_t table[kL0][kHdcDim];
  static bool ready = false;
  if (!ready) {
    Rng r;
    rngSeed64(r, 0x5A17C0DEL);
    for (int j = 0; j < kL0; ++j)
      for (int d = 0; d < kHdcDim; ++d) table[j][d] = (r.next() & 1u) ? 1 : -1;
    ready = true;
  }
  return &table[0][0];
}

// Deterministic hash of a whole engine state. Used by the reproducibility gate.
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

}  // namespace

// ------------------------------------------------------------------ fixture
const QaCase& qaCase() {
  static const QaCase kCase = {
      "내 강아지 이름은 콩이야",
      {
          "강아지 이름이 뭐야?",
          "우리 강아지 이름",
          "콩이",
          "강아지 이름 알려줘",
          "내 강아지 이름은?",
          "강아지 키우는 거 이름",
          "이름 뭐였지 강아지",
          "콩이 맞아?",
          "우리 집 강아지 이름 기억해?",
          "강아지 이름 콩이",
      },
      {
          "오늘 날씨 어때",
          "비트코인 시세 알려줘",
          "내일 회의 몇 시야",
          "고양이 사료 추천",
          "주식 시장 전망",
          "택배 언제 와",
          "파이썬 리스트 정렬",
          "서울 지하철 막차",
          "커피 원두 추천",
          "노래 추천해줘",
      },
  };
  return kCase;
}

// ------------------------------------------------------------------ engine
Engine::Engine() { init(kSeedDefault); }

void Engine::init(int seed) {
  seed_ = seed;
  rng_.seed(seed);
  std::memset(v_, 0, sizeof(v_));
  std::memset(pending_, 0, sizeof(pending_));
  std::memset(preTrace_, 0, sizeof(preTrace_));
  std::memset(postTrace_, 0, sizeof(postTrace_));
  std::memset(w_, 0, sizeof(w_));
  std::memset(refractory_, 0, sizeof(refractory_));
  std::memset(firedMask_, 0, sizeof(firedMask_));
  std::memset(act_, 0, sizeof(act_));
  std::memset(ring_, 0, sizeof(ring_));
  std::memset(dw_, 0, sizeof(dw_));
  std::memset(memories_, 0, sizeof(memories_));
  std::memset(memoryScore_, 0, sizeof(memoryScore_));
  hdc_.init(seed);
  reservoir_.init(seed);
  std::memset(stimulus_, 0, sizeof(stimulus_));
  std::memset(stimCurrent_, 0, sizeof(stimCurrent_));
  std::memset(adaptRate_, 0, sizeof(adaptRate_));
  std::memset(presBaseline_, 0, sizeof(presBaseline_));
  presSteps_ = 0;
  std::memset(baseTheta_, 0, sizeof(baseTheta_));

  for (int n = 0; n < kNeurons; ++n) {
    v_[n] = kRestUv;
    theta_[n] = kThreshUv;
    baseTheta_[n] = kThreshUv;
    // L1 sits just below threshold so that the input, not the baseline,
    // decides which neurons fire.
    if (n >= kL1Index) l1Bias_[n - kL1Index] = (int32_t)(rng_.next() % 200u);
  }

  // Dense L0->L1 initial weights: small, deterministic, slightly excitatory so
  // the network is alive before it has learned anything.
  for (int pre = 0; pre < kL0; ++pre) {
    for (int post = 0; post < kL1; ++post) {
      int32_t v = (int32_t)(rng_.next() % 65u) - 32;  // [-32, 32], zero mean
      w_[pre * kL1 + post] = (int16_t)v;
    }
  }

  ringHead_ = 0;
  ringCount_ = 0;
  ringWraps_ = 0;
  dwHead_ = 0;
  dwCount_ = 0;
  memCount_ = 0;
  memNext_ = 0;
  hasStimulus_ = false;
  timestep_ = 0;
  seqId_ = 0;
  spikeSeq_ = 0;
  dropped_ = 0;
  saturations_ = 0;
  weightClamps_ = 0;
  driveClamps_ = 0;
  ltp_ = 0;
  ltd_ = 0;
  lastRecallSerial_ = -1;
  lastRecallScore_ = 0;
  running_ = false;
  learningEnabled_ = true;
  stepGaps_ = 0;
  learnOps_ = 0;
  recallOps_ = 0;
  stepsRequested_ = 0;
}

void Engine::reset(int seed) { init(seed); }

void Engine::setRunning(bool on) { running_ = on; }

void Engine::setLearningEnabled(bool on) { learningEnabled_ = on; }

void Engine::recordSpike(int neuron, int layer) {
  RingEntry& e = ring_[ringHead_];
  e.neuronId = neuron;
  e.layer = layer;
  // The ring entry is a 16-byte display record; the low 32 bits keep the ring
  // usable past INT32_MAX, and the sequence saturates instead of wrapping.
  e.timestep = (int32_t)(uint32_t)timestep_;
  if (spikeSeq_ < INT32_MAX) ++spikeSeq_;
  e.seq = spikeSeq_;
  ringHead_ = (ringHead_ + 1) % kRingCap;
  if (ringCount_ < kRingCap) {
    ++ringCount_;
  } else {
    ++ringWraps_;  // display history overwritten, not a processing drop
  }
}

void Engine::recordDw(int pre, int post, int delta, bool ltp) {
  DwEntry& d = dw_[dwHead_];
  d.pre = (int16_t)pre;
  d.post = (int16_t)post;
  d.delta = (int16_t)delta;
  d.flags = (int16_t)(ltp ? 1 : 2);
  dwHead_ = (dwHead_ + 1) % kDwCap;
  if (dwCount_ < kDwCap) ++dwCount_;
}

void Engine::applyStdp(int pre, int postIndex, bool ltp_event) {
  // postIndex is an L1-local index (0..kL1-1); traces are indexed per neuron.
  int32_t trace = ltp_event ? preTrace_[pre] : postTrace_[kL1Index + postIndex];
  if (trace <= 0) return;
  int32_t delta = (trace * (ltp_event ? kAplus : -kAminus)) / 1024;
  if (delta == 0) delta = ltp_event ? 1 : -1;
  int16_t& w = w_[pre * kL1 + postIndex];
  int32_t before = w;
  int32_t after = before + delta;
  if (after > kWeightMax) {
    after = kWeightMax;
    ++weightClamps_;
  } else if (after < -kWeightMax) {
    after = -kWeightMax;
    ++weightClamps_;
  }
  if (after == before) return;
  w = (int16_t)after;
  recordDw(pre, postIndex, (int16_t)(after - before), ltp_event);
  if (ltp_event) {
    ltp_ = satInc64(ltp_);
  } else {
    ltd_ = satInc64(ltd_);
  }
}

// v0.7.7 — L1 population excitability homeostasis: when a teach drives the
// L1 population above (or below) the target spike budget, the L1 base
// threshold is raised (lowered) proportionally so activity cannot run away to
// saturation and cannot fall silent. Stored in the already-serialized
// baseTheta_, so a loaded state keeps its balance.
void Engine::homeostaticExcitability(const int32_t* counts) {
  constexpr int32_t kTargetLow = 120;   // spikes in one teach (2 reps)
  constexpr int32_t kTargetHigh = 320;
  constexpr int32_t kSpanUv = 24000;    // allowed shift from kThreshUv
  int32_t total = 0;
  for (int j = 0; j < kL1; ++j) total += counts ? counts[kL1Index + j] : 0;
  int32_t delta = 0;
  if (total > kTargetHigh) {
    delta = 120 + (total - kTargetHigh) * 2;
    if (delta > 1200) delta = 1200;
  } else if (total < kTargetLow) {
    delta = -(120 + (kTargetLow - total) * 2);
    if (delta < -1200) delta = -1200;
  }
  if (delta == 0) return;
  for (int j = 0; j < kL1; ++j) {
    int32_t b = baseTheta_[kL1Index + j] + delta;
    if (b > kThreshUv + kSpanUv) b = kThreshUv + kSpanUv;
    if (b < kThreshUv - kSpanUv) b = kThreshUv - kSpanUv;
    baseTheta_[kL1Index + j] = b;
    if (delta > 0 && theta_[kL1Index + j] < b) theta_[kL1Index + j] = b;
  }
}

// Homeostatic re-centring + norm control (v0.7.7): each L1 neuron's weight
// vector is kept zero-mean so the assembly stays input-selective instead of
// drifting to "fire always", AND rescaled to a fixed L1 norm so learning can
// never run away into +-512 saturation (the 0.7.6 re-centring alone let
// mean|w| creep from 16 to ~47 while the LTD-heavy STDP silenced L1).
void Engine::homeostaticRenormalize() {
  constexpr int32_t kColL1Target = 2560;  // mean |w| == 16 per column
  int32_t tmp[kL0];
  for (int post = 0; post < kL1; ++post) {
    int32_t sum = 0;
    for (int pre = 0; pre < kL0; ++pre) sum += w_[pre * kL1 + post];
    int32_t mean = sum / kL0;
    int64_t absSum = 0;
    for (int pre = 0; pre < kL0; ++pre) {
      int32_t v = (int32_t)w_[pre * kL1 + post] - mean;
      tmp[pre] = v;
      absSum += v < 0 ? -v : v;
    }
    for (int pre = 0; pre < kL0; ++pre) {
      int32_t v = 0;
      if (absSum > 0) {
        int64_t x = ((int64_t)tmp[pre] * kColL1Target + (tmp[pre] >= 0 ? absSum / 2 : -absSum / 2)) / absSum;
        if (x > kWeightMax) x = kWeightMax;
        if (x < -kWeightMax) x = -kWeightMax;
        v = (int32_t)x;
      }
      w_[pre * kL1 + post] = (int16_t)v;
    }
  }
}

void Engine::computeStimulusCurrent(const int8_t* vec) {
  const int8_t* p = projectionTable();
  for (int j = 0; j < kL0; ++j) {
    const int8_t* row = p + (size_t)j * kHdcDim;
    // Stage A: 160 weight-row inner products per presented token, each 1024
    // int8 terms. NEON (vdotq_s32 / vmull) and the scalar reference agree
    // exactly, so the drive -- and everything downstream -- is unchanged.
    const int32_t s = accel::dotI8(row, vec, kHdcDim);
    int32_t cur = s * kStimScale;
    if (cur > kStimCeilUv) cur = kStimCeilUv;
    if (cur < -kStimCeilUv) cur = -kStimCeilUv;
    stimCurrent_[j] = cur;
  }
}

void Engine::setStimulus(const char* utf8) {
  if (!utf8 || !*utf8) {
    clearStimulus();
    return;
  }
  encodeText(utf8, seed_, stimulus_);
  computeStimulusCurrent(stimulus_);
  reservoir_.setInput(stimulus_);
  hasStimulus_ = true;
}

void Engine::step(int steps) {
  if (steps <= 0) {
    ++stepGaps_;
    return;
  }
  for (int i = 0; i < steps; ++i) {
    stepInternal(learningEnabled_);
    stepReservoir();
    timestep_ = satInc64(timestep_);
    seqId_ = satInc64(seqId_);
  }
}

void Engine::stepInternal(bool allowLearning) {
  // Long-run firing rate baseline (Q12: 4096 == one spike every step). The
  // readout subtracts it so "neurons that always fire" stop dominating.
  for (int n = 0; n < kNeurons; ++n) {
    int32_t target = firedMask_[n] ? 4096 : 0;
    adaptRate_[n] += (target - adaptRate_[n]) / 64;
    firedMask_[n] = 0;
  }

  int32_t cur[kNeurons];
  for (int n = 0; n < kNeurons; ++n) {
    cur[n] = pending_[n];
    pending_[n] = 0;
  }

  for (int j = 0; j < kL1; ++j) cur[kL1Index + j] += l1Bias_[j];

  if (hasStimulus_) {
    for (int j = 0; j < kL0; ++j) {
      int32_t f = 384 + (int32_t)(rng_.next() & 255u);  // 0.75 .. 1.25
      cur[j] += (int32_t)(((int64_t)stimCurrent_[j] * f) / 512);
    }
  }

  // Traces decay before the new spikes land. v0.7.7: 3/4 per step with a
  // floor at 0 (was 7/8): the ~56-step LTD window let every post spike depress
  // the weights for dozens of later pre spikes, so LTD outnumbered LTP ~4:1
  // and L1 went silent after ~13 teaches. The shorter window balances causal
  // LTP against anti-causal LTD.
  for (int n = 0; n < kNeurons; ++n) {
    int16_t t = preTrace_[n];
    if (t > 0) { t = (int16_t)(t - (t >> 2)); preTrace_[n] = t < 32 ? 0 : t; }
    t = postTrace_[n];
    if (t > 0) { t = (int16_t)(t - (t >> 2)); postTrace_[n] = t < 32 ? 0 : t; }
  }

  // Adaptive threshold relaxes back to its base (both directions, so an L1
  // excitability homeostasis written into baseTheta_ is tracked).
  for (int n = 0; n < kNeurons; ++n) {
    if (theta_[n] > baseTheta_[n]) {
      theta_[n] -= (theta_[n] - baseTheta_[n]) / 8 + 1;
      if (theta_[n] < baseTheta_[n]) theta_[n] = baseTheta_[n];
    } else if (theta_[n] < baseTheta_[n]) {
      theta_[n] += (baseTheta_[n] - theta_[n]) / 8 + 1;
      if (theta_[n] > baseTheta_[n]) theta_[n] = baseTheta_[n];
    }
  }

  int candIdx[kNeurons];
  int32_t candV[kNeurons];
  int candCount = 0;

  for (int n = 0; n < kNeurons; ++n) {
    if (refractory_[n] > 0) {
      --refractory_[n];
      v_[n] = kResetUv;
      continue;
    }
    int64_t v = (int64_t)v_[n];
    v += ((int64_t)kRestUv - v) / 4;  // leak, truncating integer division
    v += cur[n];
    v_[n] = clampI32(v, -kVCeilingUv, kVCeilingUv, &saturations_);
    if (v_[n] >= theta_[n]) {
      candIdx[candCount] = n;
      candV[candCount] = v_[n];
      ++candCount;
    }
  }

  if (candCount == 0) return;

  // Lateral competition in L1: only the strongest kWtaMax may fire.
  int l1cand = 0;
  for (int i = 0; i < candCount; ++i)
    if (candIdx[i] >= kL1Index) ++l1cand;
  bool keep[kNeurons];
  for (int i = 0; i < candCount; ++i) keep[i] = true;
  if (l1cand > kWtaMax) {
    int limit = kWtaMax;
    while (limit > 0) {
      int best = -1;
      for (int i = 0; i < candCount; ++i) {
        if (!keep[i] || candIdx[i] < kL1Index) continue;
        if (best < 0 || candV[i] > candV[best]) best = i;
      }
      if (best < 0) break;
      keep[best] = false;
      --limit;
    }
    for (int i = 0; i < candCount; ++i) {
      if (keep[i]) continue;
      int n = candIdx[i];
      v_[n] = theta_[n] - 1;  // suppressed this step
    }
  }

  for (int i = 0; i < candCount; ++i) {
    if (!keep[i]) continue;
    int n = candIdx[i];
    v_[n] = kResetUv;
    refractory_[n] = kRefractoryMs;
    theta_[n] += kThetaBumpUv;
    if (theta_[n] > kThetaMaxUv) theta_[n] = kThetaMaxUv;
    ++act_[n];
    firedMask_[n] = 1;
    if (n < kL0) {
      recordSpike(n, 0);
      preTrace_[n] = kTraceCap;
      for (int post = 0; post < kL1; ++post) {
        int32_t drv = (int32_t)w_[n * kL1 + post] * kWeightUnitUv;
        pending_[kL1Index + post] = clampI32((int64_t)pending_[kL1Index + post] + drv,
                                            -kDriveCeilUv, kDriveCeilUv, &driveClamps_);
        if (allowLearning && postTrace_[kL1Index + post] > 0)
          applyStdp(n, post, false);  // pre-before-post -> LTD
      }
    } else {
      int post = n - kL1Index;
      recordSpike(n, 1);
      postTrace_[n] = kTraceCap;
      if (allowLearning) {
        for (int pre = 0; pre < kL0; ++pre) {
          if (preTrace_[pre] > 0) applyStdp(pre, post, true);
        }
      }
    }
  }
}

void Engine::stepReservoir() {
  // Measured, not guessed: the reservoir's own step time is reported to Brain.
  // The clock is outside any state, so it cannot affect determinism.
  const auto t0 = std::chrono::steady_clock::now();
  reservoir_.step();
  const auto t1 = std::chrono::steady_clock::now();
  reservoir_.noteStepMicros(
      (int)std::chrono::duration_cast<std::chrono::microseconds>(t1 - t0).count());
}

void Engine::residualCounts(const int32_t* counts, int32_t* out) const {
  for (int n = 0; n < kNeurons; ++n) {
    int64_t base = ((int64_t)presBaseline_[n] * (int64_t)presSteps_) / 4096;
    int64_t r = (int64_t)counts[n] - base;
    out[n] = r > 0 ? (int32_t)r : 0;
  }
}

void Engine::present(const int8_t* vec, bool learn, int reps, int32_t* counts) {
  // Stage 2 sees the same encoded vector the SNN is being driven with.
  reservoir_.setInput(vec);
  std::memcpy(presBaseline_, adaptRate_, sizeof(presBaseline_));
  presSteps_ = reps * kPresSteps;
  computeStimulusCurrent(vec);
  hasStimulus_ = true;
  int32_t before[kNeurons];
  if (counts) std::memcpy(before, act_, sizeof(before));
  std::memset(sumV_, 0, sizeof(sumV_));
  int steps = 0;
  for (int r = 0; r < reps; ++r) {
    for (int t = 0; t < kPresSteps; ++t) {
      stepInternal(learn);
      stepReservoir();
      timestep_ = satInc64(timestep_);
      seqId_ = satInc64(seqId_);
      for (int j = 0; j < kL1; ++j) sumV_[j] += v_[kL1Index + j];
      ++steps;
    }
  }
  hasStimulus_ = false;
  // Mean membrane potential of every L1 neuron: a smooth, bounded measure of
  // how strongly the cue pushed that part of the assembly toward threshold.
  for (int j = 0; j < kL1; ++j) {
    int32_t mean = steps > 0 ? sumV_[j] / steps : kRestUv;
    int32_t scaled = (mean - kRestUv) / 4;  // 0..~20000
    if (scaled < 0) scaled = 0;
    if (scaled > 32000) scaled = 32000;
    actProfile_[j] = scaled;
  }
  if (counts) {
    for (int n = 0; n < kNeurons; ++n) counts[n] = act_[n] - before[n];
  }
}

void Engine::encodeText(const char* utf8, int seed, int8_t out[kHdcDim]) {
  hdcEncodeText(utf8, seed, out);
}

// v0.7.7 — L1 collapse rescue. A state saved by 0.7.6 (or any degenerate
// weight matrix) can load with L1 effectively silent: with no L1 spikes there
// is no LTP and the collapse is permanent. When a teach presentation produces
// almost no L1 activity, the L0->L1 matrix is re-seeded deterministically from
// the engine RNG (the same small random matrix init() builds) and the L1
// neurons are reset; the stored memory profiles are then refreshed from their
// labels with the new matrix. Deterministic: the RNG state is serialized.
void Engine::rehabilitateL1() {
  for (int pre = 0; pre < kL0; ++pre) {
    for (int post = 0; post < kL1; ++post) {
      int32_t v = (int32_t)(rng_.next() % 65u) - 32;  // [-32, 32], zero mean
      w_[pre * kL1 + post] = (int16_t)v;
    }
  }
  for (int j = 0; j < kL1; ++j) {
    const int n = kL1Index + j;
    v_[n] = kRestUv;
    theta_[n] = kThreshUv;
    baseTheta_[n] = kThreshUv;
    preTrace_[n] = 0;
    postTrace_[n] = 0;
    refractory_[n] = 0;
  }
  // Refresh every stored memory's L1 profile against the new matrix so old
  // memories are not left with an all-zero (dead) profile.
  int8_t vec[kHdcDim];
  for (int i = 0; i < memCount_ && i < kMaxMem; ++i) {
    encodeText(memories_[i].label, seed_, vec);
    present(vec, false, 2, nullptr);
    for (int j = 0; j < kL1; ++j) memories_[i].profile[j] = (int16_t)actProfile_[j];
  }
}

int Engine::teach(const char* utf8) {
  if (!learningEnabled_) return -1;
  if (!utf8 || !*utf8) return -1;

  int8_t vec[kHdcDim];
  encodeText(utf8, seed_, vec);

  int32_t before[kNeurons];
  std::memcpy(before, act_, sizeof(before));
  int64_t ltp0 = ltp_;
  int64_t ltd0 = ltd_;

  present(vec, true, 2, nullptr);
  int32_t counts[kNeurons];
  for (int n = 0; n < kNeurons; ++n) counts[n] = act_[n] - before[n];
  // v0.7.7 — collapse guard: too little L1 activity means the matrix is dead
  // (e.g. a collapsed 0.7.6 state was loaded). Re-seed L1 and present again.
  int32_t l1Spikes = 0;
  int32_t l1Nz = 0;
  for (int j = 0; j < kL1; ++j) {
    l1Spikes += counts[kL1Index + j];
    if (actProfile_[j] > 0) ++l1Nz;
  }
  if (l1Spikes < 40 || l1Nz < 12) {
    rehabilitateL1();
    present(vec, true, 2, nullptr);
    for (int n = 0; n < kNeurons; ++n) counts[n] = act_[n] - before[n];
  }
  homeostaticExcitability(counts);
  homeostaticRenormalize();

  int slot = memNext_;
  memNext_ = (memNext_ + 1) % kMaxMem;
  if (memCount_ < kMaxMem) ++memCount_;

  Memory& m = memories_[slot];
  std::memset(&m, 0, sizeof(m));
  m.serial = slot + 1;
  for (int d = 0; d < kHdcDim; ++d) {
    int32_t acc = (int32_t)m.hdc[d] + (int32_t)vec[d] * kMemoryHdcScale;
    if (acc > 32000) acc = 32000;
    if (acc < -32000) acc = -32000;
    m.hdc[d] = (int16_t)acc;
  }
  // The per-memory delta stays int32 (the Memory struct is a fixed binary
  // record); one teach never comes near the range.
  m.teachLtp = clampI64ToI32(ltp_ - ltp0);
  m.teachLtd = clampI64ToI32(ltd_ - ltd0);

  // L1 assembly: the kAssemblyK neurons that fired most while teaching. Stored
  // sparsely (1 = member) so a cue's assembly overlaps it exactly or not at all.
  for (int j = 0; j < kL1; ++j) m.profile[j] = (int16_t)actProfile_[j];

  // Assembly = the kAssemblyK most active L1 neurons during the presentation.
  std::memset(m.signature, 0, sizeof(m.signature));
  bool used[kL1];
  std::memset(used, 0, sizeof(used));
  int32_t total = 0;
  for (int k = 0; k < kAssemblyK; ++k) {
    int best = -1;
    int32_t bestCount = kSigMinCount - 1;
    for (int j = 0; j < kL1; ++j) {
      if (used[j]) continue;
      int32_t c = counts[kL1Index + j];
      if (c > bestCount) {
        bestCount = c;
        best = j;
      }
    }
    if (best < 0) break;
    used[best] = true;
    m.signature[(kL1Index + best) / 32] |= (uint32_t)1 << ((kL1Index + best) % 32);
    total += bestCount;
  }
  m.assemblySpikes = total;

  int len = 0;
  while (utf8[len] && len < kLabelLen - 1) ++len;
  std::memcpy(m.label, utf8, (size_t)len);
  m.label[len] = '\0';

  // Stage 1: the same encoded cue enters the LifeHD 2-tier HDC store, so the
  // SNN memory and the HDC memory always describe one observation.
  hdc_.remember(vec, m.label);

  int8_t probe[kHdcDim];
  encodeText(utf8, seed_, probe);
  int32_t counts2[kNeurons];
  int32_t before2[kNeurons];
  std::memcpy(before2, act_, sizeof(before2));
  present(probe, false, 1, nullptr);
  for (int n = 0; n < kNeurons; ++n) counts2[n] = act_[n] - before2[n];
  int32_t ppm[kMaxMem];
  scoreMemories(probe, counts2, ppm);

  lastRecallSerial_ = m.serial;
  lastRecallScore_ = ppm[slot];
  lastSnnPpm_ = snnPpm_[slot];
  lastHdcPpm_ = hdcPpm_[slot];
  return m.serial;
}

void Engine::scoreMemories(const int8_t* vec, const int32_t* counts, int32_t* outPpm) {
  // SNN term: how closely the cue re-activates the L1 assembly that fired while
  // the memory was taught (cosine of the two activation profiles).
  int32_t cue[kL1];
  int64_t nCue = 0;
  for (int j = 0; j < kL1; ++j) {
    cue[j] = actProfile_[j];
    nCue += (int64_t)cue[j] * cue[j];
  }
  (void)counts;
  for (int i = 0; i < kMaxMem; ++i) outPpm[i] = 0;
  for (int i = 0; i < memCount_; ++i) {
    const Memory& m = memories_[i];
    int64_t dot = 0, nMem = 0;
    for (int j = 0; j < kL1; ++j) {
      dot += (int64_t)cue[j] * m.profile[j];
      nMem += (int64_t)m.profile[j] * m.profile[j];
    }
    int32_t snnPpm = 0;
    if (nCue > 0 && nMem > 0) {
      uint64_t den = isqrt64((uint64_t)nCue * (uint64_t)nMem);
      if (den > 0) snnPpm = (int32_t)((dot * 1000000) / (int64_t)den);
      if (snnPpm < 0) snnPpm = 0;
    }
    int32_t hdcPpm = cosinePpm(vec, m.hdc);
    if (hdcPpm < 0) hdcPpm = 0;
    // v0.7.7 — no paradox: when the SNN term carries no evidence (0), the
    // score IS the HDC cosine instead of 0.55*hdc, so a stronger HDC match can
    // never score below a weaker one around the 0.42 recall threshold.
    int32_t score = snnPpm > 0 ? (snnPpm * 45 + hdcPpm * 55) / 100 : hdcPpm;
    outPpm[i] = score;
    memoryScore_[i] = score;
    snnPpm_[i] = snnPpm;
    hdcPpm_[i] = hdcPpm;
  }
}

int Engine::recall(const char* utf8) {
  if (memCount_ == 0 || !utf8 || !*utf8) {
    lastRecallSerial_ = -1;
    lastRecallScore_ = 0;
    lastSnnPpm_ = 0;
    lastHdcPpm_ = 0;
    hdc_.resetMatch();
    ++recallOps_;
    return 0;
  }
  int8_t vec[kHdcDim];
  encodeText(utf8, seed_, vec);
  int32_t counts[kNeurons];
  present(vec, false, 1, counts);
  int32_t ppm[kMaxMem];
  scoreMemories(vec, counts, ppm);
  // Read-only probe of the 2-tier store (no slot, hit count or LRU changes).
  hdc_.query(vec);
  int best = -1;
  int32_t bestScore = -1;
  for (int i = 0; i < memCount_; ++i) {
    if (ppm[i] > bestScore) {
      bestScore = ppm[i];
      best = i;
    }
  }
  ++recallOps_;
  lastRecallScore_ = best < 0 ? 0 : bestScore;
  lastSnnPpm_ = best < 0 ? 0 : snnPpm_[best];
  lastHdcPpm_ = best < 0 ? 0 : hdcPpm_[best];
  lastRecallSerial_ =
      (best >= 0 && bestScore >= kRecallThresholdPpm) ? memories_[best].serial : -1;
  return lastRecallScore_;
}

int Engine::tokenCount(const char* utf8) {
  uint32_t cps[kMaxTokens];
  int n = hdcDecodeUtf8(utf8, cps, kMaxTokens);
  if (n <= 0) return 0;
  return n + (n - 1);
}

const char* Engine::memoryLabel(int index) const {
  if (index < 0 || index >= memCount_) return "";
  return memories_[index].label;
}

int Engine::debugOverflow(int events) {
  if (events > kEventQueueCap) dropped_ += events - kEventQueueCap;
  return dropped_;
}

uint64_t Engine::stateHash() const {
  Hasher h;
  h.bytes(v_, sizeof(v_));
  h.bytes(theta_, sizeof(theta_));
  h.bytes(w_, sizeof(w_));
  h.bytes(act_, sizeof(act_));
  h.bytes(&timestep_, sizeof(timestep_));
  h.bytes(&seqId_, sizeof(seqId_));
  h.bytes(&ltp_, sizeof(ltp_));
  h.bytes(&ltd_, sizeof(ltd_));
  int mem = memCount_;
  h.bytes(&mem, sizeof(mem));
  for (int i = 0; i < memCount_; ++i) {
    h.bytes(memories_[i].hdc, sizeof(memories_[i].hdc));
    h.bytes(memories_[i].signature, sizeof(memories_[i].signature));
  }
  const uint64_t hdcHash = hdc_.stateHash();
  h.bytes(&hdcHash, sizeof(hdcHash));
  const uint64_t resHash = reservoir_.stateHash();
  h.bytes(&resHash, sizeof(resHash));
  return h.h;
}

void Engine::writeSnapshot(uint8_t* base) const {
  if (!base) return;
  int32_t* hdr = (int32_t*)base;
  int32_t vc = hdr[layout::kVersionCounter / 4];
  hdr[layout::kVersionCounter / 4] = vc + 1;  // odd: writing
  hdr[layout::kTimestep / 4] = satI32(timestep_);
  hdr[layout::kSequenceId / 4] = satI32(seqId_);
  hdr[layout::kDroppedEvents / 4] = dropped_;
  hdr[layout::kSeed / 4] = seed_;
  hdr[layout::kBufferBytes / 4] = layout::kTotalBytes;
  hdr[layout::kNeuronCount / 4] = kNeurons;
  hdr[layout::kSynapseCount / 4] = kL0 * kL1;
  hdr[layout::kRingCount / 4] = ringCount_;
  hdr[layout::kRingHead / 4] = ringHead_;
  hdr[layout::kLtpCount / 4] = satI32(ltp_);
  hdr[layout::kLtdCount / 4] = satI32(ltd_);
  hdr[layout::kMemoryCount / 4] = memCount_;
  hdr[layout::kLastRecallSerial / 4] = lastRecallSerial_;
  hdr[layout::kLastRecallScorePpm / 4] = lastRecallScore_;
  int32_t flags = (running_ ? 1 : 0) | (learningEnabled_ ? 2 : 0) |
                  (hasStimulus_ ? 4 : 0) | (0 << 3);
  hdr[layout::kFlags / 4] = flags;

  std::memcpy(base + layout::kVmem, v_, sizeof(v_));
  std::memcpy(base + layout::kTheta, theta_, sizeof(theta_));

  uint32_t mask[kNeurons / 32];
  std::memset(mask, 0, sizeof(mask));
  const int32_t lastStep32 = (int32_t)(uint32_t)(timestep_ > 0 ? timestep_ - 1 : 0);
  for (int i = 0; i < ringCount_; ++i) {
    int idx = (ringHead_ - 1 - i + kRingCap) % kRingCap;
    const RingEntry& e = ring_[idx];
    if (e.timestep == lastStep32) {
      mask[e.neuronId / 32] |= (uint32_t)1 << (e.neuronId % 32);
    }
  }
  std::memcpy(base + layout::kSpikeMask, mask, sizeof(mask));

  for (int i = 0; i < kRingCap; ++i) {
    uint8_t* dst = base + layout::kRing + i * layout::kRingStride;
    int32_t* f = (int32_t*)dst;
    f[0] = ring_[i].neuronId;
    f[1] = ring_[i].layer;
    f[2] = ring_[i].timestep;
    f[3] = ring_[i].seq;
  }

  for (int i = 0; i < kDwCap; ++i) {
    uint8_t* dst = base + layout::kDwTable + i * layout::kDwStride;
    int16_t* f = (int16_t*)dst;
    f[0] = dw_[i].pre;
    f[1] = dw_[i].post;
    f[2] = dw_[i].delta;
    f[3] = dw_[i].flags;
  }

  int16_t* grid = (int16_t*)(base + layout::kWeightGrid);
  for (int i = 0; i < kGridN; ++i) {
    int pre = i * kL0 / kGridN;
    for (int j = 0; j < kGridN; ++j) {
      int post = j * kL1 / kGridN;
      grid[i * kGridN + j] = w_[pre * kL1 + post];
    }
  }

  for (int i = 0; i < kMaxMem; ++i) {
    uint32_t* sig = (uint32_t*)(base + layout::kMemorySignature + i * 32);
    if (i < memCount_) {
      std::memcpy(sig, memories_[i].signature, 32);
    } else {
      std::memset(sig, 0, 32);
    }
    int32_t* sc = (int32_t*)(base + layout::kMemoryScore + i * 4);
    *sc = i < memCount_ ? memoryScore_[i] : 0;
    int16_t* hd = (int16_t*)(base + layout::kMemoryHdc + i * kHdcDim * 2);
    if (i < memCount_) {
      std::memcpy(hd, memories_[i].hdc, kHdcDim * 2);
    } else {
      std::memset(hd, 0, kHdcDim * 2);
    }
  }

  std::memcpy(base + layout::kActivity, act_, sizeof(act_));

  int32_t* tel = (int32_t*)(base + layout::kTelemetry);
  tel[0] = stepGaps_;
  tel[1] = (int32_t)ringWraps_;
  tel[2] = saturations_;
  tel[3] = weightClamps_;
  tel[4] = stepsRequested_;
  tel[5] = learnOps_;
  tel[6] = recallOps_;
  tel[7] = driveClamps_;

  // Stage 1 HDC 2-tier telemetry (raw values, read straight by Brain).
  int32_t* ht = (int32_t*)(base + layout::kHdcTelemetry);
  ht[0] = hdc_.wmUsed();
  ht[1] = kHdcWmCap;
  ht[2] = hdc_.ltmUsed();
  ht[3] = kHdcLtmCap;
  ht[4] = hdc_.lastNovelty();
  ht[5] = hdc_.lastMaxPpm();
  ht[6] = hdc_.promotions();
  ht[7] = hdc_.evictions();
  ht[8] = kHdcDim;
  ht[9] = (int32_t)sizeof(HdcMemory);
  ht[10] = hdc_.lastMatchTier();
  ht[11] = hdc_.lastMatchTag();

  // Stage 2 LSM reservoir telemetry — ONLY 38352..38400 is written here; the
  // Stage 1 block above keeps its own bytes untouched.
  int32_t* rt = (int32_t*)(base + layout::kReservoirTelemetry);
  rt[0] = kResN;
  rt[1] = kResSynapses;
  rt[2] = reservoir_.activeCount();
  rt[3] = reservoir_.meanRatePpm();
  rt[4] = reservoir_.rhoPpm();
  rt[5] = reservoir_.eiRatioQ8();
  rt[6] = reservoir_.lastScorePpm();
  rt[7] = reservoir_.lastClass();
  rt[8] = (int32_t)sizeof(Reservoir);
  rt[9] = reservoir_.totalSteps();
  rt[10] = reservoir_.saturations();
  rt[11] = reservoir_.lastStepMicros();

  // v0.6.8 — the 64-bit counters, inside the same seqlock write.
  const int64_t wide[4] = {timestep_, seqId_, ltp_, ltd_};
  std::memcpy(base + layout::kCounter64, wide, sizeof(wide));

  hdr[layout::kVersionCounter / 4] = vc + 2;  // even again: consistent
}

size_t Engine::serializedSize() const {
  size_t n = 0;
  n += 16;                    // magic + version + length + checksum
  n += 16 * sizeof(int32_t);  // counters (legacy int32 mirrors)
  n += 4 * sizeof(int64_t);   // v0.6.8 wide counters {timestep, seqId, ltp, ltd}
  n += sizeof(v_);
  n += sizeof(theta_);
  n += sizeof(baseTheta_);
  n += sizeof(preTrace_);
  n += sizeof(postTrace_);
  n += sizeof(w_);
  n += sizeof(refractory_);
  n += sizeof(act_);
  n += sizeof(ring_);
  n += sizeof(dw_);
  n += sizeof(memories_);
  n += sizeof(memoryScore_);
  n += sizeof(int8_t) * kHdcDim;   // stimulus
  n += sizeof(stimCurrent_);
  n += sizeof(uint8_t) * 4;        // flags
  n += sizeof(uint64_t);           // rng state
  n += 8;                          // lastRecallSerial + lastRecallScore
  n += HdcMemory::serializedSize();  // Stage 1: WM + LTM slots, step, seed
  n += Reservoir::serializedSize();  // Stage 2: reservoir arena
  return n;
}

size_t Engine::serialize(uint8_t* out, size_t cap) const {
  size_t need = serializedSize();
  if (!out || cap < need) return 0;
  size_t off = 0;
  auto put = [&](const void* p, size_t n) {
    std::memcpy(out + off, p, n);
    off += n;
  };
  put("SYN1", 4);
  int32_t ver = kVersion;
  put(&ver, 4);
  int32_t total = (int32_t)need;
  put(&total, 4);
  int32_t zero = 0;
  put(&zero, 4);

  int32_t counters[16] = {seed_,      satI32(timestep_), satI32(seqId_), spikeSeq_,
                          dropped_,   saturations_,      weightClamps_, satI32(ltp_),
                          satI32(ltd_), memCount_,       memNext_,      ringHead_,
                          ringCount_, (int32_t)ringWraps_, dwHead_,    dwCount_};
  put(counters, sizeof(counters));
  const int64_t wide[4] = {timestep_, seqId_, ltp_, ltd_};
  put(wide, sizeof(wide));
  put(v_, sizeof(v_));
  put(theta_, sizeof(theta_));
  put(baseTheta_, sizeof(baseTheta_));
  put(preTrace_, sizeof(preTrace_));
  put(postTrace_, sizeof(postTrace_));
  put(w_, sizeof(w_));
  put(refractory_, sizeof(refractory_));
  put(act_, sizeof(act_));
  put(ring_, sizeof(ring_));
  put(dw_, sizeof(dw_));
  put(memories_, sizeof(memories_));
  put(memoryScore_, sizeof(memoryScore_));
  put(stimulus_, sizeof(stimulus_));
  put(stimCurrent_, sizeof(stimCurrent_));
  uint8_t flags[4] = {(uint8_t)(learningEnabled_ ? 1 : 0), (uint8_t)(running_ ? 1 : 0),
                      (uint8_t)(hasStimulus_ ? 1 : 0),
                      (uint8_t)(lastRecallSerial_ >= 0 ? 1 : 0)};
  put(flags, 4);
  int32_t lrs = lastRecallSerial_;
  int32_t lsc = lastRecallScore_;
  put(&lrs, 4);
  put(&lsc, 4);
  put(&rng_.s, sizeof(rng_.s));
  // Stage 1: the whole 2-tier HDC store rides along with the SNN state.
  const size_t wrote = hdc_.serialize(out + off, cap - off);
  if (wrote == 0) return 0;
  off += wrote;
  // Stage 2: the whole reservoir arena (topology + state) rides along.
  const size_t rwrote = reservoir_.serialize(out + off, cap - off);
  if (rwrote == 0) return 0;
  off += rwrote;
  // FNV-1a checksum over everything after the 16-byte prefix; stored where the
  // old format kept a reserved zero, so a torn or edited blob is rejected.
  uint64_t sum = 1469598103934665603ull;
  for (size_t i = 16; i < off; ++i) {
    sum ^= out[i];
    sum *= 1099511628211ull;
  }
  const int32_t checksum = (int32_t)(sum & 0x7FFFFFFFull);
  std::memcpy(out + 12, &checksum, 4);
  return off;
}

bool Engine::deserialize(const uint8_t* in, size_t len) {
  if (!in || len < 16) return false;
  size_t off = 0;
  auto get = [&](void* p, size_t n) -> bool {
    if (off + n > len) return false;
    std::memcpy(p, in + off, n);
    off += n;
    return true;
  };
  char magic[4];
  if (!get(magic, 4) || std::memcmp(magic, "SYN1", 4) != 0) return false;
  int32_t ver = 0, total = 0, checksum = 0;
  if (!get(&ver, 4)) return false;
  // v4 is this build; v3 is the phone's existing blob, migrated below.
  if (ver != kVersion && ver != kLegacyVersion) return false;
  if (!get(&total, 4) || !get(&checksum, 4)) return false;
  const size_t expectedSize = ver == kVersion
                                  ? serializedSize()
                                  : serializedSize() - 4 * sizeof(int64_t);
  if ((size_t)total != len || len != expectedSize) return false;
  {
    uint64_t sum = 1469598103934665603ull;
    for (size_t i = 16; i < len; ++i) {
      sum ^= in[i];
      sum *= 1099511628211ull;
    }
    if ((int32_t)(sum & 0x7FFFFFFFull) != checksum) return false;
  }

  int32_t counters[16];
  if (!get(counters, sizeof(counters))) return false;
  seed_ = counters[0];
  spikeSeq_ = counters[3];
  dropped_ = counters[4];
  saturations_ = counters[5];
  weightClamps_ = counters[6];
  memCount_ = counters[9];
  memNext_ = counters[10];
  ringHead_ = counters[11];
  ringCount_ = counters[12];
  ringWraps_ = (uint32_t)counters[13];
  dwHead_ = counters[14];
  dwCount_ = counters[15];

  // v0.6.8 migration. A v3 blob stored timestep/seqId/ltp/ltd in signed int32;
  // past INT32_MAX they wrapped negative. Re-reading the raw bit pattern as
  // uint32_t recovers the original positive count (e.g. -1638779978 ->
  // 2656187318) without touching memories, weights, WM or LTM. A v4 blob has
  // the exact 64-bit values right after the int32 counter block.
  if (ver == kLegacyVersion) {
    timestep_ = (int64_t)(uint32_t)counters[1];
    seqId_ = (int64_t)(uint32_t)counters[2];
    ltp_ = (int64_t)(uint32_t)counters[7];
    ltd_ = (int64_t)(uint32_t)counters[8];
  } else {
    int64_t wide[4];
    if (!get(wide, sizeof(wide))) return false;
    for (int i = 0; i < 4; ++i) {
      if (wide[i] < 0) return false;  // a counter is never negative
    }
    timestep_ = wide[0];
    seqId_ = wide[1];
    ltp_ = wide[2];
    ltd_ = wide[3];
  }
  if (memCount_ < 0 || memCount_ > kMaxMem) return false;
  if (ringHead_ < 0 || ringHead_ >= kRingCap) return false;
  if (ringCount_ < 0 || ringCount_ > kRingCap) return false;
  if (dwHead_ < 0 || dwHead_ >= kDwCap) return false;
  if (dwCount_ < 0 || dwCount_ > kDwCap) return false;

  if (!get(v_, sizeof(v_))) return false;
  if (!get(theta_, sizeof(theta_))) return false;
  if (!get(baseTheta_, sizeof(baseTheta_))) return false;
  if (!get(preTrace_, sizeof(preTrace_))) return false;
  if (!get(postTrace_, sizeof(postTrace_))) return false;
  if (!get(w_, sizeof(w_))) return false;
  if (!get(refractory_, sizeof(refractory_))) return false;
  if (!get(act_, sizeof(act_))) return false;
  if (!get(ring_, sizeof(ring_))) return false;
  if (!get(dw_, sizeof(dw_))) return false;
  if (!get(memories_, sizeof(memories_))) return false;
  if (!get(memoryScore_, sizeof(memoryScore_))) return false;
  if (!get(stimulus_, sizeof(stimulus_))) return false;
  if (!get(stimCurrent_, sizeof(stimCurrent_))) return false;
  uint8_t flags[4];
  if (!get(flags, 4)) return false;
  learningEnabled_ = flags[0] != 0;
  running_ = flags[1] != 0;
  hasStimulus_ = flags[2] != 0;
  int32_t lrs = -1, lsc = 0;
  if (!get(&lrs, 4) || !get(&lsc, 4)) return false;
  lastRecallSerial_ = lrs;
  lastRecallScore_ = lsc;
  if (!get(&rng_.s, sizeof(rng_.s))) return false;
  // The HDC deserializer requires exactly its own block length, so hand it the
  // slice rather than the rest of the blob (the reservoir block follows it now).
  if (len - off < HdcMemory::serializedSize()) return false;
  if (!hdc_.deserialize(in + off, HdcMemory::serializedSize())) return false;
  off += HdcMemory::serializedSize();
  if (!reservoir_.deserialize(in + off, len - off)) return false;
  off = len;
  for (int i = 0; i < memCount_ && i < kMaxMem; ++i)
    memories_[i].label[kLabelLen - 1] = '\0';
  return true;
}

// ------------------------------------------------------------------- gates
namespace {

int countRecalls(Engine& e, const char* const* cues, int n, int expectedSerial) {
  int hits = 0;
  for (int i = 0; i < n; ++i) {
    e.recall(cues[i]);
    if (expectedSerial < 0) {
      if (e.lastRecallSerial() < 0) ++hits;
    } else if (e.lastRecallSerial() == expectedSerial) {
      ++hits;
    }
  }
  return hits;
}

}  // namespace

GateReport runQaGate(int seed, int steps, int reproRuns) {
  GateReport g;
  std::memset(&g, 0, sizeof(g));
  const QaCase& c = qaCase();
  if (steps < 1) steps = 1;
  if (reproRuns < 2) reproRuns = 2;
  if (reproRuns > 3) reproRuns = 3;

  // ---- (1) reproducibility: identical scripts -> identical state
  for (int run = 0; run < reproRuns; ++run) {
    static Engine e;
    e.init(seed);
    int serial = e.teach(c.taught);
    if (serial < 0) {
      g.reproInt32Errors++;
    }
    e.setStimulus(c.cues[0]);
    e.step(200);
    e.recall(c.cues[1]);
    g.reproHash[run] = e.stateHash();
    if (run == 0) {
      g.ltp = e.ltpCount();
      g.ltd = e.ltdCount();
      g.memoryCount = e.memoryCount();
    }
    if (run > 0 && g.reproHash[run] == g.reproHash[0]) ++g.reproIdentical;
    g.reproSaturations += e.saturations();
    for (int n = 0; n < kNeurons; ++n) {
      if (e.vmem(n) > kVCeilingUv || e.vmem(n) < -kVCeilingUv) ++g.reproInt32Errors;
      if (e.theta(n) > kThetaMaxUv || e.theta(n) < kThreshUv) ++g.reproInt32Errors;
    }
    for (int pre = 0; pre < kL0; ++pre)
      for (int post = 0; post < kL1; ++post) {
        int w = e.weight(pre, post);
        if (w > kWeightMax || w < -kWeightMax) ++g.reproInt16Errors;
      }
  }
  g.reproRuns = reproRuns;

  // ---- (2) zero-gap / zero-drop over the gate's timesteps (10,000 when full)
  {
    static Engine e;
    e.init(seed);
    e.teach(c.taught);
    e.setStimulus("synapse core self test");
    int seq0 = e.sequenceId();
    e.step(steps);
    g.stepsRun = e.sequenceId() - seq0;
    g.stepGaps = e.stepGaps();
    g.droppedEvents = e.droppedEvents();
    g.ringWraps = e.ringWraps();
  }

  // ---- overflow counter: core value and snapshot value must agree
  {
    static Engine e;
    e.init(seed);
    int dropped = e.debugOverflow(kEventQueueCap + 777);
    g.overflowDropped = dropped;
    static uint8_t snap[layout::kTotalBytes];
    e.writeSnapshot(snap);
    int32_t fromBuffer = 0;
    std::memcpy(&fromBuffer, snap + layout::kDroppedEvents, 4);
    g.overflowBuffer = fromBuffer;
  }

  // ---- (3) 1-memory learn / recall + ablation
  {
    static Engine fresh;
    fresh.init(seed);
    g.recallBefore = countRecalls(fresh, c.cues, 10, 1);

    static Engine e;
    e.init(seed);
    int serial = e.teach(c.taught);
    g.recallAfter = countRecalls(e, c.cues, 10, serial);
    g.recallUnrelated = countRecalls(e, c.unrelated, 10, serial);

    static uint8_t state[kSerializedCap];
    size_t n = e.serialize(state, sizeof(state));
    static Engine restored;
    restored.init(seed);
    bool ok = n > 0 && restored.deserialize(state, n);
    g.recallAfterReload = ok ? countRecalls(restored, c.cues, 10, serial) : 0;

    // Save/restore must keep the tier counts, counters, tag and checksum.
    int32_t storedChecksum = 0;
    std::memcpy(&storedChecksum, state + 12, 4);
    uint64_t sum = 1469598103934665603ull;
    for (size_t i = 16; i < n; ++i) {
      sum ^= state[i];
      sum *= 1099511628211ull;
    }
    const bool checksumOk =
        n > 0 && (int32_t)(sum & 0x7FFFFFFFull) == storedChecksum;
    const bool countersOk = ok && restored.hdcWmUsed() == e.hdcWmUsed() &&
                            restored.hdcLtmUsed() == e.hdcLtmUsed() &&
                            restored.hdcPromotions() == e.hdcPromotions() &&
                            restored.hdcEvictions() == e.hdcEvictions() &&
                            restored.hdcMatchTag() == e.hdcMatchTag();
    g.hdcPersistOk = (checksumOk && countersOk) ? 1 : 0;

    static Engine ablated;
    ablated.init(seed);
    ablated.setLearningEnabled(false);
    int abSerial = ablated.teach(c.taught);  // must refuse
    g.recallAblation = countRecalls(ablated, c.cues, 10, abSerial > 0 ? abSerial : 1);
    if (abSerial > 0) g.recallAblation = -1;  // a memory formed while STDP was off
    // Learning OFF must freeze both HDC tiers as well as STDP.
    g.hdcAblationOk =
        (abSerial < 0 && ablated.hdcWmUsed() == 0 && ablated.hdcLtmUsed() == 0) ? 1 : 0;
  }

  // ---- (4) Stage 1: LifeHD 2-tier HDC gates + Engine integration
  {
    HdcGateReport hr = runHdcMemoryGate(seed);
    g.hdcPass = hr.pass;
    g.hdcReproIdentical = hr.reproIdentical;
    g.hdcNoveltyOk = (hr.wmAfterNovel == 1 && hr.wmAfterDuplicate == 1) ? 1 : 0;
    g.hdcConsolidateOk = hr.consolidateOk;
    g.hdcEvictOk = hr.evictOk;
    g.hdcBoundaryOk = hr.boundaryOk;
    g.hdcDotParityOk = hr.dotParityOk;
    g.hdcArenaOk = hr.arenaOk;
    g.hdcPersistOk = (g.hdcPersistOk == 1 && hr.persistOk == 1) ? 1 : 0;
    g.hdcPromotions = hr.promotions;
    g.hdcEvictions = hr.evictions;

    // End to end through Engine::teach/recall: first teach -> WM slot, third
    // teach of the same text -> LTM consolidation, recall -> read-only query.
    static Engine h;
    h.init(seed);
    int t1 = h.teach(c.taught);
    int t2 = h.teach(c.taught);
    int t3 = h.teach(c.taught);
    bool integrated = (t1 > 0 && t2 > 0 && t3 > 0 && h.hdcWmUsed() == 0 && h.hdcLtmUsed() == 1 &&
                       h.hdcPromotions() == 1 && h.hdcMatchTier() == 2);
    h.recall(c.cues[0]);
    integrated = integrated && h.hdcMatchTier() == 2 && h.hdcMatchTag() > 0;
    g.hdcIntegrationOk = integrated ? 1 : 0;
    g.hdcWmUsed = h.hdcWmUsed();
    g.hdcLtmUsed = h.hdcLtmUsed();

    // The 3-teach state (one promotion) must round-trip with the same counters
    // and the same HDC arena hash, not merely the same occupancy.
    static uint8_t hstate[kSerializedCap];
    const size_t hn = h.serialize(hstate, sizeof(hstate));
    static Engine hrestored;
    hrestored.init(seed);
    const bool hok = hn > 0 && hrestored.deserialize(hstate, hn);
    const bool countersSame =
        hok && hrestored.hdcWmUsed() == h.hdcWmUsed() &&
        hrestored.hdcLtmUsed() == h.hdcLtmUsed() &&
        hrestored.hdcPromotions() == h.hdcPromotions() &&
        hrestored.hdcEvictions() == h.hdcEvictions() &&
        hrestored.hdcMatchTag() == h.hdcMatchTag() &&
        hrestored.hdcMemory().stateHash() == h.hdcMemory().stateHash();
    if (!countersSame) g.hdcPersistOk = 0;
  }

  // ---- (5) corrupted persistence: explicit rejection, no state mutation
  {
    static Engine keep;
    keep.init(seed);
    keep.teach(c.taught);
    keep.teach(c.taught);
    const uint64_t before = keep.stateHash();
    static uint8_t good[kSerializedCap];
    const size_t n = keep.serialize(good, sizeof(good));
    static uint8_t bad[kSerializedCap];
    auto rejects = [&](const uint8_t* buf, size_t len) {
      static Engine probe;
      probe.init(seed);
      return probe.deserialize(buf, len) == false;
    };
    std::memcpy(bad, good, n);
    bad[0] = 'X';  // wrong magic
    const bool magicOk = rejects(bad, n);
    const bool truncOk = rejects(good, n - 8);  // truncated
    std::memcpy(bad, good, n);
    bad[n / 2] ^= 0x5A;  // payload byte -> checksum mismatch
    const bool checksumOk = rejects(bad, n);

    // A failed load must leave the source engine untouched and usable.
    const bool untouched = (keep.stateHash() == before);
    keep.recall(c.cues[0]);
    const bool usable = (keep.lastRecallSerial() > 0 && keep.hdcMatchTier() >= 1 &&
                         keep.hdcMatchTag() > 0);
    g.hdcCorruptOk =
        (n > 0 && magicOk && truncOk && checksumOk && untouched && usable) ? 1 : 0;
  }

  // ---- (6) Stage 2: LSM reservoir gates
  {
    ReservoirGateReport rr = runReservoirGate(seed);
    g.resPass = rr.pass;
    g.resReproIdentical = rr.reproIdentical;
    g.resParityOk = (rr.parityV == 1 && rr.parityTrace == 1 && rr.parityReadout == 1) ? 1 : 0;
    g.resVectorPathNeon = rr.vectorPathNeon;
    g.resSteps = rr.stepsRun;
    g.resMeanRatePpm = rr.meanRatePpm;
    g.resMinRatePpm = rr.minRatePpm;
    g.resMaxRatePpm = rr.maxRatePpm;
    g.resSilentWindows = rr.silentWindows;
    g.resDropped = rr.droppedSpikes;
    g.resSaturations = rr.saturations;
    g.resOrderSeparated = rr.orderSeparated;
    g.resOrderPairs = rr.orderPairs;
    g.resRhoPpm = rr.rhoPpm;
    g.resRhoVerifyPpm = rr.rhoVerifyPpm;
    g.resEiRatioQ8 = rr.eiRatioQ8;
    g.resDaleOk = rr.daleOk;
    g.resArenaBytes = rr.arenaBytes;
  }

  // ---- (7) buffer isolation: Stage 2 writes only 38352..38400 and Brain reads
  // 1:1 with the runtime
  {
    static Engine be;
    be.init(seed);
    be.teach(c.taught);
    be.setStimulus(c.cues[0]);
    be.step(300);
    static uint8_t snap[layout::kTotalBytes];
    std::memset(snap, 0xAA, sizeof(snap));
    // The seqlock word is engine-owned: start it at 0 so the write can make it
    // even again (a 0xAA sentinel would make the counter negative).
    const int32_t zero = 0;
    std::memcpy(snap, &zero, 4);
    be.writeSnapshot(snap);

    const int32_t* ht = (const int32_t*)(snap + layout::kHdcTelemetry);
    const bool stage1 = ht[0] == be.hdcWmUsed() && ht[2] == be.hdcLtmUsed() &&
                        ht[6] == be.hdcPromotions() && ht[9] == (int32_t)sizeof(HdcMemory) &&
                        ht[11] == be.hdcMatchTag();
    const int32_t* rt = (const int32_t*)(snap + layout::kReservoirTelemetry);
    const Reservoir& rs = be.reservoir();
    const bool tel = rt[0] == kResN && rt[1] == kResSynapses &&
                     rt[2] == rs.activeCount() && rt[3] == rs.meanRatePpm() &&
                     rt[4] == rs.rhoPpm() && rt[5] == rs.eiRatioQ8() &&
                     rt[6] == rs.lastScorePpm() && rt[7] == rs.lastClass() &&
                     rt[8] == (int32_t)sizeof(Reservoir) && rt[9] == rs.totalSteps() &&
                     rt[10] == rs.saturations();
    int32_t vc = 0;
    std::memcpy(&vc, snap, 4);
    const bool seqOk = (vc & 1) == 0 && vc > 0;
    // The bytes just before the Stage 2 block still carry the Stage 1 block,
    // and the v0.6.8 int64 counter block follows the reservoir telemetry.
    const bool adjacent = layout::kReservoirTelemetry == layout::kHdcTelemetry + 48 &&
                          layout::kCounter64 == layout::kReservoirTelemetry + 48 &&
                          layout::kCounter64 + layout::kCounter64Bytes == layout::kTotalBytes;
    g.resStage1Intact = (stage1 && adjacent) ? 1 : 0;
    g.resTelemetryOk = (tel && seqOk) ? 1 : 0;
    g.resBufferIsolationOk = (stage1 && tel && seqOk && adjacent) ? 1 : 0;
  }

  g.pass = (g.reproIdentical == reproRuns - 1 && g.reproSaturations == 0 &&
            g.reproInt32Errors == 0 && g.reproInt16Errors == 0 &&
            g.stepsRun == steps && g.droppedEvents == 0 && g.stepGaps == 0 &&
            g.overflowBuffer == g.overflowDropped && g.overflowDropped > 0 &&
            g.recallBefore <= 1 && g.recallAfter >= 9 &&
            g.recallAfterReload >= 9 && g.recallUnrelated <= 1 &&
            g.recallAblation <= 1 && g.hdcPass == 1 && g.hdcPersistOk == 1 &&
            g.hdcAblationOk == 1 && g.hdcIntegrationOk == 1 && g.hdcBoundaryOk == 1 &&
            g.hdcDotParityOk == 1 && g.hdcArenaOk == 1 && g.hdcCorruptOk == 1 &&
            g.resPass == 1 && g.resParityOk == 1 && g.resStage1Intact == 1 &&
            g.resTelemetryOk == 1 && g.resBufferIsolationOk == 1)
               ? 1
               : 0;
  return g;
}

}  // namespace synapse
