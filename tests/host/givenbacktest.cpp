// SPDX-License-Identifier: GPL-3.0-or-later

// Host test of which ranges given back Linux is told of (kernel/given_back.h).
//   scripts/test-host.sh
#include <cstdint>
#include <cstdio>
#include <set>
#include <thread>

#include "../../kernel/given_back.h"

namespace {

using idroid::GivenBack;
int failures;

void check(bool ok, const char* what) {
  printf("%s %s\n", ok ? "ok" : "FAIL", what);
  if (!ok) ++failures;
}

constexpr uint64_t kBlock = 16 * 1024, kAt = 0x105abc000, kMs = 1000000, kStart = 5000 * kMs;

}  // namespace

int main() {
  GivenBack given;
  check(given.tell(kAt, kBlock, kStart), "a range's first is told");
  check(!given.tell(kAt, kBlock, kStart + 1) && !given.tell(kAt, kBlock, kStart + 400 * kMs),
        "the same again is not, for a while");
  check(given.tell(kAt, kBlock, kStart + 500 * kMs),
        "after the time from the one told, not from the last, it is");
  check(!given.tell(kAt, kBlock, kStart + 501 * kMs), "and then not for as long again");

  check(given.tell(kAt, kBlock / 2, kStart + 502 * kMs), "a shorter range from the same address is another");
  check(given.tell(kAt + 4096, kBlock, kStart + 502 * kMs), "so is one that begins a page on");

  uint64_t now = kStart + 2000 * kMs;
  int told = 0;
  for (int turn = 0; turn < 10; ++turn)
    for (uint64_t i = 0; i < 80; ++i) told += given.tell(kAt + i * kBlock, kBlock, now += 1000);
  check(told == 80, "eighty blocks in turn are told once each");

  const auto at = [](uint64_t i) { return kAt + i * (1ull << 30); };  // ranges of one set
  constexpr uint32_t kWays = GivenBack::kWays;
  {
    GivenBack set;
    bool first = true, again = false;
    for (uint32_t i = 0; i < kWays; ++i) first &= set.tell(at(i), kBlock, kStart + i);
    for (uint32_t i = 1; i < kWays; ++i) again |= set.tell(at(i), kBlock, kStart + 10);
    check(first && !again, "a set keeps as many ranges as it has slots");
    check(set.tell(at(kWays), kBlock, kStart + 11) && !set.tell(at(kWays), kBlock, kStart + 12),
          "one more takes the slot of the one that was not left out");
    check(set.tell(at(0), kBlock, kStart + 13) && set.tell(at(0), kBlock, kStart + 14),
          "where all were left out, another is told each time");
    check(set.tell(at(1), kBlock, kStart + 501 * kMs) && set.tell(at(0), kBlock, kStart + 502 * kMs) &&
              !set.tell(at(0), kBlock, kStart + 503 * kMs),
          "until one of them is told again");
  }
  {
    // Ten thousand blocks, each given back twice and never again.
    GivenBack churn;
    std::set<uint64_t> left;
    for (uint64_t i = 0; i < 10000; ++i)
      for (int twice = 0; twice < 2; ++twice)
        if (!churn.tell(kAt + i * kBlock, kBlock, kStart + i * kMs + twice)) left.insert(i);
    check(!left.empty() && left.size() <= GivenBack::kSets * kWays,
          "no more ranges stay left out than there are slots");
  }
  {
    // Each thread gives its own range back only after the time has passed, at other moments.
    GivenBack both;
    int kept[2] = {};
    auto turn = [&](int who, uint64_t at, uint64_t offset) {
      for (uint64_t i = 1; i < 300000; ++i) kept[who] += !both.tell(at, kBlock, i * GivenBack::kAgainNs + offset);
    };
    std::thread one(turn, 0, kAt, 0), two(turn, 1, at(1), GivenBack::kAgainNs - 1);
    one.join(), two.join();
    check(!kept[0] && !kept[1], "a range is never left out for another thread's time");
  }

  check(given.tell(kAt, GivenBack::kMaxBytes + 4096, now) && given.tell(kAt, GivenBack::kMaxBytes + 4096, now + 1),
        "a large range is always told");
  puts(failures ? "FAILED" : "PASSED");
  return failures != 0;
}
