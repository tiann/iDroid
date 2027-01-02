// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <atomic>
#include <cstdint>

namespace idroid {

// Which thread looks at the device's rings. The device raises its interrupt on the thread that
// posted the event, and that thread looks itself: some microseconds' work, for which another
// thread need not be woken. One thread looks at a time, so what a look reads and writes needs no
// lock of its own. A thread that finds another at it leaves its raise to that one.
class RingService {
 public:
  // A raise of the device's: what it posted before is seen by a look that begins after this.
  void raised() { raised_.fetch_add(1); }

  uint64_t raises() const { return raised_.load(); }

  // Calls `look` until each raise counted is followed by one, `most` times at most. `look` returns
  // false where it leaves something that this thread must not do.
  //
  // True where nothing is left to this caller: every raise has its look, or another thread is at
  // it, which reads the count again once it let go. That read and the count and exchange here are
  // sequentially consistent, so one of the two threads sees the other. False where a thread that
  // may do all of it is to call this: the look left something, or raises kept coming.
  template <class Look>
  bool service(int most, Look look) {
    for (;;) {
      if (looking_.exchange(true)) return true;
      const uint64_t seen = raised_.load();
      bool all = true;
      if (seen != looked_ || left_) {
        all = look();
        left_ = !all;
        looked_ = seen;
      }
      looking_.store(false);
      if (!all) return false;
      if (raised_.load() == seen) return true;
      if (--most == 0) return false;
    }
  }

 private:
  std::atomic<uint64_t> raised_{0};
  std::atomic<bool> looking_{false};  // a thread looks: the two below are its own
  uint64_t looked_ = 0;               // the raises followed by a look
  bool left_ = false;                 // the last look left something
};

}  // namespace idroid
