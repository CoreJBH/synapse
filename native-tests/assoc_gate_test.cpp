// Synapse event-driven memory network — gate test (standalone, no Android).
//
//   g++ -std=c++17 -O2 -I app/src/main/cpp -o assoc_gate native-tests/assoc_gate_test.cpp
//       app/src/main/cpp/assoc_net.cpp app/src/main/cpp/hdc_memory.cpp app/src/main/cpp/accel.cpp
//
// What has to hold for the network to be allowed to answer:
//   [1] it beats comparing whole HDC vectors on questions it was not tuned on
//   [2] nothing taught earlier is lost while there is room, and what goes first
//       when there is none
//   [3] the work of a cue follows the spikes, and is bounded
//   [4] the newer of two answers wins, and only about the same thing
//   [5] same input, same bits; saved, reloaded, damaged
//   [6] no heap
//   [7] a missed question can be learned without hurting the others, and forgotten
//
// The numbers quoted in HANDOFF 5v come from tools/recall_bench.sh, which uses a
// public paraphrase corpus. This file is the small, self-contained guard.

#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <new>
#include <string>

#include "assoc_net.h"
#include "hdc_memory.h"

using namespace synapse;

static int gFailures = 0;
static long gNews = 0;
void* operator new(size_t n) {
  ++gNews;
  void* p = std::malloc(n ? n : 1);
  if (!p) throw std::bad_alloc();
  return p;
}
void operator delete(void* p) noexcept { std::free(p); }
void operator delete(void* p, size_t) noexcept { std::free(p); }

static void check(bool ok, const char* what) {
  std::printf("  [%s] %s\n", ok ? "PASS" : "FAIL", what);
  if (!ok) ++gFailures;
}
static void checkRange(long got, long lo, long hi, const char* what) {
  const bool ok = got >= lo && got <= hi;
  std::printf("  [%s] %s (got %ld, want %ld..%ld)\n", ok ? "PASS" : "FAIL", what, got, lo, hi);
  if (!ok) ++gFailures;
}

struct Item {
  const char* fact;
  const char* ask[2];
};
// Written before the network existed, to measure the version it replaced.
static const Item kItems[8] = {
    {"대한민국의 수도는 서울이다", {"한국 수도가 어디야", "서울은 어느 나라 수도지"}},
    {"물은 섭씨 100도에서 끓는다", {"물이 끓는 온도는", "물 끓는점이 몇 도야"}},
    {"지구는 태양 주위를 돈다", {"지구는 무엇을 도나", "태양을 도는 행성은"}},
    {"빛은 소리보다 빠르다", {"빛이랑 소리 중 뭐가 빨라", "소리보다 빠른 것은"}},
    {"벌은 꿀을 만든다", {"꿀은 누가 만들어", "벌이 만드는 것은"}},
    {"피카소는 게르니카를 그렸다", {"게르니카는 누가 그렸어", "피카소가 그린 그림은"}},
    {"비트코인은 사토시가 만들었다", {"비트코인 만든 사람은", "사토시가 만든 것은"}},
    {"심장은 피를 온몸으로 보낸다", {"피를 보내는 기관은", "심장이 하는 일은"}},
};
static const char* const kNeverTaught[6] = {"오늘 점심 뭐 먹지", "내일 비가 올까", "축구 경기 언제야",
                                            "컴퓨터가 느려",     "기차표 예매해줘", "운동하기 싫다"};

static AssocNet gNet;
static AssocNet gOther;

static int teach(AssocNet& n, const char* text) { return n.teach(text, nullptr, nullptr); }

// A made-up sentence that shares its frame with every other one.
static void filler(int i, char* out, size_t cap) {
  std::snprintf(out, cap, "%d번 상자의 색은 %d호 물감이다", i, i * 7919 % 10007);
}

static bool answers(const AssocNet& n, const char* cue, const char* want) {
  const NetRecall r = n.recall(cue);
  return r.slot >= 0 && std::strcmp(n.label(r.slot), want) == 0;
}

