// How well does the memory answer questions it has not seen? (not a gate)
//
// Reads a TSV with one group of paraphrases per line. The first column is taught,
// the others are asked. The same number of groups is held back, so the bench also
// counts how often the engine claims to know something it was never told.
//
//   ./tools/recall_bench.sh groups.tsv [--quiz K] [N ...]
//
// --quiz K: before asking, every memory is quizzed with its first K paraphrases and
// what it misses or barely finds is relearned (Engine::reinforce), as the app does while it rests.
// Only the paraphrases after the third are asked then, so K = 0..3 compare.
//
// Three answers to every question:
//   network     what the app says: Engine::recall(), including its threshold
//   HDC store   the two-tier store, which merges sentences that look alike
//   HDC, exact  one vector per sentence, nothing merged: the bar to beat

#include <algorithm>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fstream>
#include <memory>
#include <string>
#include <vector>

#include "snn_core.h"

using namespace synapse;
using Group = std::vector<std::string>;
using Clock = std::chrono::steady_clock;

static double usSince(Clock::time_point t) {
  return std::chrono::duration<double, std::micro>(Clock::now() - t).count();
}

int main(int argc, char** argv) {
  if (argc < 2) {
    std::printf("usage: recall_bench groups.tsv [N ...]\n");
    return 2;
  }
  std::vector<Group> g;
  std::ifstream f(argv[1]);
  for (std::string line; std::getline(f, line);) {
    Group row;
    for (size_t a = 0; a <= line.size();) {
      const size_t b = std::min(line.find('\t', a), line.size());
      if (b > a) row.push_back(line.substr(a, b - a));
      a = b + 1;
    }
    if (row.size() >= 2) g.push_back(row);
  }
  std::vector<int> sizes;
  int quiz = -1;
  for (int i = 2; i < argc; ++i) {
    if (std::strcmp(argv[i], "--quiz") == 0 && i + 1 < argc) quiz = std::atoi(argv[++i]);
    else sizes.push_back(std::atoi(argv[i]));
  }
  const size_t firstAsked = quiz < 0 ? 1 : 4;
  long quizzed = 0, missed = 0;
  if (sizes.empty()) sizes = {8, 32, 64, 128, 250};

  std::printf("%5s %6s | %-31s | %9s %9s | %8s %8s %7s\n", "facts", "asked",
              "network: right  oldest  invented", "HDC store", "HDC exact", "teach us", "ask us",
              "events");
  auto e = std::make_unique<Engine>();
  for (const int n : sizes) {
    const int runs = std::max(1, std::min(6, (int)g.size() / (2 * n)));
    long asked = 0, right = 0, oldAsked = 0, oldRight = 0, unknown = 0, invented = 0;
    long store = 0, exact = 0, taught = 0, events = 0;
    double usTeach = 0, usAsk = 0;
    for (int run = 0; run < runs; ++run) {
      const int at = run * 2 * n;
      if (at + 2 * n > (int)g.size()) break;
      e->init(kSeedDefault);
      std::vector<std::vector<int8_t>> hv((size_t)n, std::vector<int8_t>(kHdcDim));
      for (int i = 0; i < n; ++i) {
        const auto t = Clock::now();
        e->teach(g[at + i][0].c_str());
        usTeach += usSince(t);
        ++taught;
        Engine::encodeText(g[at + i][0].c_str(), kSeedDefault, hv[i].data());
      }
      for (int k = 1; k <= quiz; ++k)
        for (int i = 0; i < n; ++i) {
          if ((size_t)k >= g[at + i].size()) continue;
          // Teaching distinct sentences fills the slots in order.
          const char* cue = g[at + i][(size_t)k].c_str();
          e->recall(cue);
          ++quizzed;
          if (e->lastRecallSerial() == i + 1 &&
              e->lastRecallScorePpm() >= (int)((int64_t)e->net().thresholdPpm() * 5 / 4))
            continue;
          ++missed;
          e->reinforce(i + 1, cue);
        }
      for (int i = 0; i < 2 * n; ++i) {
        for (size_t k = firstAsked; k < g[at + i].size(); ++k) {
          const char* cue = g[at + i][k].c_str();
          const auto t = Clock::now();
          e->recall(cue);
          usAsk += usSince(t);
          events += e->lastRecallEvents();
          const int serial = e->lastRecallSerial();
          if (i >= n) {
            ++unknown;
            if (serial > 0) ++invented;
            continue;
          }
          const std::string& fact = g[at + i][0];
          const bool ok = serial > 0 && fact.compare(0, kNetLabelLen - 1, e->memoryLabel(serial - 1)) == 0;
          ++asked;
          right += ok;
          if (i < std::max(1, n / 4)) {
            ++oldAsked;
            oldRight += ok;
          }
          e->hdcProbe(cue);
          store += fact.compare(0, std::strlen(e->hdcMatchLabel()), e->hdcMatchLabel()) == 0;
          int8_t q[kHdcDim];
          Engine::encodeText(cue, kSeedDefault, q);
          int best = 0, bestDot = INT32_MIN;
          for (int j = 0; j < n; ++j) {
            const int d = hdcDotI8(q, hv[j].data(), kHdcDim);
            if (d > bestDot) bestDot = d, best = j;
          }
          exact += best == i;
        }
      }
    }
    if (!asked) continue;
    auto pct = [](long a, long b) { return b ? 100.0 * (double)a / (double)b : 0.0; };
    std::printf("%5d %6ld |       %7.1f%% %7.1f%% %7.1f%% | %8.1f%% %8.1f%% | %8.1f %8.1f %7.0f\n", n,
                asked, pct(right, asked), pct(oldRight, oldAsked), pct(invented, unknown),
                pct(store, asked), pct(exact, asked), usTeach / (double)taught,
                usAsk / (double)(asked + unknown), (double)events / (double)(asked + unknown));
  }
  if (quiz > 0) std::printf("\nquiz: %ld questions, %ld missed and relearned\n", quizzed, missed);
  std::printf(
      "\nright: accepted and correct. HDC columns: best match, no threshold, so they are flattered.\n");
  return 0;
}
