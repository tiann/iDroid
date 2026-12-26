// SPDX-License-Identifier: GPL-3.0-or-later

// --home-cores: an opt-in experiment for the work SpringBoard does before the
// compositor has a frame to report. Only the deadline crosses process boundaries.
// Also holds the fork-safe pre-narrowing allowed mask and helper-thread affinity
// reset mask so host helper threads never inherit a pinned creator's cpuset.
#pragma once

#include <sched.h>
#include <unistd.h>

#include <atomic>
#include <cerrno>
#include <chrono>
#include <cstddef>
#include <cstring>
#include <mutex>

#include "cpu_topo.h"
#include "shm.h"

namespace idroid::home_cores {

inline std::atomic<uint32_t>* until;  // in the shared arena, null unless requested
constexpr uint32_t kLimitMs = 80;

// Fork-safe seqlock over process-wide affinity masks (no mutex to deadlock across fork).
// Stores cpu_set_t as lock-free atomic words so concurrent store/clear/load has zero C++20
// data races, and pairs CAS on odd seq + release fence with reader acquire + acquire fence
// for weakly-ordered ARM64 (e.g. xring_o3_asic).
struct MaskSlot {
  static_assert(sizeof(cpu_set_t) % sizeof(unsigned long) == 0);
  static_assert(alignof(cpu_set_t) == alignof(unsigned long));
  static_assert(std::atomic<unsigned long>::is_always_lock_free);
  static constexpr size_t kWords = sizeof(cpu_set_t) / sizeof(unsigned long);

  std::atomic<uint32_t> seq{0};  // odd while writing; CAS serializes concurrent writers
  std::atomic<bool> set{false};
  std::atomic<unsigned long> words[kWords]{};

  void write(bool valid, const cpu_set_t* src) {
    uint32_t s = seq.load(std::memory_order_relaxed);
    for (;;) {
      if (s & 1u) {
        sched_yield();
        s = seq.load(std::memory_order_relaxed);
        continue;
      }
      if (seq.compare_exchange_weak(s, s + 1, std::memory_order_acquire,
                                    std::memory_order_relaxed)) {
        break;
      }
    }
    // Prevent subsequent relaxed word/flag stores from reordering before seq becomes odd (s + 1).
    std::atomic_thread_fence(std::memory_order_release);
    unsigned long raw[kWords]{};
    if (valid && src) memcpy(raw, src, sizeof raw);
    for (size_t i = 0; i < kWords; ++i) words[i].store(raw[i], std::memory_order_relaxed);
    set.store(valid, std::memory_order_relaxed);
    seq.store(s + 2, std::memory_order_release);
  }

  void store(const cpu_set_t& src) { write(true, &src); }
  void clear() { write(false, nullptr); }

