// Synapse Stage 2 — LSM reservoir (fixed random recurrent pool + local readout).
//
// A liquid state machine: N = 1024 LIF neurons, 80 % excitatory / 20 %
// inhibitory, wired with a fixed sparse CSR matrix (fan-out k = 16, so
// 16,384 synapses). The recurrent weights never learn; only the small readout
// on top of the filtered spike trace r_i(t) is trained. That is what Stage 3
// (R-STDP with an astrocyte gate) will build on.
//
// Fixed-point contract (same discipline as Stage 0/1: no float in state)
// ---------------------------------------------------------------------
//   weight      : int16_t Q8.8 (256 == 1.0). Sign comes from the source cell
//                 (Dale's law): excitatory source -> positive, inhibitory
//                 source -> negative, |w_I| ~ 4 * |w_E|.
//   V_mem,      : int32_t Q8.8 membrane units. rest 0, reset 0,
//   theta,        threshold starts at kResThreshQ8 and adapts upward per spike.
//   I_syn
//   r_i(t)      : int32_t filtered spike trace; feature = r_i - slow baseline
//   decay       : arithmetic right shift (>> 8) everywhere, so a negative value
//                 rounds exactly like vshrq_n_s32 (an arithmetic shift = floor)
//   readout dot : int32 lanes, both operands shifted >> 6 so the sum provably
//                 stays inside int32
//   spectral    : integer power iteration, int64 Q16.16, 20 iterations
//   radius
//
// Nothing is allocated after init(): every array is a fixed-size member, so
// sizeof(Reservoir) is the whole footprint (~166 KB, under the 256 KB Stage 2
// ceiling and far under the 64 MB budget).

#pragma once

#include <cstdint>
#include <cstddef>

#include "hdc_memory.h"

namespace synapse {

// ---------------------------------------------------------------- dimensions
constexpr int kResN        = 1024;              // reservoir neurons
constexpr int kResE        = 819;               // excitatory, indices [0,819)
constexpr int kResI        = 205;               // inhibitory, [819,1024)
constexpr int kResK        = 16;                // fan-out per neuron
constexpr int kResSynapses = kResN * kResK;     // 16,384
constexpr int kResInDim    = kHdcDim;           // driven by a Stage 1 hypervector
constexpr int kResClasses  = 2;                 // order readout: A->B / B->A
constexpr int kResFeatDim  = 2 * kResN;         // (first half | second half)

// Per-timestep event budget. A healthy run stays at 1-20 % of 1024 neurons
// (10-205 spikes), so 512 is never reached; if it ever is, the excess is
// counted in droppedSpikes() instead of being silently truncated.
constexpr int kResSpikeBudget = 512;

// --------------------------------------------------------------- fixed point
constexpr int32_t kResThreshQ8    = 1024;  // 4.0 membrane units
constexpr int32_t kResResetQ8     = 0;
constexpr int32_t kResLeakQ8      = 40;    // leak 0.156 per step
constexpr int32_t kResSynDecayQ8  = 150;   // I_syn decay 0.586 per step
constexpr int32_t kResInQ8        = 220;   // input drive, +-kResInQ8 per step
constexpr int32_t kResNoiseQ8     = 40;    // background fluctuation, +-
constexpr int32_t kResThetaBumpQ8 = 160;   // spike-triggered threshold bump
constexpr int32_t kResThetaMaxQ8  = 4096;
constexpr int32_t kResTraceDecayQ8 = 252;  // 0.984 -> tau ~ 62 steps
constexpr int32_t kResTraceGain    = 1024;
constexpr int   kResSlowShift      = 7;    // slow baseline tau ~ 128 steps
constexpr int32_t kResFeatClamp    = 8192;
constexpr int   kResRefracSteps    = 2;
constexpr int32_t kResVCeilQ8      = 1 << 20;  // divergence guard
constexpr int32_t kResISynCeilQ8   = 1 << 18;
constexpr int32_t kResWeQ8         = 44;       // base |w_E| before rho scaling
constexpr int32_t kResEiRatioQ8    = 4 * 256;  // |w_I| = 4 * |w_E|

// Spectral radius target. init() measures rho with the same integer power
// iteration the gate uses and re-scales until the measured value sits inside
// [0.88, 0.92]; the gate then re-measures from a different start vector.
constexpr int kResRhoTargetPpm = 900000;
constexpr int kResRhoLoPpm     = 880000;
constexpr int kResRhoHiPpm     = 920000;
constexpr int kResRhoIters     = 20;

// Readout shift: (feat >> 6) * (proto >> 6), 2048 terms of |value| <= 128*128
// -> |sum| <= 3.4e7, which cannot overflow an int32 lane or the scalar sum.
constexpr int kReadoutShift = 6;

// Serialized reservoir block: 16-byte prefix + the raw arena.
constexpr size_t kResBlobPrefix = 16;

// ------------------------------------------------------------------- report
struct ReservoirGateReport {
  int pass;
  // (1) determinism + vector/scalar parity
  int reproRuns;            // 3
  int reproIdentical;       // runs whose state hash matched run 0 (2 required)
  uint64_t reproHash[3];
  int parityChecks;         // array comparisons performed
  int parityV;              // 1 = V_mem bit-identical scalar vs vector, every step
  int parityTrace;          // 1 = r_i(t) and the slow trace bit-identical
  int parityReadout;        // 1 = readout dot bit-identical
  int vectorPathNeon;       // 1 = real arm_neon.h body, 0 = vector-extension shim
  // (2) firing rate + stability
  int stepsRun;             // 10000 required
  int meanRatePpm;          // 10,000 .. 200,000 required
  int minRatePpm;           // quietest 250-step window
  int maxRatePpm;           // busiest 250-step window
  int silentWindows;        // windows with no spike at all (0 required)
  int droppedSpikes;        // event-budget drops (0 required)
  int saturations;          // membrane / synaptic clamps (0 required)
  // (3) order-sensitive readout
  int orderPairs;           // 10
  int orderSeparated;       // >= 9 required
  int lastClassA;           // classification of the A->B probe
  int lastClassB;           // classification of the B->A probe
  int minMarginPpm;         // smallest separating margin seen
  // (4) spectral radius + E/I
  int rhoPpm;               // 880,000 .. 920,000 required
  int rhoVerifyPpm;         // second estimate, different start vector
  int eiRatioQ8;            // 972 .. 1075 (3.8 .. 4.2) required
  int daleOk;               // E synapses > 0, I synapses < 0 for every synapse
  // (5) buffer isolation — filled by the caller that owns an Engine
  int bufferIsolationOk;
  int stage1Intact;
  int telemetryOk;
  int arenaBytes;
};

// ---------------------------------------------------------------- reservoir

// 1 = this build's reservoir step runs the real arm_neon.h body on this CPU,
// 0 = the portable vector-extension shim. Compile-time choice (SY_RES_NEON),
// exposed so Brain reports the kernel it is actually running.
int reservoirVectorPathNeon();

class alignas(16) Reservoir {
 public:
  void init(int seed);

