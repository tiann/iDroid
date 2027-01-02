// SPDX-License-Identifier: GPL-3.0-or-later
// The host threads this process made, to give back what a fork leaves of them.
//
// A fork's child has one thread, and the memory of all its parent's: a stack, a signal stack, a
// shadow call stack and an ikernel block each, nine mappings in all. A guest's exec is no
// execve, so they stay, for every process started from there: a shell in macOS's Terminal
// had those of 47 threads of launchd and Terminal, and each of its forks copied them and took
// them down again. free_parents() takes them down once, at the child's exec.
#pragma once
#include <pthread.h>
#include <signal.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <unistd.h>

#include <atomic>
#include <cerrno>
#include <cstddef>
#include <cstdint>

#if defined(__BIONIC__)
class pthread_internal_t;
// Takes a thread off bionic's list and unmaps its stack (what pthread_join does last).
extern "C++" __attribute__((weak)) void __pthread_internal_remove_and_free(pthread_internal_t* thread);
#endif

namespace idroid::made_threads {

struct Thread {
  std::atomic<int32_t> owner;   // 0: free, kFilling, or the pid of the process it runs in
  std::atomic<int32_t> leaving; // its tid once it has begun to end
  pthread_t self;
  uintptr_t shadow;             // an address in its shadow call stack
  stack_t signal_stack;         // bionic's
  std::atomic<uint64_t> block;  // its ThreadHost, or 0
};
constexpr int32_t kFilling = -1;
constexpr int kMax = 1024;  // one more is not recorded: it stays, as they all did
inline Thread g_threads[kMax];
inline std::atomic<int> g_used{0};  // no one past it was ever taken
// Threads being created. With a thread that is ending, one of those that may hold the lock of
// bionic's list, which a fork's child then finds taken for good.
inline std::atomic<int> g_creating{0};
inline thread_local Thread* t_self = nullptr;

inline bool gone(int32_t tid) { return syscall(SYS_tgkill, getpid(), tid, 0) != 0 && errno == ESRCH; }

// Records the calling thread, before anything changes its signal stack. Its end is seen by
// the destructor of a thread_local: bionic runs those first.
inline void enter() {
  struct End {
    ~End() {
      if (t_self) t_self->leaving.store(static_cast<int32_t>(gettid()), std::memory_order_release);
    }
  };
  static thread_local End end;
  (void)&end;
  for (int i = 0; i < kMax; ++i) {
    Thread& t = g_threads[i];
    int32_t owner = t.owner.load(std::memory_order_relaxed);
    if (owner == kFilling) continue;
    if (owner) {
      const int32_t leaving = t.leaving.load(std::memory_order_acquire);
      if (!leaving || !gone(leaving)) continue;
    }
    if (!t.owner.compare_exchange_strong(owner, kFilling, std::memory_order_acq_rel)) continue;
    for (int used = g_used.load(); used <= i && !g_used.compare_exchange_weak(used, i + 1);) {}
    t.self = pthread_self();
    t.shadow = 0;
#if defined(__aarch64__)
    asm volatile("mov %0, x18" : "=r"(t.shadow));
#endif
    t.signal_stack = {};
    sigaltstack(nullptr, &t.signal_stack);
    t.block.store(0, std::memory_order_relaxed);
    t.leaving.store(0, std::memory_order_relaxed);
    t_self = &t;
    t.owner.store(static_cast<int32_t>(getpid()), std::memory_order_release);
    return;
  }
}

inline void set_block(uint64_t base) {
  if (t_self) t_self->block.store(base, std::memory_order_release);
}

// Before a fork: forgets the threads that have ended, so that the child knows of those that
// were ending.
inline void before_fork() {
  for (int i = 0; i < g_used.load(); ++i) {
    Thread& t = g_threads[i];
    const int32_t leaving = t.leaving.load(std::memory_order_acquire);
    int32_t owner = t.owner.load(std::memory_order_relaxed);
    if (!leaving || owner <= 0 || !gone(leaving)) continue;
    if (!t.owner.compare_exchange_strong(owner, kFilling, std::memory_order_acq_rel)) continue;
    t.leaving.store(0, std::memory_order_relaxed);
    t.owner.store(0, std::memory_order_release);
  }
}

#if defined(__BIONIC__) && defined(__aarch64__)
constexpr uintptr_t kShadowRegion = 16 << 20;  // bionic's SCS_GUARD_REGION_SIZE

// bionic keeps a thread's signal stack (its guard first) and, next to it, the region its
// shadow call stack is somewhere in. Both are known by what they must hold.
inline bool side_stacks(const Thread& t, uintptr_t* signal, uintptr_t* shadow) {
  const auto* words = reinterpret_cast<const uintptr_t*>(t.self);
  const uintptr_t sp = reinterpret_cast<uintptr_t>(t.signal_stack.ss_sp);
  const uintptr_t page = static_cast<uintptr_t>(sysconf(_SC_PAGESIZE));
  if (!sp || !t.shadow || (t.signal_stack.ss_flags & SS_DISABLE)) return false;
  for (int i = 0; i < 64; ++i) {
    const uintptr_t a = words[i], b = words[i + 1];
    if (a % page || b % page || !a || !b || a >= sp || sp - a > (64 << 10)) continue;
    if (b > t.shadow || t.shadow - b >= kShadowRegion) continue;
    *signal = a;
    *shadow = b;
    return true;
  }
  return false;
}
#endif

// In a process a fork made, with no other thread of its own: unmaps what its parents' threads
// left. Returns how many threads' memory that was.
inline int free_parents(size_t block_size) {
  int n = 0;
#if defined(__BIONIC__) && defined(__aarch64__)
  if (!__pthread_internal_remove_and_free) return 0;
  const int32_t me = static_cast<int32_t>(getpid());
  const int used = g_used.load();
  bool left = false;
  for (int i = 0; i < used; ++i) {
    const Thread& t = g_threads[i];
    const int32_t owner = t.owner.load(std::memory_order_acquire);
    if (!owner || owner == me) continue;
    if (owner == kFilling || t.leaving.load(std::memory_order_relaxed)) return 0;
    left = true;
  }
  if (!left || g_creating.load(std::memory_order_acquire)) return 0;
  for (int i = 0; i < used; ++i) {
    Thread& t = g_threads[i];
    const int32_t owner = t.owner.load(std::memory_order_relaxed);
    if (owner <= 0 || owner == me) continue;
    if (pthread_equal(t.self, pthread_self())) {  // the one that forked
      t.owner.store(me, std::memory_order_relaxed);
      continue;
    }
    uintptr_t signal = 0, shadow = 0;
    const bool sides = side_stacks(t, &signal, &shadow);
    if (sides) {
      munmap(reinterpret_cast<void*>(signal),
             reinterpret_cast<uintptr_t>(t.signal_stack.ss_sp) + t.signal_stack.ss_size - signal);
      munmap(reinterpret_cast<void*>(shadow), kShadowRegion);
    }
    if (const uint64_t block = t.block.load(std::memory_order_relaxed)) munmap(reinterpret_cast<void*>(block), block_size);
    __pthread_internal_remove_and_free(reinterpret_cast<pthread_internal_t*>(t.self));
    t.owner.store(0, std::memory_order_relaxed);
    ++n;
  }
#endif
  return n;
}

}  // namespace idroid::made_threads
