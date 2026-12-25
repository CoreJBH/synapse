// Synapse SNN/HDC core v0.1 — deterministic, allocation-free inference.
//
// This engine is deliberately small and honest. It is NOT a language model.
// Every number it shows is computed here, on the device, offline.
//
// Since v0.8.0 what remembers is the event-driven network in assoc_net.h: teach()
// and recall() touch only the neurons a sentence makes fire. The dense LIF/STDP
// layer and the reservoir below are the Lab's live experiment; they move only when
// somebody calls step(). The HDC store still files every taught sentence, as the
// yardstick the network is measured against, and no longer answers.
//
// Fixed-point contract
// --------------------
//   V_mem, theta  : int32_t, microvolts (uV).  -70 mV == -70000.
//   synapse w     : int16_t, range [-512, 512], 1 LSB == 16 uV of drive.
//   dW            : int16_t delta applied to w.
//   similarity    : int32_t parts-per-million (0..1000000), integer only
//                   (no float anywhere -> bit-identical on every platform).
//
// No malloc/new happens after init(): every buffer is fixed size and lives in
// the Engine object itself.
//
// The binary snapshot layout is shared with Kotlin (SynapseBufferLayout.kt) and
// documented in HANDOFF.md. Change all three together.

#pragma once

#include <cstdint>
#include <cstddef>

#include "assoc_net.h"
#include "hdc_memory.h"
#include "reservoir.h"

