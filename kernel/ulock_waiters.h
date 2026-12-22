// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <cstdint>

namespace idroid::trap {

// Counts for process-private unfair locks. The caller serializes access.
// No slot escapes the table. Keep the live addresses together so that a
// new waiter only visits other active locks, including after a busy spell.
class UlockWaiters {
 public:
  int count(uint64_t addr) const {
    for (unsigned i = 0; i < used_; ++i)
      if (slots_[i].addr == addr) return slots_[i].count;
    return 0;
  }

  void enter(uint64_t addr) {
    for (unsigned i = 0; i < used_; ++i) {
      if (slots_[i].addr == addr) {
        ++slots_[i].count;
        return;
      }
    }
    if (used_ < kCapacity) slots_[used_++] = {addr, 1};
  }

  int leave(uint64_t addr) {
    for (unsigned i = 0; i < used_; ++i) {
      if (slots_[i].addr != addr) continue;
      const int left = --slots_[i].count;
      if (!left) slots_[i] = slots_[--used_];
      return left;
    }
    return 0;
  }

  void reset() { used_ = 0; }

 private:
  static constexpr unsigned kCapacity = 512;
  struct Slot {
    uint64_t addr;
    int count;
  };
  Slot slots_[kCapacity];
  unsigned used_ = 0;
};

}  // namespace idroid::trap
