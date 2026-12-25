// Synapse event-driven memory network (implementation). See assoc_net.h.

#include "assoc_net.h"

#include <cstring>

#include "hdc_memory.h"

namespace synapse {
namespace {

uint64_t isqrt64(uint64_t x) {
  if (x == 0) return 0;
  uint64_t g = (uint64_t)1 << ((64 - __builtin_clzll(x) + 1) / 2);
  for (;;) {
    const uint64_t n = (g + x / g) >> 1;
    if (n >= g) return g;
    g = n;
  }
}

// log2 in Q16, integer only.
int32_t log2Q16(uint32_t x) {
  int top = 31 - __builtin_clz(x);
  int32_t r = top << 16;
  uint64_t m = ((uint64_t)x << 31) >> top;  // [1, 2) in Q31
  for (int bit = 15; bit >= 0; --bit) {
    m = (m * m) >> 31;
    if (m >= ((uint64_t)1 << 32)) {
      m >>= 1;
      r |= 1 << bit;
    }
  }
  return r;
}

// Synaptic depression: the gain (squared, Q8) of an input that drives `fan`
// memories. log2(1 + (kNetMemCap + 1) / (fan + 0.5))^2. The capacity stands in
// for the number of memories, so one teach changes only the inputs that fired.
// Past kNetHabituate the input is habituated: it says almost nothing about which
// memory is meant, so it stops transmitting. That bounds the work of a cue (about
// 1,400 synaptic events measured, at 250 memories and at 1,000) and costs no
// accuracy on the paraphrase benchmark.
struct GainTable {
  int32_t g[kNetMemCap + 1];
  GainTable() {
    for (int fan = 0; fan <= kNetMemCap; ++fan) {
      const uint32_t den = (uint32_t)(2 * fan + 1);
      const int64_t l = log2Q16(den + 2u * (kNetMemCap + 1)) - log2Q16(den);
      g[fan] = fan > kNetHabituate ? 0 : (int32_t)((l * l) >> 24);
    }
  }
};
const GainTable& gains() {
  static const GainTable t;
  return t;
}

bool isSpace(uint32_t c) {
  return c == ' ' || (c >= 9 && c <= 13) || c == 0xA0 || c == 0x3000;
}

// Marks that carry no meaning for a match: "이름이 뭐야?" and "이름이 뭐야" fire
// the same inputs.
bool isMark(uint32_t c) {
  if (c < 0x80)
    return !((c >= '0' && c <= '9') || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z'));
  return (c >= 0xA1 && c <= 0xBF) || (c >= 0x2000 && c <= 0x206F) ||
         (c >= 0x3001 && c <= 0x303F) || (c >= 0xFF01 && c <= 0xFF0F) ||
         (c >= 0xFF1A && c <= 0xFF20) || (c >= 0xFE00 && c <= 0xFE0F);
}

// A Hangul syllable without its final consonant, so 켜 / 켠 / 켤 share an input.
uint32_t openSyllable(uint32_t c) {
  return (c >= 0xAC00 && c < 0xAC00 + 11172) ? 0x110000u + (c - 0xAC00) / 28 : c;
}

uint32_t featureKey(uint32_t kind, uint32_t a, uint32_t b) {
  const uint64_t h = hdcMix64(((uint64_t)kind << 60) ^ ((uint64_t)a << 28) ^ b);
  const uint32_t k = (uint32_t)(h >> 16);
  return k ? k : 1u;
}

// UTF-8 decode that keeps white space, because word starts matter here.
int decode(const char* s, uint32_t* out, int cap) {
  if (!s) return 0;
  const unsigned char* p = (const unsigned char*)s;
  int n = 0;
  while (*p && n < cap) {
    uint32_t c;
    int extra;
    if (*p < 0x80) { c = *p; extra = 0; }
    else if ((*p & 0xE0) == 0xC0) { c = *p & 0x1F; extra = 1; }
    else if ((*p & 0xF0) == 0xE0) { c = *p & 0x0F; extra = 2; }
    else if ((*p & 0xF8) == 0xF0) { c = *p & 0x07; extra = 3; }
    else { ++p; continue; }
    ++p;
    int i = 0;
    for (; i < extra && (*p & 0xC0) == 0x80; ++i) c = (c << 6) | (*p++ & 0x3F);
    if (i < extra) continue;  // cut in the middle of a character: drop it
    out[n++] = (c >= 'A' && c <= 'Z') ? c + 32 : c;
  }
  return n;
}

// Longest prefix that fits and does not split a character.
int clipUtf8(const char* s, int cap) {
  int n = 0;
  while (s[n] && n < cap) ++n;
  if (!s[n]) return n;
  while (n > 0 && ((unsigned char)s[n] & 0xC0) == 0x80) --n;
  return n;
}

// What a sentence is about: its bytes up to and including the first topic or
// subject particle ("회의실은", "내 강아지 이름은", "私の犬は", "my dog's name is").
// 0 when it has none.
int subjectBytes(const char* s) {
  static const char* const kEnds[] = {"은 ", "는 ", "이 ", "가 ", " is ", " are ", "は"};
  for (int i = 1; s[i]; ++i)
    for (const char* e : kEnds) {
      const size_t n = std::strlen(e);
      if (std::strncmp(s + i, e, n) == 0) return i + (int)n;
    }
  return 0;
}

}  // namespace

void AssocNet::spikesOf(const char* utf8, NetSpikes& out) {
  out.count = 0;
  uint32_t cp[kNetMaxChars];
  const int n = decode(utf8, cp, kNetMaxChars);
  // A small open-addressed set, so a text of any length is de-duplicated in
  // one pass.
  constexpr int kSet = 2048;
  uint32_t seen[kSet];
  std::memset(seen, 0, sizeof(seen));
  auto fire = [&](uint32_t key) {
    uint32_t i = key & (kSet - 1);
    while (seen[i]) {
      if (seen[i] == key) return;
      i = (i + 1) & (kSet - 1);
    }
    seen[i] = key;
    out.key[out.count++] = key;
  };
  uint32_t prev = 0;       // previous open syllable
  uint32_t wordFirst = 0;  // first syllable of a word still waiting for its second
  bool atStart = true;
  for (int i = 0; i < n; ++i) {
    const uint32_t c = cp[i];
    if (isSpace(c)) {
      if (wordFirst) fire(featureKey(4, wordFirst, 0));
      wordFirst = 0;
      atStart = true;
      continue;
    }
    if (isMark(c)) continue;
    const uint32_t open = openSyllable(c);
    fire(featureKey(1, c, 0));
    fire(featureKey(2, open, 0));
    if (prev) fire(featureKey(3, prev, open));
    prev = open;
    if (atStart) {
      wordFirst = c;
      atStart = false;
    } else if (wordFirst) {
      fire(featureKey(4, wordFirst, c));
      wordFirst = 0;
    }
  }
  if (wordFirst) fire(featureKey(4, wordFirst, 0));
}

void AssocNet::init() {
  std::memset(this, 0, sizeof(*this));
  for (int i = 1; i < kNetSynCap; ++i) syn_[i].nextIn = (uint16_t)(i + 1);
  freeSyn_ = 1;
}

int AssocNet::findInput(uint32_t key) const {
  uint32_t i = key & (kNetInputCap - 1);
  while (in_[i].key) {
    if (in_[i].key == key) return (int)i;
    i = (i + 1) & (kNetInputCap - 1);
  }
  return -1;
}

int AssocNet::addInput(uint32_t key) {
  uint32_t i = key & (kNetInputCap - 1);
  while (in_[i].key) {
    if (in_[i].key == key) return (int)i;
    i = (i + 1) & (kNetInputCap - 1);
  }
  in_[i].key = key;
  ++inputUsed_;
  return (int)i;
}

// The input's gain depends on its fan-out, so the memories it drives get their
// scaling corrected here. Only its own synapses are visited.
void AssocNet::setFan(int input, int fan) {
  const int64_t d = (int64_t)gains().g[fan] - gains().g[in_[input].fan];
  for (int s = d ? in_[input].head : 0; s; s = syn_[s].nextOut)
    mem_[syn_[s].mem].norm2 += (int64_t)syn_[s].w * syn_[s].w * d;
  in_[input].fan = (uint16_t)fan;
}

bool AssocNet::connect(int input, int slot, int w) {
  if (!freeSyn_) return false;
  const int s = freeSyn_;
  freeSyn_ = syn_[s].nextIn;
  setFan(input, in_[input].fan + 1);
  Syn& y = syn_[s];
  y.input = (uint16_t)input;
  y.mem = (uint16_t)slot;
  y.w = (uint16_t)w;
  y.nextOut = in_[input].head;
  y.nextIn = 0;
  in_[input].head = (uint16_t)s;
  Mem& m = mem_[slot];
  if (m.tail) syn_[m.tail].nextIn = (uint16_t)s;
  else m.head = (uint16_t)s;
  m.tail = (uint16_t)s;
  m.norm2 += (int64_t)w * w * gains().g[in_[input].fan];
  ++synUsed_;
  return true;
}

void AssocNet::forget(int slot) {
  if (!occupied(slot)) return;
  Mem& m = mem_[slot];
  for (int s = m.head; s;) {
    const int next = syn_[s].nextIn;
    const int input = syn_[s].input;
    uint16_t* link = &in_[input].head;
    while (*link != s) link = &syn_[*link].nextOut;
    *link = syn_[s].nextOut;
    setFan(input, in_[input].fan - 1);
    std::memset(&syn_[s], 0, sizeof(Syn));
    syn_[s].nextIn = (uint16_t)freeSyn_;
    freeSyn_ = s;
    --synUsed_;
    s = next;
  }
  std::memset(&m, 0, sizeof(m));
  --memUsed_;
}

// Full: let go of the sentence that was taught the fewest times, the oldest
// first among those.
int AssocNet::pickVictim() const {
  int best = -1;
  for (int i = 0; i < kNetMemCap; ++i) {
    if (!mem_[i].used) continue;
    if (best < 0 || mem_[i].hits < mem_[best].hits ||
        (mem_[i].hits == mem_[best].hits && mem_[i].lastUsed < mem_[best].lastUsed))
      best = i;
  }
  return best;
}

// Inputs whose last synapse is gone keep their place in the table until it gets
// crowded; then the table is built again from the live synapses.
void AssocNet::rebuildInputs() {
  static_assert(sizeof(Input) == 8, "Input is one packed record");
  // Keys are needed after the table is cleared; park each in its synapse.
  for (int i = 0; i < kNetInputCap; ++i) {
    const uint32_t key = in_[i].key;
    for (int s = in_[i].head; s;) {
      const int next = syn_[s].nextOut;
      syn_[s].nextOut = (uint16_t)(key >> 16);
      syn_[s].input = (uint16_t)key;
      s = next;
    }
  }
  std::memset(in_, 0, sizeof(in_));
  inputUsed_ = 0;
  for (int slot = 0; slot < kNetMemCap; ++slot) {
    if (!mem_[slot].used) continue;
    for (int s = mem_[slot].head; s; s = syn_[s].nextIn) {
      const int input = addInput(((uint32_t)syn_[s].nextOut << 16) | syn_[s].input);
      syn_[s].input = (uint16_t)input;
      syn_[s].nextOut = in_[input].head;
      in_[input].head = (uint16_t)s;
      ++in_[input].fan;  // fan-outs end where they were, so norm2 stays right
    }
  }
}

int AssocNet::teach(const char* utf8, int32_t* grown, int32_t* depressed) {
  if (grown) *grown = 0;
  if (depressed) *depressed = 0;
  if (!utf8) return -1;
  // Learn exactly what is kept: a saved network is rebuilt from its synapses,
  // and a sentence longer than its label could never be quoted whole anyway.
  char label[kNetLabelLen];
  const int len = clipUtf8(utf8, kNetLabelLen - 1);
  std::memset(label, 0, sizeof(label));
  std::memcpy(label, utf8, (size_t)len);
  NetSpikes sp;
  spikesOf(label, sp);
  if (sp.count == 0) return -1;
  ++clock_;

  // The very same sentence again: strengthen it instead of storing it twice.
  // Only memories that share its first input can be it.
  const int first = findInput(sp.key[0]);
  for (int s = first < 0 ? 0 : in_[first].head; s; s = syn_[s].nextOut) {
    Mem& m = mem_[syn_[s].mem];
    if (std::strcmp(m.label, label) != 0) continue;
    if (m.hits < INT32_MAX) ++m.hits;
    m.lastUsed = clock_;
    return syn_[s].mem;
  }

  while (memUsed_ >= kNetMemCap || synUsed_ + sp.count > kNetSynCap) {
    forget(pickVictim());
    ++forgotten_;
  }
  if (inputsCrowded(sp.count)) rebuildInputs();
  while (inputsCrowded(sp.count)) {
    forget(pickVictim());
    ++forgotten_;
    rebuildInputs();
  }

  int slot = 0;
  while (mem_[slot].used) ++slot;
  Mem& m = mem_[slot];
  m.used = 1;
  m.hits = 1;
  m.lastUsed = clock_;
  std::memcpy(m.label, label, sizeof(label));
  ++memUsed_;
  for (int i = 0; i < sp.count; ++i) {
    const int input = addInput(sp.key[i]);
    if (depressed) *depressed += in_[input].fan;
    connect(input, slot, kNetWeightOne);
    if (grown) ++*grown;
  }
  return slot;
}

int AssocNet::reinforce(int slot, const char* cue) {
  if (!occupied(slot) || !cue) return 0;
  NetSpikes sp;
  spikesOf(cue, sp);
  if (inputsCrowded(sp.count)) rebuildInputs();
  if (sp.count == 0 || inputsCrowded(sp.count)) return 0;
  int changed = 0;
  for (int i = 0; i < sp.count; ++i) {
    const int input = addInput(sp.key[i]);
    const int32_t gain = gains().g[in_[input].fan];
    int s = in_[input].head;
    while (s && syn_[s].mem != slot) s = syn_[s].nextOut;
    if (s) {
      const int64_t w = syn_[s].w;
      const int64_t to = w + kNetWeightStep < kNetWeightMax ? w + kNetWeightStep : kNetWeightMax;
      if (to == w) continue;
      mem_[slot].norm2 += (to * to - w * w) * gain;
      syn_[s].w = (uint16_t)to;
      ++changed;
    } else if (in_[input].fan < kNetHabituate) {
      // An input that already drives this many memories would fall silent.
      if (!connect(input, slot, kNetWeightNew)) break;
      ++changed;
    }
  }
  if (changed > 0) ++clock_;
  return changed;
}

NetRecall AssocNet::recall(const char* utf8) const {
  NetRecall r{-1, 0, 0, 0};
  NetSpikes sp;
  spikesOf(utf8, sp);
  if (sp.count == 0 || memUsed_ == 0) return r;
  const int32_t* g = gains().g;
  uint16_t touched[kNetMemCap];
  int nTouched = 0;
  int64_t cue2 = 0;
  for (int i = 0; i < sp.count; ++i) {
    const int input = findInput(sp.key[i]);
    const int64_t gain = g[input < 0 ? 0 : in_[input].fan];
    cue2 += gain;
    if (input < 0 || gain == 0) continue;  // unknown, or habituated
    for (int s = in_[input].head; s; s = syn_[s].nextOut) {
      const int m = syn_[s].mem;
      if (drive_[m] == 0) touched[nTouched++] = (uint16_t)m;
      drive_[m] += gain * syn_[s].w;
      ++r.events;
    }
  }
  eventsTotal_ += r.events;
  int32_t scores[kNetMemCap];
  for (int i = 0; i < nTouched; ++i) {
    const int m = touched[i];
    const uint64_t den = isqrt64((uint64_t)mem_[m].norm2 * (uint64_t)cue2);
    int32_t ppm = den ? (int32_t)((drive_[m] * 1000000) / (int64_t)den) : 0;
    if (ppm > 1000000) ppm = 1000000;
    drive_[m] = 0;
    scores[i] = ppm;
    // A tie goes to what was taught last: the newer word is the one that holds.
    const bool wins = r.slot < 0 || ppm > r.ppm ||
                      (ppm == r.ppm && mem_[m].lastUsed > mem_[r.slot].lastUsed);
    if (wins) {
      r.secondPpm = r.slot < 0 ? 0 : r.ppm;
      r.slot = m;
      r.ppm = ppm;
    } else if (ppm > r.secondPpm) {
      r.secondPpm = ppm;
    }
  }
  // "회의실은 3층이야", later "회의실은 5층이야": both fit the question almost
  // equally well, and the newer one is what holds now. Only a sentence about the
  // same thing, and only one that fits nearly as well, may take over.
  if (r.slot >= 0) {
    const char* best = mem_[r.slot].label;
    const int subject = subjectBytes(best);
    if (subject > 0) {
      const int32_t near = (int32_t)((int64_t)r.ppm * 88 / 100);
      int newest = r.slot;
      for (int i = 0; i < nTouched; ++i) {
        const int m = touched[i];
        if (scores[i] >= near && mem_[m].lastUsed > mem_[newest].lastUsed &&
            std::strncmp(mem_[m].label, best, (size_t)subject) == 0) {
          newest = m;
          r.ppm = scores[i];
        }
      }
      r.slot = newest;
    }
  }
  return r;
}

int32_t AssocNet::thresholdPpm() const {
  constexpr int32_t kFloor = 300000, kBase = 120000, kPerDoubling = 42000;
  if (memUsed_ < 2) return kFloor;
  const int32_t t =
      kBase + (int32_t)(((int64_t)kPerDoubling * log2Q16((uint32_t)memUsed_)) >> 16);
  return t > kFloor ? t : kFloor;
}

uint64_t AssocNet::stateHash() const {
  uint64_t h = 1469598103934665603ull;
  auto add = [&](const void* p, size_t n) {
    const uint8_t* b = (const uint8_t*)p;
    for (size_t i = 0; i < n; ++i) {
      h ^= b[i];
      h *= 1099511628211ull;
    }
  };
  add(&clock_, sizeof(clock_));
  for (int i = 0; i < kNetMemCap; ++i) {
    const Mem& m = mem_[i];
    if (!m.used) continue;
    add(&i, sizeof(i));
    add(&m.norm2, sizeof(m.norm2));
    add(&m.lastUsed, sizeof(m.lastUsed));
    add(&m.hits, sizeof(m.hits));
    add(m.label, sizeof(m.label));
    for (int s = m.head; s; s = syn_[s].nextIn) {
      add(&in_[syn_[s].input].key, 4);
      add(&syn_[s].w, 2);
    }
  }
  return h;
}

bool AssocNet::selfCheck() const {
  int mems = 0, syns = 0;
  for (int i = 0; i < kNetMemCap; ++i) {
    if (!mem_[i].used) continue;
    ++mems;
    int64_t n2 = 0;
    for (int s = mem_[i].head; s; s = syn_[s].nextIn) {
      if (syn_[s].mem != i) return false;
      n2 += (int64_t)syn_[s].w * syn_[s].w * gains().g[in_[syn_[s].input].fan];
      ++syns;
    }
    if (n2 != mem_[i].norm2) return false;
  }
  int out = 0, inputs = 0;
  for (int i = 0; i < kNetInputCap; ++i) {
    if (in_[i].key) ++inputs;
    int fan = 0;
    for (int s = in_[i].head; s; s = syn_[s].nextOut) {
      if (syn_[s].input != i) return false;
      ++fan;
    }
    if (fan != in_[i].fan) return false;
    out += fan;
  }
  int freeCount = 0;
  for (int s = freeSyn_; s; s = syn_[s].nextIn) ++freeCount;
  return mems == memUsed_ && syns == synUsed_ && out == synUsed_ && inputs == inputUsed_ &&
         freeCount + synUsed_ == kNetSynCap;
}

// Block: "NET1" | int32 bytes | int32 memories | int32 forgotten | int64 clock,
// then per memory: u16 slot | u16 labelBytes | u16 synapses | u16 0 | int32 hits |
// int64 lastUsed | label | synapses x {u32 key, u16 w}. Only what is in use is
// written; fan-outs and norms are recomputed on load.
namespace {
constexpr size_t kNetHeader = 24;
constexpr size_t kNetMemHeader = 20;
constexpr size_t kNetSynBytes = 6;
}  // namespace

size_t AssocNet::serializedSize() const {
  size_t n = kNetHeader + (size_t)memUsed_ * kNetMemHeader + (size_t)synUsed_ * kNetSynBytes;
  for (int i = 0; i < kNetMemCap; ++i)
    if (mem_[i].used) n += std::strlen(mem_[i].label);
  return n;
}

size_t AssocNet::serialize(uint8_t* out, size_t cap) const {
  const size_t need = serializedSize();
  if (!out || cap < need) return 0;
  uint8_t* p = out;
  auto put = [&](const void* v, size_t n) {
    std::memcpy(p, v, n);
    p += n;
  };
  const int32_t bytes = (int32_t)need;
  put("NET1", 4);
  put(&bytes, 4);
  put(&memUsed_, 4);
  put(&forgotten_, 4);
  put(&clock_, 8);
  for (int i = 0; i < kNetMemCap; ++i) {
    const Mem& m = mem_[i];
    if (!m.used) continue;
    uint16_t head[4] = {(uint16_t)i, (uint16_t)std::strlen(m.label), 0, 0};
    for (int s = m.head; s; s = syn_[s].nextIn) ++head[2];
    put(head, 8);
    put(&m.hits, 4);
    put(&m.lastUsed, 8);
    put(m.label, head[1]);
    for (int s = m.head; s; s = syn_[s].nextIn) {
      put(&in_[syn_[s].input].key, 4);
      put(&syn_[s].w, 2);
    }
  }
  return need;
}

bool AssocNet::deserialize(const uint8_t* in, size_t len, size_t* used) {
  init();
  if (!in || len < kNetHeader || std::memcmp(in, "NET1", 4) != 0) return false;
  int32_t bytes = 0, mems = 0;
  std::memcpy(&bytes, in + 4, 4);
  std::memcpy(&mems, in + 8, 4);
  if (bytes < (int32_t)kNetHeader || (size_t)bytes > len || mems < 0 || mems > kNetMemCap)
    return false;
  const uint8_t* p = in + kNetHeader;
  const uint8_t* end = in + bytes;
  auto fail = [&] {
    init();
    return false;
  };
  for (int k = 0; k < mems; ++k) {
    if ((size_t)(end - p) < kNetMemHeader) return fail();
    uint16_t head[4];
    int32_t hits;
    int64_t last;
    std::memcpy(head, p, 8);
    std::memcpy(&hits, p + 8, 4);
    std::memcpy(&last, p + 12, 8);
    p += kNetMemHeader;
    const int slot = head[0];
    if (slot >= kNetMemCap || mem_[slot].used || head[1] == 0 || head[1] >= kNetLabelLen ||
        hits < 1 || last < 0 || (size_t)(end - p) < head[1] + head[2] * kNetSynBytes ||
        synUsed_ + head[2] > kNetSynCap)
      return fail();
    Mem& m = mem_[slot];
    m.used = 1;
    m.hits = hits;
    m.lastUsed = last;
    std::memcpy(m.label, p, head[1]);
    if (std::strlen(m.label) != head[1]) return fail();
    p += head[1];
    ++memUsed_;
    for (int s = 0; s < head[2]; ++s) {
      uint32_t key;
      uint16_t w;
      std::memcpy(&key, p, 4);
      std::memcpy(&w, p + 4, 2);
      p += kNetSynBytes;
      if (key == 0 || w == 0 || inputUsed_ >= kNetInputCap - 1) return fail();
      const int input = addInput(key);
      // The same pair twice would count one spike double; a writer never does it.
      if (in_[input].head && syn_[in_[input].head].mem == slot) return fail();
      connect(input, slot, w);
    }
  }
  if (p != end) return fail();
  std::memcpy(&forgotten_, in + 12, 4);
  std::memcpy(&clock_, in + 16, 8);
  if (forgotten_ < 0 || clock_ < 0) return fail();
  if (used) *used = (size_t)bytes;
  return true;
}

}  // namespace synapse