int main() {
  std::printf("Synapse memory network gates — sizeof %zu B\n", sizeof(AssocNet));
  std::printf("=========================================================\n");

  std::printf("\n[1] against whole-vector HDC, one slot per fact\n");
  {
    gNet.init();
    static int8_t fact[8][kHdcDim];
    for (int i = 0; i < 8; ++i) {
      teach(gNet, kItems[i].fact);
      hdcEncodeText(kItems[i].fact, 42, fact[i]);
    }
    int net = 0, hdc = 0, made = 0;
    for (int i = 0; i < 8; ++i)
      for (const char* ask : kItems[i].ask) {
        if (answers(gNet, ask, kItems[i].fact)) ++net;
        int8_t q[kHdcDim];
        hdcEncodeText(ask, 42, q);
        int best = 0;
        for (int k = 1; k < 8; ++k)
          if (hdcDotI8(q, fact[k], kHdcDim) > hdcDotI8(q, fact[best], kHdcDim)) best = k;
        if (best == i) ++hdc;
      }
    for (const char* t : kNeverTaught)
      if (gNet.recall(t).ppm >= gNet.thresholdPpm()) ++made;
    std::printf("    network %d/16, HDC %d/16, answered %d of 6 things never taught\n", net, hdc, made);
    checkRange(net, hdc, 16, "the network finds at least as many facts as HDC");
    checkRange(net, 14, 16, "and at least 14 of 16");
    checkRange(made, 0, 0, "it claims to know nothing it was not taught");
  }

  std::printf("\n[2] keeping and forgetting\n");
  {
    char text[96];
    gNet.init();
    for (const Item& it : kItems) teach(gNet, it.fact);
    for (int i = 0; i < 900; ++i) {
      filler(i, text, sizeof(text));
      teach(gNet, text);
    }
    int kept = 0;
    for (const Item& it : kItems)
      if (answers(gNet, it.fact, it.fact)) ++kept;
    checkRange(gNet.count(), 908, 908, "908 sentences, 908 memories");
    checkRange(kept, 8, 8, "the first eight are all still there after 900 more");
    checkRange(gNet.forgotten(), 0, 0, "nothing was let go while there was room");
    check(gNet.selfCheck(), "every cached fan-out and norm is exact");
    // Taught twice counts for more than taught once, whatever its age.
    teach(gNet, kItems[0].fact);
    for (int i = 900; i < 1500; ++i) {
      filler(i, text, sizeof(text));
      teach(gNet, text);
    }
    checkRange(gNet.count(), kNetMemCap / 2, kNetMemCap, "full, and still within its bounds");
    check(gNet.forgotten() > 0, "and it made room by letting go");
    check(answers(gNet, kItems[0].fact, kItems[0].fact), "the sentence taught twice stayed");
    check(!answers(gNet, kItems[1].fact, kItems[1].fact), "the oldest taught once went first");
    check(answers(gNet, text, text), "the newest is there");
    check(gNet.selfCheck(), "still exact after all that forgetting");
    while (gNet.count() > 0)
      for (int i = 0; i < kNetMemCap; ++i) gNet.forget(i);
    check(gNet.synapses() == 0 && gNet.selfCheck(), "forgetting everything leaves no synapse behind");
  }

  std::printf("\n[3] work follows the spikes\n");
  {
    char text[96];
    gNet.init();
    checkRange(gNet.recall(kItems[0].fact).events, 0, 0, "an empty network does nothing");
    teach(gNet, kItems[0].fact);
    checkRange(gNet.recall("zzz qqq").events, 0, 0, "a cue with no known input moves nothing");
    checkRange(gNet.recall("").events, 0, 0, "neither does silence");
    int most = 0;
    for (int i = 0; i < 1000; ++i) {
      filler(i, text, sizeof(text));
      teach(gNet, text);
      const NetRecall r = gNet.recall("500번 상자의 색은 뭐야");
      if (r.events > most) most = r.events;
    }
    NetSpikes sp;
    AssocNet::spikesOf("500번 상자의 색은 뭐야", sp);
    std::printf("    %d inputs fired, at most %d synaptic events over 1,000 memories (%d synapses)\n",
                sp.count, most, gNet.synapses());
    checkRange(most, 1, sp.count * kNetHabituate, "never more than inputs x habituation limit");
  }

  std::printf("\n[4] the newer answer\n");
  {
    gNet.init();
    teach(gNet, "회의실은 3층이야");
    teach(gNet, "내 강아지 이름은 콩이야");
    teach(gNet, "피카소는 게르니카를 그렸다");
    teach(gNet, "회의실은 5층이야");
    teach(gNet, "내 강아지 이름은 초코야");
    teach(gNet, "피카소는 스페인 사람이다");
    check(answers(gNet, "회의실 몇 층이야", "회의실은 5층이야"), "3층, later 5층: 5층");
    check(answers(gNet, "강아지 이름이 뭐야?", "내 강아지 이름은 초코야"), "콩이, later 초코: 초코");
    check(answers(gNet, "게르니카는 누가 그렸어", "피카소는 게르니카를 그렸다"),
          "another fact about the same person does not take over");
    teach(gNet, "회의실은 3층이야");
    check(answers(gNet, "회의실 몇 층이야", "회의실은 3층이야"), "said again: back to 3층");
    checkRange(gNet.count(), 6, 6, "and no sentence is stored twice");
  }

  std::printf("\n[5] determinism, saving, damage\n");
  {
    char text[96];
    static uint8_t blob[1 << 20];
    auto script = [&](AssocNet& n) {
      n.init();
      for (const Item& it : kItems) teach(n, it.fact);
      for (int i = 0; i < 1300; ++i) {
        filler(i, text, sizeof(text));
        teach(n, text);
        if (i % 7 == 0) n.forget(i % 911);
      }
    };
    script(gNet);
    script(gOther);
    check(gNet.stateHash() == gOther.stateHash(), "same script, same bits");
    const size_t n = gNet.serialize(blob, sizeof(blob));
    check(n == gNet.serializedSize() && n > 0, "writes exactly what it announced");
    check(gNet.serialize(blob, n - 1) == 0, "refuses a buffer that is too small");
    size_t used = 0;
    gOther.init();
    check(gOther.deserialize(blob, sizeof(blob), &used) && used == n, "reads its own block");
    check(gOther.stateHash() == gNet.stateHash() && gOther.selfCheck(), "bit for bit the same");
    bool same = true;
    for (const Item& it : kItems)
      for (const char* ask : it.ask) {
        const NetRecall a = gNet.recall(ask), b = gOther.recall(ask);
        same = same && a.slot == b.slot && a.ppm == b.ppm && a.events == b.events;
      }
    check(same, "and it answers the same");
    teach(gNet, "저장한 뒤에 배운 말");
    teach(gOther, "저장한 뒤에 배운 말");
    check(gOther.stateHash() == gNet.stateHash(), "and it goes on learning the same");
    check(!gOther.deserialize(blob, n - 1, &used) && gOther.count() == 0, "a cut block: empty, not half");
    blob[0] = 'X';
    check(!gOther.deserialize(blob, n, &used), "a wrong magic is refused");
    blob[0] = 'N';
    // Any single damaged byte is either refused or leaves a network that is sound.
    int unsound = 0;
    for (size_t at = 8; at < n; at += 997) {
      blob[at] ^= 0xFF;
      if (gOther.deserialize(blob, n, &used) && !gOther.selfCheck()) ++unsound;
      blob[at] ^= 0xFF;
    }
    checkRange(unsound, 0, 0, "no damaged byte makes an unsound network");
    gNet.init();
    checkRange(teach(gNet, "?! ..."), -1, -1, "punctuation alone is nothing to learn");
    std::string longText;
    for (int i = 0; i < 300; ++i) longText += "가나다라 ";
    const int slot = teach(gNet, longText.c_str());
    const std::string kept = gNet.label(slot);
    check(slot >= 0 && kept.size() < (size_t)kNetLabelLen && longText.compare(0, kept.size(), kept) == 0,
          "an endless text is cut between two characters");
    checkRange(teach(gNet, longText.c_str()), slot, slot, "and is still recognised as the same");
    teach(gNet, "\xEA\xB0 \xFF\xED\x95\x9C\xEA");
    check(gNet.selfCheck(), "broken UTF-8 does no harm");
  }

  std::printf("\n[6] no heap\n");
  {
    const long before = gNews;
    gNet.init();
    for (const Item& it : kItems) {
      teach(gNet, it.fact);
      gNet.recall(it.ask[0]);
    }
    checkRange(gNews - before, 0, 0, "allocations across init, teach and recall");
  }

  std::printf("\n[7] relearning a missed question, and forgetting\n");
  {
    gNet.init();
    int slot[8];
    for (int i = 0; i < 8; ++i) slot[i] = teach(gNet, kItems[i].fact);
    const char* odd = "겨울철 난방비 줄이는 법 알려줘";  // shares nothing with any fact
    // What the engine would answer: a memory only counts above the threshold.
    auto found = [&](const char* q) {
      const NetRecall r = gNet.recall(q);
      return r.ppm >= gNet.thresholdPpm() ? r.slot : -1;
    };
    check(found(odd) < 0, "a question in entirely other words is missed");
    int rounds = 0;
    while (found(odd) != slot[6] && rounds < 8) {
      if (gNet.reinforce(slot[6], odd) == 0) break;
      ++rounds;
    }
    checkRange(rounds, 1, 4, "strengthening finds it, in rounds");
    check(gNet.selfCheck(), "and the network is sound");
    int lost = 0, invented = 0;
    for (int i = 0; i < 8; ++i) lost += found(kItems[i].fact) != slot[i];
    for (const char* q : kNeverTaught) invented += found(q) >= 0;
    checkRange(lost, 0, 0, "every fact is still found by its own words");
    checkRange(invented, 0, 0, "never-taught questions are still refused");
    // It has a limit: asking the same thing for ever must stop changing anything.
    int more = 0;
    while (gNet.reinforce(slot[6], odd) > 0 && more < 100) ++more;
    checkRange(more, 0, 20, "strengthening stops at its limit");
    check(gNet.reinforce(-1, odd) == 0 && gNet.reinforce(kNetMemCap, odd) == 0 &&
              gNet.reinforce(200, odd) == 0 && gNet.reinforce(slot[0], "?!") == 0,
          "a memory that is not there, or an empty question, changes nothing");

    const size_t n = gNet.serializedSize();
    std::string blob(n, '\0');
    size_t used = 0;
    gNet.serialize(reinterpret_cast<uint8_t*>(&blob[0]), n);
    check(gOther.deserialize(reinterpret_cast<const uint8_t*>(blob.data()), n, &used) &&
              gOther.recall(odd).slot == slot[6],
          "what was relearned survives saving");
    const long before = gNews;
    gNet.reinforce(slot[2], odd);
    checkRange(gNews - before, 0, 0, "allocations in reinforce");
  }

  std::printf("\n=========================================================\n");
  if (gFailures == 0) {
    std::printf("ALL MEMORY NETWORK GATES PASS\n");
    return 0;
  }
  std::printf("%d CHECK(S) FAILED\n", gFailures);
  return 1;
}