namespace synapse {

// ---------------------------------------------------------------- dimensions
constexpr int kNeurons    = 256;   // total neurons
constexpr int kL0         = 160;   // input layer (HDC projection)
constexpr int kL1         = 96;    // assembly layer (learned)
constexpr int kL0Index    = 0;     // L0 occupies [0, 160)
constexpr int kL1Index    = kL0;   // L1 occupies [160, 256)
// kHdcDim, kMaxTokens and the 2-tier capacities live in hdc_memory.h now.
constexpr int kRingCap    = 512;   // spike ring entries kept for display
constexpr int kDwCap      = 256;   // dW delta entries kept for display
constexpr int kMaxMem     = 8;     // memory slots of a v3/v4 blob and of the snapshot
constexpr int kGridN      = 64;    // weight grid is kGridN x kGridN
constexpr int kLabelLen   = 160;   // label bytes in a v3/v4 memory (now kNetLabelLen)
// v4 (0.6.8): the 16 int32 counters stay at the head for layout compatibility,
// followed by four int64 counters {timestep, sequenceId, ltp, ltd}. A v3 blob
// is still accepted and its 32-bit counters are recovered through uint32_t
// (a negative wrap becomes the original positive count).
// v5 (0.8.0): the eight dense memories are gone and the event-driven network
// ("NET1", only as long as what it holds) ends the blob. v3 and v4 blobs load and
// everything they remember is taught to the new network once.
constexpr int kVersion    = 5;     // 5 = event-driven memory network
constexpr int kWideCounterVersion = 4;  // first version with the int64 counters
constexpr int kLegacyVersion = 3;  // oldest blob that still loads
constexpr int kSeedDefault = 42;
// Upper bound of a serialized state blob (~600 KB fixed + at most ~680 KB of
// memory network when all 1,024 memories and 65,535 synapses are in use).
constexpr size_t kSerializedCap = 1572864;

// ------------------------------------------------------------ buffer sections
// Snapshot buffer: one ByteBuffer.allocateDirect(38432) owned by Kotlin.
// All fields little-endian. Write order is guarded by versionCounter (seqlock:
// odd while a write is in progress, even when consistent).
namespace layout {
constexpr int kVersionCounter     = 0;      // int32  seqlock
constexpr int kTimestep           = 4;      // int32  saturated mirror of kTimestep64
constexpr int kSequenceId         = 8;      // int32  saturated mirror of kSequenceId64
constexpr int kDroppedEvents      = 12;     // int32  events lost by the core
constexpr int kSeed               = 16;     // int32
constexpr int kBufferBytes        = 20;     // int32
constexpr int kNeuronCount        = 24;     // int32
constexpr int kSynapseCount       = 28;     // int32
constexpr int kRingCount          = 32;     // int32  valid entries in ring
constexpr int kRingHead           = 36;     // int32  next write slot
constexpr int kLtpCount           = 40;     // int32  saturated mirror of kLtpCount64
constexpr int kLtdCount           = 44;     // int32  saturated mirror of kLtdCount64
constexpr int kMemoryCount        = 48;     // int32  memories stored
constexpr int kLastRecallSerial   = 52;     // int32  memory serial, -1 = none
constexpr int kLastRecallScorePpm = 56;     // int32  0..1000000
constexpr int kFlags              = 60;     // int32  bit0 running, bit1 learning,
                                            //        bit2 stimulus, bit3 teaching

constexpr int kVmem               = 64;     // int32 x 256   uV
constexpr int kTheta              = 1088;   // int32 x 256   uV
constexpr int kSpikeMask          = 2112;   // uint32 x 8    (256 bits)
constexpr int kRing               = 2144;   // 512 x {int32 neuronId, int32 layer,
                                            //        int32 timestep, int32 seq}
constexpr int kRingStride         = 16;
constexpr int kDwTable            = 10336;  // 256 x {int16 pre, int16 post,
                                            //        int16 dW, int16 flags}
constexpr int kDwStride           = 8;
constexpr int kWeightGrid         = 12384;  // int16 x 64 x 64 (sampled w)
constexpr int kMemorySignature    = 20576;  // 8 x uint32[8] reserved, zero since v0.8.0
constexpr int kMemoryScore        = 20832;  // int32 x 8     reserved, zero since v0.8.0
constexpr int kMemoryHdc          = 20864;  // int16 x 8 x 1024 reserved, zero
constexpr int kActivity           = 37248;  // int32 x 256   spikes since reset
constexpr int kTelemetry          = 38272;  // int32 x 8
constexpr int kTelGapSteps        = 38272;
constexpr int kTelRingWraps       = 38276;
constexpr int kTelSaturations     = 38280;
constexpr int kTelWeightClamps    = 38284;
constexpr int kTelStepsRequested  = 38288;
constexpr int kTelLearnOps        = 38292;
constexpr int kTelRecallOps       = 38296;
constexpr int kTelReserved        = 38300;
// Stage 1 HDC 2-tier telemetry, int32 x 12, inside the old reserved padding.
constexpr int kHdcTelemetry       = 38304;
constexpr int kHdcTelWmUsed       = 38304;
constexpr int kHdcTelWmCap        = 38308;
constexpr int kHdcTelLtmUsed      = 38312;
constexpr int kHdcTelLtmCap       = 38316;
constexpr int kHdcTelNovelty      = 38320;  // 1 = last remember allocated a slot
constexpr int kHdcTelLastMaxPpm   = 38324;  // last max cosine over both tiers
constexpr int kHdcTelPromotions   = 38328;
constexpr int kHdcTelEvictions    = 38332;
constexpr int kHdcTelDim          = 38336;
constexpr int kHdcTelRamBytes     = 38340;
constexpr int kHdcTelLastTier     = 38344;  // 0 none, 1 WM, 2 LTM
constexpr int kHdcTelLastTag      = 38348;
// Stage 2 LSM reservoir telemetry, int32 x 12, the last 48 bytes of the buffer.
// Stage 1's block (38304..38352) is never touched by Stage 2.
constexpr int kReservoirTelemetry = 38352;
constexpr int kResTelNeurons      = 38352;
constexpr int kResTelSynapses     = 38356;
constexpr int kResTelActive       = 38360;  // spikes in the last step
constexpr int kResTelMeanRatePpm  = 38364;  // 10,000 .. 200,000 = 1 .. 20 %
constexpr int kResTelRhoPpm       = 38368;  // 880,000 .. 920,000
constexpr int kResTelEiRatioQ8    = 38372;  // 1024 == w_I = -4 * w_E
constexpr int kResTelReadoutPpm   = 38376;  // last order-readout score
constexpr int kResTelOrderClass   = 38380;  // 0/1, -1 = none
constexpr int kResTelArenaBytes   = 38384;  // sizeof(Reservoir)
constexpr int kResTelTotalSteps   = 38388;
constexpr int kResTelSaturations  = 38392;
constexpr int kResTelStepUs       = 38396;  // last reservoir step, microseconds

// v0.6.8: the 64-bit counters, int64 x 4, appended after the reservoir block.
// The int32 header fields above are saturated mirrors so an old reader never
// sees a negative count; Kotlin reads these four.
constexpr int kCounter64          = 38400;
constexpr int kTimestep64         = 38400;  // int64 simulated ms
constexpr int kSequenceId64       = 38408;  // int64 steps since reset
constexpr int kLtpCount64         = 38416;  // int64 cumulative LTP events
constexpr int kLtdCount64         = 38424;  // int64 cumulative LTD events
constexpr int kCounter64Bytes     = 32;

constexpr int kTotalBytes         = 38432;  // == kBufferBytes field
}  // namespace layout

// --------------------------------------------------------------- core types
// xorshift64* — explicit state, so a saved engine resumes the exact stream.
struct Rng {
  uint64_t s;
  void seed(int32_t seed) {
    s = 0x9E3779B97F4A7C15ull ^ (uint64_t)(uint32_t)seed;
    if (s == 0) s = 0x9E3779B97F4A7C15ull;
    for (int i = 0; i < 4; ++i) next();
  }
  uint32_t next() {
    s ^= s >> 12;
    s ^= s << 25;
    s ^= s >> 27;
    return (uint32_t)((s * 2685821657736338717ull) >> 32);
  }
  int32_t range(int32_t n) { return (int32_t)(next() % (uint32_t)n); }
};

struct RingEntry {
  int32_t neuronId;
  int32_t layer;
  int32_t timestep;
  int32_t seq;
};

struct DwEntry {
  int16_t pre;
  int16_t post;
  int16_t delta;
  int16_t flags;  // 1 = LTP, 2 = LTD
};

// One of the eight dense memories of a v3/v4 blob. Read once, when such a blob is
// migrated; nothing writes it any more.
struct LegacyMemory {
  int16_t  hdc[kHdcDim];          // signed accumulation of taught vectors
  int16_t  profile[kL1];          // L1 spike profile seen while teaching
  uint32_t signature[kNeurons / 32];
  int32_t  teachLtp;
  int32_t  teachLtd;
  int32_t  assemblySpikes;
  int32_t  serial;
  int32_t  reserved;
  char     label[kLabelLen];
};

// Result of the Kaya QA gate suite (see runQaGate()).
struct GateReport {
  int      pass;               // 1 when every gate below passes
  int      reproRuns;          // runs compared (3)
  int      reproIdentical;     // runs whose hash matched run 0
  uint64_t reproHash[3];
  int      reproSaturations;   // must be 0
  int      reproInt32Errors;   // must be 0
  int      reproInt16Errors;   // must be 0
  int      stepsRun;           // 10000
  int      stepGaps;           // timesteps skipped (must be 0)
  int      droppedEvents;      // processing drops (must be 0)
  int      ringWraps;          // display-ring overwrites (informational)
  int      overflowDropped;    // dropped counter from the overflow test
  int      overflowBuffer;     // same counter as read back from the snapshot
  int      recallBefore;       // correct recalls out of 10 (<= 1 required)
  int      recallAfter;        // (>= 9 required)
  int      recallAfterReload;  // (>= 9 required)
  int      recallUnrelated;    // false recalls out of 10 (<= 1 required)
  int      recallAblation;     // with learning OFF (<= 1 required)
  int64_t  ltp;
  int64_t  ltd;
  int      memoryCount;
  // ---- Stage 1: LifeHD 2-tier HDC memory (12 ints, mirrored in GateResult)
  int      hdcPass;            // 1 when the HDC gate suite passed
  int      hdcReproIdentical;  // runs whose HDC state hash matched run 0
  int      hdcWmUsed;          // engine end state after teach x3
  int      hdcLtmUsed;
  int      hdcPromotions;
  int      hdcEvictions;
  int      hdcNoveltyOk;       // novel -> new slot, repeat -> same slot
  int      hdcConsolidateOk;   // WM -> LTM after kHdcConsolidateHits
  int      hdcEvictOk;         // LRU eviction in WM and LTM
  int      hdcPersistOk;       // 2-tier state survives serialize/reload
  int      hdcAblationOk;      // learning OFF leaves both tiers frozen
  int      hdcIntegrationOk;   // teach() -> WM, 3rd teach -> LTM, recall() -> query
  int      hdcBoundaryOk;      // 300,781 ppm matches, 298,828 ppm is novel
  int      hdcDotParityOk;     // NEON dot == scalar reference dot
  int      hdcArenaOk;         // occupied slots == used counters after churn
  int      hdcCorruptOk;       // bad magic / truncated / bad checksum rejected cleanly
  // ---- Stage 2: LSM reservoir (mirrored in GateResult)
  int      resPass;
  int      resReproIdentical;  // 3-run state hash agreement (2 required)
  int      resParityOk;        // scalar vs vector kernels, bit-identical
  int      resVectorPathNeon;  // 1 = arm_neon.h body ran
  int      resSteps;           // 10000 required
  int      resMeanRatePpm;
  int      resMinRatePpm;
  int      resMaxRatePpm;
  int      resSilentWindows;
  int      resDropped;
  int      resSaturations;
  int      resOrderSeparated;  // >= 9 of 10 pairs
  int      resOrderPairs;
  int      resRhoPpm;
  int      resRhoVerifyPpm;
  int      resEiRatioQ8;
  int      resDaleOk;
  int      resBufferIsolationOk;
  int      resStage1Intact;
  int      resTelemetryOk;
  int      resArenaBytes;
};

// --------------------------------------------------------------- QA fixture
// The single learned fact and its ten paraphrased cues, plus ten unrelated
// cues. Shared by the C++ gate test, the Lab screen and the docs so that what
// the test proves and what the UI shows are the same experiment.
struct QaCase {
  const char* taught;
  const char* cues[10];
  const char* unrelated[10];
};

const QaCase& qaCase();

// ------------------------------------------------------------------- engine
class Engine {
 public:
  Engine();

