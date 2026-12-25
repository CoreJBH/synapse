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

// Learning steps between two re-centrings of the dense L0 -> L1 weights. Teaching
// used to do it; now only step() moves those weights.
constexpr int64_t kRenormEvery = 256;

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
inline int64_t satAdd64(int64_t v, int64_t d) { return v >= INT64_MAX - d ? INT64_MAX : v + d; }
inline int64_t satInc64(int64_t v) { return satAdd64(v, 1); }

// A legacy int32 header mirror: never negative, capped at INT32_MAX.
inline int32_t satI32(int64_t v) {
  if (v <= 0) return 0;
  if (v >= (int64_t)INT32_MAX) return INT32_MAX;
  return (int32_t)v;
}

uint64_t mix64(uint64_t x) { return hdcMix64(x); }

void rngSeed64(Rng& r, uint64_t x) {
  r.s = mix64(x) | 1ull;
  for (int i = 0; i < 4; ++i) r.next();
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
  std::memset(act_, 0, sizeof(act_));
  std::memset(ring_, 0, sizeof(ring_));
  std::memset(dw_, 0, sizeof(dw_));
  net_.init();
  lastEvents_ = 0;
  hdc_.init(seed);
  reservoir_.init(seed);
  std::memset(stimulus_, 0, sizeof(stimulus_));
  std::memset(stimCurrent_, 0, sizeof(stimCurrent_));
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
    if (learningEnabled_ && timestep_ % kRenormEvery == 0) homeostaticRenormalize();
  }
}

