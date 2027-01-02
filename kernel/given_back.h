// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <atomic>
#include <cstdint>

namespace idroid {

// The small ranges a program gave back (MADV_FREE, MADV_FREE_REUSABLE) a moment ago.
//
// Darwin's malloc gives a block of a few pages back as it is freed and takes the same one for the
// next allocation of its size. iOS's compositor does so some seventy times a picture, with about
// eighty blocks in turn. Each call makes Linux go through the block's page table entries and flush
// them from every core, and the block is written again before memory could run short.
//
// So Linux is not told again of a range it was told of less than kAgainNs ago. The advice is a
// hint: the pages left out stay the program's, until the range is given back once more after that
// time. A program may never do so, and Linux cannot be told later, as the range may be in use
// again by then. So a slot keeps a range left out until Linux was told of it again, and a range
// that finds no slot free is told each time: at most kSets * kWays ranges of kMaxBytes stay out.
class GivenBack {
 public:
  static constexpr uint64_t kMaxBytes = 16 * 1024;  // a Darwin page, as nearly all of them are
  static constexpr uint64_t kAgainNs = 500'000'000;
  static constexpr uint32_t kSets = 64, kWays = 4;

  // Whether to tell Linux that [addr, addr + bytes), of whole 4 KiB pages, is given back at `now_ns`.
  bool tell(uint64_t addr, uint64_t bytes, uint64_t now_ns) {
    if (bytes > kMaxBytes) return true;
    Set& set = sets_[(addr >> 14 ^ addr >> 22) % kSets];
    if (set.busy.exchange(true, std::memory_order_acquire)) return true;  // another thread is at it
    const uint64_t range = addr | bytes >> 12;
    Slot* slot = nullptr;  // the range's own, or the one told of longest ago that none is kept in
    for (Slot& way : set.ways) {
      if (way.range == range) {
        slot = &way;
        break;
      }
      if (!way.left_out && (!slot || way.told_ns < slot->told_ns)) slot = &way;
    }
    const bool again = slot && slot->range == range && now_ns - slot->told_ns < kAgainNs;
    if (again)
      slot->left_out = true;
    else if (slot)
      *slot = {range, now_ns, false};
    set.busy.store(false, std::memory_order_release);
    return !again;
  }

 private:
  struct Slot {
    uint64_t range = 0;  // the address, and its pages in the bits below a page
    uint64_t told_ns = 0;
    bool left_out = false;  // Linux was not told of the last time it was given back
  };
  struct Set {
    std::atomic<bool> busy{false};  // a thread reads or writes the rest
    Slot ways[kWays];
  };
  Set sets_[kSets];
};

}  // namespace idroid