  // Reset every arena to the deterministic initial state for `seed`.
  void init(int seed);
  void reset(int seed);

  void setRunning(bool on);
  bool running() const { return running_; }
  void setLearningEnabled(bool on);
  bool learningEnabled() const { return learningEnabled_; }

  // Advance `steps` timesteps. steps == 1 is the UI "+1dt".
  void step(int steps);
  void stepOnce() { step(1); }

  // Text stimulus (drives L0 while it is set). Empty string clears it.
  void setStimulus(const char* utf8);
  void clearStimulus() { hasStimulus_ = false; }

  // Teach one memory in one shot. Teaching the same sentence again strengthens
  // the memory it already has. Returns the memory serial (slot + 1), or -1 when
  // nothing could be learned (learning disabled / nothing but punctuation).
  int teach(const char* utf8);

  // Recall: fire the cue's inputs, return the best match in ppm. Sets
  // lastRecallSerial() (-1 below net().thresholdPpm()) and lastRecallScorePpm().
  // Read-only: no weight, counter or clock of the engine changes.
  int recall(const char* utf8);

  // What the HDC store would have matched. For the gates and the Lab only.
  int hdcProbe(const char* utf8);

  int lastRecallSerial() const { return lastRecallSerial_; }
  int lastRecallScorePpm() const { return lastRecallScore_; }
  int memoryCount() const { return net_.count(); }
  // Strengthen memory `serial` for a question that should have found it. Returns the
  // number of synapses changed; 0 when learning is off or there is no such memory.
  int reinforce(int serial, const char* cue);
  // Let one memory go, for good. The HDC yardstick keeps its copy.
  bool forget(int serial);

