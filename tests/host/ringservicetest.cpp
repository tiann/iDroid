// SPDX-License-Identifier: GPL-3.0-or-later

// Host test of which thread looks at the device's rings (gpu/host/ring_service.hpp): each raise is
// followed by a look, one thread looks at a time, a raise that finds another thread at it is left
// to that one, and what a look leaves goes to the thread that may do it.
//   scripts/test-host.sh
#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <cstdio>
#include <mutex>
#include <thread>
#include <vector>

#include "../../gpu/host/ring_service.hpp"

namespace {

int failures;

void check(bool ok, const char* what) {
  printf("%s %s\n", ok ? "ok" : "FAIL", what);
  if (!ok) ++failures;
}

void turns() {
  idroid::RingService rings;
  int looks = 0;
  auto look = [&] { return ++looks, true; };
  check(rings.service(4, look) && looks == 0, "no raise, no look");
  rings.raised();
  rings.raised();
  check(rings.service(4, look) && looks == 1, "one look answers the raises before it");
  check(rings.service(4, look) && looks == 1, "and they are not looked at again");

  // A raise while a thread looks, from another thread: that one goes on at once, and the thread
  // that looks looks again.
  looks = 0;
  bool left = false;
  int inner = 0;
  rings.raised();
  const bool all = rings.service(4, [&] {
    if (++looks == 1)
      std::thread([&] {
        rings.raised();
        left = rings.service(4, [&] { return ++inner, true; });
      }).join();
    return true;
  });
  check(left && inner == 0, "a raise that finds a thread at it is left to that thread");
  check(all && looks == 2, "which looks again for it");

  looks = 0;
  rings.raised();
  check(!rings.service(4, [&] { return ++looks, rings.raised(), true; }) && looks == 4,
        "raises that keep coming end a caller's looks at its most");
  check(rings.service(4, look) && looks == 5, "the raise after the last is still to be looked at");

  looks = 0;
  rings.raised();
  check(!rings.service(4, [&] { return ++looks, false; }) && looks == 1,
        "a look that leaves something ends the caller's");
  check(rings.service(4, look) && looks == 2, "what it left is looked at without a raise");
  check(rings.service(4, look) && looks == 2, "once");
}

// Threads post and raise as the device's do, and now and then a look leaves what it finds to the
// thread that is woken for it. All that is posted is taken, whoever looks.
void threads() {
  constexpr int kPosters = 4, kPosts = 20000;
  idroid::RingService rings;
  std::atomic<uint64_t> posted{0};
  std::atomic<int> at_it{0};
  std::atomic<bool> together{false};
  uint64_t taken = 0, looks = 0;  // a look's own
  std::mutex lock;
  std::condition_variable changed;
  bool woken = false, done = false;

  auto look = [&](bool may_wait) {
    if (at_it.fetch_add(1)) together = true;
    const bool leaves = !may_wait && ++looks % 64 == 0;
    if (!leaves) taken = posted.load();
    at_it.fetch_sub(1);
    return !leaves;
  };
  std::thread service([&] {
    for (;;) {
      {
        std::unique_lock<std::mutex> hold(lock);
        changed.wait(hold, [&] { return woken || done; });
        if (!woken) return;
        woken = false;
      }
      while (!rings.service(4, [&] { return look(true); })) {
      }
    }
  });
  std::vector<std::thread> posters;
  for (int i = 0; i < kPosters; ++i)
    posters.emplace_back([&] {
      for (int n = 0; n < kPosts; ++n) {
        posted.fetch_add(1);
        rings.raised();
        if (rings.service(4, [&] { return look(false); })) continue;
        std::lock_guard<std::mutex> hold(lock);
        woken = true;
        changed.notify_one();
      }
    });
  for (std::thread& poster : posters) poster.join();
  {
    std::lock_guard<std::mutex> hold(lock);
    done = true;
    changed.notify_one();
  }
  service.join();
  check(!together, "one thread looks at a time");
  check(taken == uint64_t{kPosters} * kPosts, "no post is left without a look");
}

}  // namespace

int main() {
  turns();
  threads();
  printf("%s\n", failures ? "FAILED" : "PASSED");
  return failures != 0;
}
