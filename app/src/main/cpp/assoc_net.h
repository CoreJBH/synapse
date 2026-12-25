// Synapse event-driven memory network (v0.8.0).
//
// The layer that remembers. It replaces the dense 160 -> 96 SNN as the thing
// recall() asks, because that layer lost to plain HDC on reworded questions and
// computed all 256 neurons on every timestep whether or not anything had
// arrived (HANDOFF 5v has the before/after numbers).
//
//   input neuron   one per feature of the text: a syllable, a syllable without
//                  its final consonant, a pair of those, the start of a word
//   memory neuron  one per taught sentence (up to kNetMemCap)
//   synapse        exists only between an input that fired while a sentence was
//                  taught and that sentence's memory neuron (one-shot Hebbian)
//
// Two brain-like rules make it better than counting shared letters:
//   * synaptic depression: an input that already drives many memories passes on
//     less to each, and past kNetHabituate it stops transmitting at all;
//   * synaptic scaling: a memory's drive is divided by the total strength of its
//     synapses, so a long sentence does not win by being long.
// Said plainly, this is close to an inverse-document-frequency weighted cosine.
// It is written as spikes and synapses because that is what makes it cheap: a
// cue touches only the inputs that fired and only their existing synapses. No
// clock runs, nothing decays in a loop, and silence costs nothing.
//
// Contract: integers only, no heap after init(), and the result never depends on
// the order of a list, so any CPU gives the same bits.

#pragma once

#include <cstddef>
#include <cstdint>

namespace synapse {

constexpr int kNetMemCap    = 1024;   // memory neurons
constexpr int kNetSynCap    = 65535;  // synapses, index 0 means "none"
constexpr int kNetInputCap  = 32768;  // input neurons (open addressing, power of 2)
constexpr int kNetLabelLen  = 256;    // UTF-8 bytes kept per sentence, with the NUL
constexpr int kNetMaxChars  = 160;    // code points read from one text
constexpr int kNetMaxFeat   = 4 * kNetMaxChars;
constexpr int kNetHabituate = 128;    // fan-out past which an input stops transmitting
constexpr int kNetWeightOne = 64;     // weight of a synapse made by one teach
constexpr int kNetWeightNew = 32;     // weight of a synapse made by a missed question
constexpr int kNetWeightStep = 16;    // what a missed question adds to one that exists
constexpr int kNetWeightMax = 128;

// One text turned into the set of input neurons it makes fire.
struct NetSpikes {
  int      count;
  uint32_t key[kNetMaxFeat];  // distinct, in order of first appearance
};

struct NetRecall {
  int     slot;       // best memory neuron, -1 = nothing fired
  int32_t ppm;        // how much of the cue and the memory agree, 0..1,000,000
  int32_t secondPpm;  // the runner-up
  int32_t events;     // synapses that carried a spike for this cue
};

class AssocNet {
 public:
  void init();

  static void spikesOf(const char* utf8, NetSpikes& out);

  // Form a memory, or strengthen it when the very same sentence is known.
  // Returns the slot, or -1 when the text holds nothing to learn. *grown and
  // *depressed count the synapses made stronger and made weaker.
  int teach(const char* utf8, int32_t* grown, int32_t* depressed);

  // Read-only: no weight, count or order changes.
  NetRecall recall(const char* utf8) const;

  // How strongly a cue must drive the winner to count as remembered. It rises
  // with the number of memories, because the more there are, the closer the best
  // accidental match gets. Fitted on the dev half of the paraphrase benchmark so
  // that about 1 in 20 questions about something never taught gets through.
  int32_t thresholdPpm() const;

  // Learn from a missed question: the inputs of `cue` that should have found this
  // memory get a synapse to it, or a stronger one. The sentence itself, its age and
  // its hits stay as they were. Returns how many synapses changed.
  int reinforce(int slot, const char* cue);

  void forget(int slot);

  int  count() const { return memUsed_; }
  int  synapses() const { return synUsed_; }
  int  inputs() const { return inputUsed_; }
  int  forgotten() const { return forgotten_; }
  bool occupied(int slot) const {
    return slot >= 0 && slot < kNetMemCap && mem_[slot].used != 0;
  }
  const char* label(int slot) const { return occupied(slot) ? mem_[slot].label : ""; }
  int  hits(int slot) const { return occupied(slot) ? mem_[slot].hits : 0; }
  int64_t eventsTotal() const { return eventsTotal_; }

  uint64_t stateHash() const;
  bool     selfCheck() const;  // test only: recompute every cached number

  size_t serializedSize() const;
  size_t serialize(uint8_t* out, size_t cap) const;
  // Reads one block from the front of `in`; *used is its length. On a bad block
  // it returns false and leaves the network empty.
  bool   deserialize(const uint8_t* in, size_t len, size_t* used);

 private:
  struct Input {
    uint32_t key;   // 0 = free
    uint16_t fan;   // live synapses leaving this input
    uint16_t head;  // first of them
  };
  struct Syn {
    uint16_t nextOut;  // next synapse of the same input
    uint16_t nextIn;   // next synapse of the same memory (next free one in the pool)
    uint16_t input;
    uint16_t mem;
    uint16_t w;
  };
  struct Mem {
    int64_t  norm2;     // sum of w^2 * gain over its synapses, kept exact
    int64_t  lastUsed;  // teach clock
    int32_t  hits;
    uint16_t head;
    uint16_t tail;
    uint8_t  used;
    char     label[kNetLabelLen];
  };

  int  findInput(uint32_t key) const;  // -1 = never seen
  int  addInput(uint32_t key);
  bool inputsCrowded(int more) const {
    return inputUsed_ + more > kNetInputCap - kNetInputCap / 8;
  }
  void setFan(int input, int fan);
  bool connect(int input, int slot, int w);
  int  pickVictim() const;
  void rebuildInputs();

  Input   in_[kNetInputCap];
  Syn     syn_[kNetSynCap + 1];
  Mem     mem_[kNetMemCap];
  int32_t memUsed_;
  int32_t synUsed_;
  int32_t inputUsed_;
  int32_t freeSyn_;
  int32_t forgotten_;
  int64_t clock_;
  mutable int64_t eventsTotal_;       // telemetry, not state
  mutable int64_t drive_[kNetMemCap];  // scratch, all zero between calls
};

}  // namespace synapse