  const char* memoryLabel(int slot) const { return net_.label(slot); }
  const AssocNet& net() const { return net_; }
  int lastRecallEvents() const { return lastEvents_; }
  int lastSnnPpm() const { return lastSnnPpm_; }
  int lastHdcPpm() const { return lastHdcPpm_; }
  static int tokenCount(const char* utf8);

  // ------------------------------------------- Stage 1: LifeHD 2-tier HDC
  int hdcWmUsed() const { return hdc_.wmUsed(); }
  int hdcLtmUsed() const { return hdc_.ltmUsed(); }
  int hdcPromotions() const { return hdc_.promotions(); }
  int hdcEvictions() const { return hdc_.evictions(); }
  int hdcLastNovelty() const { return hdc_.lastNovelty(); }
  int hdcLastMaxPpm() const { return hdc_.lastMaxPpm(); }
  int hdcMatchTier() const { return hdc_.lastMatchTier(); }
  int hdcMatchTag() const { return hdc_.lastMatchTag(); }
  int hdcMatchPpm() const { return hdc_.lastMatchPpm(); }
  const char* hdcMatchLabel() const { return hdc_.lastMatchLabel(); }
  static int hdcDim() { return kHdcDim; }
  static int hdcRamBytes() { return (int)sizeof(HdcMemory); }
  const HdcMemory& hdcMemory() const { return hdc_; }

  // --------------------------------------------- Stage 2: LSM reservoir
  const Reservoir& reservoir() const { return reservoir_; }
  Reservoir& reservoir() { return reservoir_; }
  static int reservoirArenaBytes() { return (int)sizeof(Reservoir); }