  bool load(cpu_set_t* out) const {
    unsigned long raw[kWords]{};
    for (;;) {
      const uint32_t s1 = seq.load(std::memory_order_acquire);
      if (s1 & 1u) {
        sched_yield();
        continue;
      }
      const bool valid = set.load(std::memory_order_relaxed);
      if (valid) {
        for (size_t i = 0; i < kWords; ++i)
          raw[i] = words[i].load(std::memory_order_relaxed);
      }
      std::atomic_thread_fence(std::memory_order_acquire);
      if (seq.load(std::memory_order_relaxed) == s1) {
        if (valid && out) memcpy(out, raw, sizeof raw);
        return valid;
      }
    }
  }
};

inline MaskSlot g_original_allowed;
inline MaskSlot g_helper_reset;

// Captures the startup process affinity once before any narrowing or launchd fork.
inline bool capture_original_allowed() {
  cpu_set_t tmp{};
  if (g_original_allowed.load(&tmp)) return true;
  if (sched_getaffinity(0, sizeof tmp, &tmp) != 0 || CPU_COUNT(&tmp) <= 0) return false;
  g_original_allowed.store(tmp);
  return true;
}

inline void set_original_allowed_for_test(const cpu_set_t& mask) { g_original_allowed.store(mask); }
inline void clear_original_allowed_for_test() { g_original_allowed.clear(); }

inline bool original_allowed_mask(cpu_set_t* out) { return g_original_allowed.load(out); }

inline void set_helper_reset_mask(const cpu_set_t& mask) { g_helper_reset.store(mask); }
inline void clear_helper_reset_mask() { g_helper_reset.clear(); }

inline bool has_helper_reset() {
  return g_helper_reset.set.load(std::memory_order_acquire);
}

// Restores a newly created host helper thread's CPU affinity independently of whether
// setpriority/RLIMIT_NICE is available.
inline void reset_helper_affinity() {
  cpu_set_t target{};
  if (!g_helper_reset.load(&target)) return;
  if (CPU_COUNT(&target) <= 0) return;
  const int saved = errno;
  cpu_set_t current{};
  if (sched_getaffinity(0, sizeof current, &current) != 0 || !CPU_EQUAL(&current, &target))
    (void)sched_setaffinity(0, sizeof target, &target);
  errno = saved;
}

inline uint32_t now_ms() {
  using namespace std::chrono;
  return duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

inline uint32_t remaining(uint32_t end, uint32_t now) {
  const uint32_t left = end - now;  // monotonic milliseconds wrap
  return end && left <= kLimitMs ? left : 0;
}

inline void begin() {
  if (!until) return;
  until->store(now_ms() + kLimitMs);
  shm::futex_wake_all(until);
}

inline void end() {
  if (until && until->load() && until->exchange(0)) shm::futex_wake_all(until);
}

// Chooses a burst mask from the process's allowed CPUs distinct from the thread's resting mask.
// On 3-cluster SoCs (e.g. xring_o3_asic 4E + 4 Mid-P + 2 Prime), boosts to Prime cores directly
// when at least 2 Prime CPUs are allowed so resting masks on 0-7, 4-7, or 4-9 all get a real
// touch burst; if already confined to Prime, returns false instead of widening. If fewer than
// 2 Prime CPUs are allowed (or on a 2-cluster SoC), falls back to the full P mask.
inline bool choose_burst(const cpu_topo::Info& info, const cpu_set_t& allowed,
                         const cpu_set_t& resting, cpu_set_t* burst) {
  if (!info.heterogeneous || !burst) return false;
  CPU_ZERO(burst);
  if (info.three_cluster) {
    cpu_set_t prime{};
    CPU_AND(&prime, &allowed, &info.prime_mask);
    if (CPU_COUNT(&prime) >= 2) {
      if (CPU_EQUAL(&prime, &resting)) return false;
      *burst = prime;
      return true;
    }
  }
  CPU_AND(burst, &allowed, &info.p_mask);
  return CPU_COUNT(burst) >= 2 && !CPU_EQUAL(burst, &resting);
}

inline bool choose(const cpu_topo::Info& info, const cpu_set_t& allowed, cpu_set_t* fast) {
  return choose_burst(info, allowed, allowed, fast);
}

struct Placement {
  std::mutex lock;
  const pid_t main = getpid();
  cpu_set_t allowed{};  // process pre-narrowing allowed mask
  cpu_set_t resting{};  // main thread's affinity saved just before burst
  cpu_set_t burst{};    // transient touch-to-swap boost mask
  bool has_allowed = false;
  bool enabled = true, placed = false;

  Placement() = default;
  explicit Placement(const cpu_set_t& allowed_mask) : allowed(allowed_mask), has_allowed(true) {}

  void restore() {
    if (!placed) return;
    cpu_set_t current{};
    // Leave an intervening change of cpuset or affinity alone.
    if ((sched_getaffinity(main, sizeof current, &current) || CPU_EQUAL(&current, &burst)) &&
        sched_setaffinity(main, sizeof resting, &resting) != 0) {
      // Do not overwrite the original mask on the next touch.
      logf("home-cores: cannot restore affinity (errno %d)", errno);
      return;
    }
    placed = false;
  }
};

// Process lifetime, like the watcher. An exec in the same Linux process can
// leave host threads running, so disable the old placement on an image change.
inline std::atomic<Placement*> owner;
inline bool needs_watcher(bool selected) {
  auto* p = owner.load();
  if (!p || p->main != getpid()) return selected && gettid() == getpid();
  std::lock_guard guard(p->lock);
  p->enabled = selected;
  if (!selected) p->restore();
  return false;
}

// A child inherits its creator's affinity. End the placement before cloning
// a thread or process and keep the watcher out until creation has finished.
inline std::unique_lock<std::mutex> before_clone() {
  auto* p = owner.load();
  if (!p || p->main != gettid()) return {};
  std::unique_lock guard(p->lock);
  p->restore();
  return guard;
}

// Sleep in SpringBoard itself. No foreign TID to look up or reuse, no polling,
// and a bounded wait even on a long press that never produces a swap.
inline void* watch(void* arg) {
  auto& p = *static_cast<Placement*>(arg);
  for (;;) {
    uint32_t end = until->load();
    if (!end) {
      shm::wait_raw(until, 0, -1);
      continue;
    }
    {
      std::lock_guard guard(p.lock);
      if (p.enabled && !p.placed && remaining(end, now_ms()) && until->load() == end &&
          !sched_getaffinity(p.main, sizeof p.resting, &p.resting)) {
        const cpu_set_t& allowed = p.has_allowed ? p.allowed : p.resting;
        if (choose_burst(cpu_topo::info(), allowed, p.resting, &p.burst))
          p.placed = sched_setaffinity(p.main, sizeof p.burst, &p.burst) == 0;
      }
    }
    while (until->load() == end) {
      uint32_t left = remaining(end, now_ms());
      if (!left) break;
      shm::wait_raw(until, end, left * 1000000LL);
    }
    std::lock_guard guard(p.lock);
    p.restore();
    until->compare_exchange_strong(end, 0);
  }
}

}  // namespace idroid::home_cores