  // Drive from a Stage 1 hypervector (bipolar int8). Cleared by clearInput().
  // Calling it again replaces the drive immediately (a new token).
  void setInput(const int8_t* hv);
  void clearInput();

  // Advance one timestep. step() runs the NEON body when the build has one,
  // otherwise the vector-extension body; stepScalar()/stepVector() exist so the
  // gate can run both on the same seed and compare them.
  void step();
  void stepScalar();
  void stepVector();

  // ------------------------------------------------ order readout (Stage 2/3)
  void readoutReset();
  void sequenceBegin(int segmentSteps);  // clears state, starts accumulating
  void sequenceEnd();
  void sequenceLearn(int classId);       // fold the last sequence into a class
  void readoutFinalize();                // acc / count -> prototype
  int  readoutClassify();                // 0/1, sets lastClass/lastScorePpm
  int  readoutScore(int classId) const;

  // ------------------------------------------------------------- telemetry
  int activeCount() const { return lastActive_; }
  int totalSpikes() const { return spikesTotal_; }
  int meanRatePpm() const;
  int rhoPpm() const { return rhoPpm_; }
  int eiRatioQ8() const { return eiRatioQ8_; }
  int lastClass() const { return lastClass_; }
  int lastScorePpm() const { return lastScore_; }
  int totalSteps() const { return steps_; }
  int droppedSpikes() const { return dropped_; }
  int saturations() const { return saturations_; }
  int silentSteps() const { return silent_; }
  int lastStepMicros() const { return stepMicros_; }
  int seed() const { return seed_; }
  static int arenaBytes() { return (int)sizeof(Reservoir); }
  static int synapseCount() { return kResSynapses; }
  static int neuronCount() { return kResN; }

  // -------------------------------------------------------------- inspection
  int16_t weightAt(int syn) const {
    return (syn >= 0 && syn < kResSynapses) ? weightsQ8[syn] : 0;
  }
  int16_t colIdxAt(int syn) const {
    return (syn >= 0 && syn < kResSynapses) ? colIdx[syn] : -1;
  }
  int rowStart(int neuron) const {
    return (neuron >= 0 && neuron <= kResN) ? rowPtr[neuron] : 0;
  }
  int32_t vmem(int i) const { return v[i]; }
  int32_t thetaAt(int i) const { return theta[i]; }
  int32_t iSynAt(int i) const { return iSyn[i]; }
  int32_t traceAt(int i) const { return trace[i]; }
  int32_t traceSlowAt(int i) const { return traceSlow[i]; }
  int32_t featureAt(int i) const { return feature[i]; }
  int32_t roFeatureAt(int i) const { return roFeat[i]; }
  int32_t firedAt(int i) const { return fired[i]; }
  int32_t readoutDotScalarAt(int cls) const;
  int32_t readoutDotVectorAt(int cls) const;
  uint64_t stateHash() const;

