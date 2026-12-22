// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <atomic>
#include <cstdint>

namespace idroid::memobj {

// One outstanding request in the shared arena. The scan still claims the
// normal collection token and validates its snapshot. This only chooses
// which thread gets to try. Zero-initialized tables have no worker.
class EntrySweep {
 public:
  static constexpr int64_t kTimeoutNs = 500000000;

  void start() { until_.store(kIdle, std::memory_order_release); }

  // A stalled worker or a producer lost before the wake must never
  // suppress collection indefinitely. Fall back to the caller on expiry.
  template <typename Wake>
  bool request(uint32_t creator, int64_t now, Wake wake) {
    int64_t expected = until_.load(std::memory_order_acquire);
    if (expected != kIdle) return expected > now;
    if (!until_.compare_exchange_strong(expected, now + kTimeoutNs, std::memory_order_acq_rel))
      return expected > now;
    creator_.store(creator, std::memory_order_release);
    wake(&creator_);
    return true;
  }

  template <typename Wait>
  uint32_t take(Wait wait) {
    for (;;) {
      if (uint32_t pid = creator_.exchange(0, std::memory_order_acquire)) return pid;
      wait(&creator_);
    }
  }

  void finish() { until_.store(kIdle, std::memory_order_release); }

 private:
  static constexpr int64_t kIdle = 1;
  std::atomic<int64_t> until_{0};
  std::atomic<uint32_t> creator_{0};
};

}  // namespace idroid::memobj