  int64_t timestep() const { return timestep_; }
  int64_t sequenceId() const { return seqId_; }
  int droppedEvents() const { return dropped_; }
  int ringWraps() const { return ringWraps_; }
  int saturations() const { return saturations_; }
  int stepGaps() const { return stepGaps_; }
  int weightClamps() const { return weightClamps_; }
  int64_t ltpCount() const { return ltp_; }
  int64_t ltdCount() const { return ltd_; }
  int32_t vmem(int n) const { return v_[n]; }
  int32_t theta(int n) const { return theta_[n]; }
  int16_t weight(int pre, int post) const { return w_[(pre * kL1) + post]; }
  uint64_t stateHash() const;

  // Copy the raw state into a Kotlin-owned direct ByteBuffer.
  void writeSnapshot(uint8_t* base) const;

  // Snapshot for persistence (survives process death).
  size_t serializedSize() const;
  size_t serialize(uint8_t* out, size_t cap) const;
  bool deserialize(const uint8_t* in, size_t len);

  // Test-only: force `events` synthetic spike deliveries through the input
  // queue, overflowing it on purpose so droppedEvents can be observed.
  int debugOverflow(int events);

  // Encode text into a bipolar (int8 +-1) hypervector. Deterministic per seed.
  static void encodeText(const char* utf8, int seed, int8_t out[kHdcDim]);

 private:
  void stepInternal(bool allowLearning);
  void stepReservoir();
  void applyStdp(int pre, int post, bool ltp);
  void homeostaticRenormalize();
  void recordDw(int pre, int post, int delta, bool ltp);
  void recordSpike(int neuron, int layer);
  void computeStimulusCurrent(const int8_t* vec);
  void migrate(const LegacyMemory* old, int count, int next);

  // --- state
  int32_t  v_[kNeurons];
  int32_t  theta_[kNeurons];
  int32_t  baseTheta_[kNeurons];
  int32_t  pending_[kNeurons];       // drive accumulated for the next step
  int32_t  stimCurrent_[kL0];        // precomputed L0 drive for the stimulus
  int32_t  l1Bias_[kL1];             // intrinsic excitability of L1 neurons
  int16_t  preTrace_[kNeurons];
  int16_t  postTrace_[kNeurons];
  int16_t  w_[kL0 * kL1];
  uint8_t  refractory_[kNeurons];
  int32_t  act_[kNeurons];

  RingEntry ring_[kRingCap];
  int       ringHead_;
  int       ringCount_;
  uint32_t  ringWraps_;

  DwEntry  dw_[kDwCap];
  int      dwHead_;
  int      dwCount_;

  // What remembers: the event-driven network (~1.2 MB, fixed).
  AssocNet net_;
  int      lastEvents_;

  // Stage 1: LifeHD-style Working + Long-Term HDC store (~389 KB, fixed).
  HdcMemory hdc_;

  // Stage 2: LSM reservoir (~160 KB, fixed). Steps alongside the dense SNN and
  // reads the same encoded hypervector; it never feeds back into other state.
  Reservoir reservoir_;

  int8_t   stimulus_[kHdcDim];
  bool     hasStimulus_;

  Rng      rng_;

  int      seed_;
  // v0.6.8: counters that outlive a phone's runtime are 64-bit and saturate at
  // INT64_MAX instead of wrapping (a 32-bit wrap showed LTP/LTD as negative).
  int64_t  timestep_;
  int64_t  seqId_;
  int32_t  spikeSeq_;
  int      dropped_;
  int      saturations_;
  int      weightClamps_;
  int      driveClamps_;
  int      stepGaps_;
  int      learnOps_;
  int      recallOps_;
  int      stepsRequested_;
  int64_t  ltp_;
  int64_t  ltd_;
  int      lastRecallSerial_;
  int      lastRecallScore_;
  int      lastSnnPpm_;
  int      lastHdcPpm_;
  bool     running_;
  bool     learningEnabled_;
};

// Run the whole Kaya QA gate suite (reproducibility, zero-gap/zero-drop,
// 1-memory learn/recall + ablation) on a fresh engine. ~2-4 s on a phone.
//
// Stage A: `steps` and `reproRuns` let the fast-check run the same suite at a
// reduced depth (1,000 steps, 2 runs) without touching the shipped gate. The
// defaults are the full gate CI runs.
GateReport runQaGate(int seed, int steps = 10000, int reproRuns = 3);

}  // namespace synapse