  // Integer power iteration on the recurrent matrix, in Q16.16. Read-only.
  int64_t rhoQ16(uint64_t startSeed, int iters) const;

  // ------------------------------------------------------------ persistence
  static constexpr size_t serializedSize() { return kResBlobPrefix + sizeof(Reservoir); }
  size_t serialize(uint8_t* out, size_t cap) const;
  bool deserialize(const uint8_t* in, size_t len);

  void noteStepMicros(int us) { stepMicros_ = us; }

 private:
  void buildTopology(int seed);
  void buildWeights();
  void scaleWeights(int32_t num, int32_t den);
  void resetNeuronState();
  void resetCounters();
  void stepCommon(bool vector);
  void updateNoise();
  void decaySynapses();
  void updateMembranes();
  void deliverSpikes();
  void updateTraces();
  void updateReadoutFeature();
  void buildRoFeature();

 public:
  // ---- the arena itself is public plain data: the gate test memcpy's it to
  // compare the scalar and vector kernels lane by lane, `offsetof` needs one
  // access level, and deserialize() reads it straight out of the blob.
  // ---- immutable topology (built once in init from the seed)
  int32_t rowPtr[kResN + 1];        // 4,100 B
  int16_t colIdx[kResSynapses];     // 32,768 B
  int16_t weightsQ8[kResSynapses];  // 32,768 B

  // ---- dynamic state: contiguous, 16-byte aligned lanes. Stage 3 can stream
  // these straight into R-STDP eligibility traces.
  alignas(16) int32_t v[kResN];
  alignas(16) int32_t theta[kResN];
  alignas(16) int32_t iSyn[kResN];
  alignas(16) int32_t trace[kResN];      // r_i(t)
  alignas(16) int32_t traceSlow[kResN];  // slow baseline of r_i(t)
  alignas(16) int32_t drive[kResN];
  alignas(16) int32_t noise[kResN];
  alignas(16) int32_t feature[kResN];    // r_i - slow, clamped
  alignas(16) int32_t fired[kResN];
  alignas(16) int32_t refract[kResN];
  // readout: two-half temporal projection of r_i(t)
  alignas(16) int32_t seqAcc0[kResN];
  alignas(16) int32_t seqAcc1[kResN];
  alignas(16) int32_t roFeat[kResFeatDim];
  alignas(16) int32_t proto[kResClasses * kResFeatDim];
  alignas(16) int32_t protoAcc[kResClasses * kResFeatDim];
  alignas(16) int32_t protoCount[kResClasses];

  // ---- counters
  int32_t  seed_;
  int32_t  rhoPpm_;
  int32_t  eiRatioQ8_;
  int32_t  steps_;
  int32_t  spikesTotal_;
  int32_t  lastActive_;
  int32_t  pendingActive_;
  int32_t  dropped_;
  int32_t  saturations_;
  int32_t  silent_;
  int32_t  stepMicros_;
  int32_t  seqSteps_;
  int32_t  seqHalf_;
  int32_t  seqActive_;
  int32_t  cnt0_;
  int32_t  cnt1_;
  int32_t  lastClass_;
  int32_t  lastScore_;
  int32_t  vectorStep_;
  int32_t  reserved0_;
  uint64_t rngState_;
};

static_assert(offsetof(Reservoir, v) % 16 == 0, "v must be 16-byte aligned");
static_assert(offsetof(Reservoir, theta) % 16 == 0, "theta must be 16-byte aligned");
static_assert(offsetof(Reservoir, iSyn) % 16 == 0, "iSyn must be 16-byte aligned");
static_assert(offsetof(Reservoir, trace) % 16 == 0, "trace must be 16-byte aligned");
static_assert(offsetof(Reservoir, feature) % 16 == 0, "feature must be 16-byte aligned");
static_assert(offsetof(Reservoir, proto) % 16 == 0, "proto must be 16-byte aligned");
static_assert(sizeof(Reservoir) % 16 == 0, "Reservoir must stay 16-byte aligned");
static_assert(sizeof(Reservoir) < 256 * 1024, "Stage 2 arena must stay under 256 KB");
static_assert(kResE + kResI == kResN, "E + I must cover the pool");
static_assert(kResSynapses == 16384, "fan-out 16 x 1024 neurons");
static_assert(kResN % 4 == 0, "kernels process four neurons per iteration");

// The Stage 2 gate suite on fresh reservoirs. Deterministic and allocation-free.
// Fields (5) bufferIsolationOk / stage1Intact / telemetryOk are left at 0: they
// need an Engine and a snapshot buffer, so the caller fills them in.
//
// Stage A: `windows` and `reproRuns` let the fast-check run a reduced-depth
// version of the same suite (4 windows = 1,000 steps, 2 runs). The defaults are
// the full gate CI runs (40 windows = 10,000 steps, 3 runs).
ReservoirGateReport runReservoirGate(int seed, int windows = 40, int reproRuns = 3);

}  // namespace synapse