void Engine::stepInternal(bool allowLearning) {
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

void Engine::encodeText(const char* utf8, int seed, int8_t out[kHdcDim]) {
  hdcEncodeText(utf8, seed, out);
}

int Engine::teach(const char* utf8) {
  if (!learningEnabled_) return -1;
  int32_t grown = 0, depressed = 0;
  const int slot = net_.teach(utf8, &grown, &depressed);
  if (slot < 0) return -1;
  ++learnOps_;
  ltp_ = satAdd64(ltp_, grown);
  ltd_ = satAdd64(ltd_, depressed);
  // The engine clock moves by what happened: one tick per synapse that learned,
  // and at least one, so two phones can still tell whose state is the later one.
  const int ticks = grown > 0 ? grown : 1;
  timestep_ = satAdd64(timestep_, ticks);
  seqId_ = satAdd64(seqId_, ticks);

  // The HDC store files the same sentence, as the yardstick for the network.
  int8_t vec[kHdcDim];
  encodeText(net_.label(slot), seed_, vec);
  hdc_.remember(vec, net_.label(slot));

  lastRecallSerial_ = slot + 1;
  lastRecallScore_ = 1000000;
  lastSnnPpm_ = 1000000;
  lastHdcPpm_ = hdc_.lastMatchPpm();
  return slot + 1;
}

int Engine::reinforce(int serial, const char* cue) {
  if (!learningEnabled_) return 0;
  const int changed = net_.reinforce(serial - 1, cue);
  if (changed == 0) return 0;
  ++learnOps_;
  ltp_ = satAdd64(ltp_, changed);
  timestep_ = satAdd64(timestep_, changed);
  seqId_ = satAdd64(seqId_, changed);
  return changed;
}

bool Engine::forget(int serial) {
  if (!net_.occupied(serial - 1)) return false;
  net_.forget(serial - 1);
  timestep_ = satAdd64(timestep_, 1);
  seqId_ = satAdd64(seqId_, 1);
  return true;
}

int Engine::recall(const char* utf8) {
  const NetRecall r = net_.recall(utf8);
  ++recallOps_;
  hdc_.resetMatch();  // the HDC store was not asked
  lastEvents_ = r.events;
  lastRecallScore_ = r.ppm;
  lastSnnPpm_ = r.ppm;
  lastHdcPpm_ = 0;
  lastRecallSerial_ = (r.slot >= 0 && r.ppm >= net_.thresholdPpm()) ? r.slot + 1 : -1;
  return r.ppm;
}

int Engine::hdcProbe(const char* utf8) {
  int8_t vec[kHdcDim];
  encodeText(utf8, seed_, vec);
  lastHdcPpm_ = hdc_.query(vec);
  return lastHdcPpm_;
}

// Everything a v3/v4 blob remembers, taught to the new network once, oldest first:
// the long-term and working HDC slots in the order they were last used, then the
// eight dense memories. A label that is only a question ("강아지 이름이 뭐야?") is
// left behind: older versions stored every chat line, and a stored question answers
// itself.
void Engine::migrate(const LegacyMemory* old, int count, int next) {
  net_.init();
  auto take = [&](const char* label) {
    size_t n = std::strlen(label);
    while (n > 0 && label[n - 1] == ' ') --n;
    if (n == 0 || label[n - 1] == '?') return;
    net_.teach(label, nullptr, nullptr);
  };
  uint64_t after = 0;
  for (;;) {
    const HdcSlot* pick = nullptr;
    for (int i = 0; i < kHdcWmCap + kHdcLtmCap; ++i) {
      const HdcSlot& s = i < kHdcWmCap ? hdc_.wmSlot(i) : hdc_.ltmSlot(i - kHdcWmCap);
      if (s.occupied && s.lastUsedStep > after &&
          (!pick || s.lastUsedStep < pick->lastUsedStep))
        pick = &s;
    }
    if (!pick) break;
    after = pick->lastUsedStep;
    take(pick->label);
  }
  for (int i = 0; i < count; ++i) take(old[(next + kMaxMem - count + i) % kMaxMem].label);
}

int Engine::tokenCount(const char* utf8) {
  uint32_t cps[kMaxTokens];
  int n = hdcDecodeUtf8(utf8, cps, kMaxTokens);
  if (n <= 0) return 0;
  return n + (n - 1);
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
  const uint64_t netHash = net_.stateHash();
  h.bytes(&netHash, sizeof(netHash));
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
  hdr[layout::kMemoryCount / 4] = net_.count();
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

  std::memset(base + layout::kMemorySignature, 0,
              (size_t)(layout::kActivity - layout::kMemorySignature));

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
  n += sizeof(int8_t) * kHdcDim;   // stimulus
  n += sizeof(stimCurrent_);
  n += sizeof(uint8_t) * 4;        // flags
  n += sizeof(uint64_t);           // rng state
  n += 8;                          // lastRecallSerial + lastRecallScore
  n += HdcMemory::serializedSize();  // Stage 1: WM + LTM slots, step, seed
  n += Reservoir::serializedSize();  // Stage 2: reservoir arena
  n += net_.serializedSize();        // the memory network, as long as it is full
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
                          satI32(ltd_), net_.count(),    0,             ringHead_,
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
  const size_t nwrote = net_.serialize(out + off, cap - off);
  if (nwrote == 0) return 0;
  off += nwrote;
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
  // v5 is this build; a phone that updates still has a v3 or v4 blob.
  if (ver < kLegacyVersion || ver > kVersion) return false;
  const bool legacy = ver < kVersion;
  if (!get(&total, 4) || !get(&checksum, 4)) return false;
  size_t fixedSize = serializedSize() - net_.serializedSize();
  if (legacy) fixedSize += kMaxMem * (sizeof(LegacyMemory) + sizeof(int32_t));
  if (ver < kWideCounterVersion) fixedSize -= 4 * sizeof(int64_t);
  if ((size_t)total != len || (legacy ? len != fixedSize : len <= fixedSize)) return false;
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
  const int memCount = counters[9];
  const int memNext = counters[10];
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
  if (ver < kWideCounterVersion) {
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
  if (memCount < 0 || memCount > (legacy ? kMaxMem : kNetMemCap)) return false;
  if (memNext < 0 || memNext >= kMaxMem) return false;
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
  static_assert(sizeof(LegacyMemory) == 2452, "v3/v4 memory record");
  LegacyMemory old[kMaxMem];
  if (legacy) {
    int32_t scores[kMaxMem];
    if (!get(old, sizeof(old)) || !get(scores, sizeof(scores))) return false;
    for (LegacyMemory& m : old) m.label[kLabelLen - 1] = '\0';
  }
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
  if (len - off < Reservoir::serializedSize()) return false;
  if (!reservoir_.deserialize(in + off, Reservoir::serializedSize())) return false;
  off += Reservoir::serializedSize();
  if (legacy) {
    migrate(old, memCount, memNext);
    // Serials are new, so an old "last recall" points at nothing.
    lastRecallSerial_ = -1;
    lastRecallScore_ = 0;
    return true;
  }
  size_t used = 0;
  if (!net_.deserialize(in + off, len - off, &used) || used != len - off) return false;
  return net_.count() == memCount;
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

    // End to end through Engine::teach: first teach -> WM slot, third teach of the
    // same text -> LTM consolidation; the network keeps one memory with 3 hits.
    static Engine h;
    h.init(seed);
    int t1 = h.teach(c.taught);
    int t2 = h.teach(c.taught);
    int t3 = h.teach(c.taught);
    bool integrated = (t1 > 0 && t2 > 0 && t3 > 0 && h.hdcWmUsed() == 0 && h.hdcLtmUsed() == 1 &&
                       h.hdcPromotions() == 1 && h.hdcMatchTier() == 2);
    integrated = integrated && t1 == t2 && t2 == t3 && h.memoryCount() == 1 &&
                 h.net().hits(t1 - 1) == 3 && h.net().selfCheck();
    h.hdcProbe(c.cues[0]);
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
    keep.hdcProbe(c.cues[0]);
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
