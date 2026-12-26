// SPDX-License-Identifier: GPL-3.0-or-later

#include "shm.h"
#include "threads.h"

#include <fcntl.h>
#include <linux/futex.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <unistd.h>

#include <cerrno>
#include <cstdio>
#include <cstdlib>
#include <cstddef>
#include <climits>
#include <cstring>
#include <new>
#include <ctime>

#include "commpage.h"
#include "log.h"

namespace idroid::shm {
namespace {

// Arena: a header, then memory handed out in size classes (powers of two from 32 bytes to
// 1 MiB, each with a free list) and, above that, whole runs of pages from a bump pointer
// (large blocks are kept on their own free list by exact page count).
constexpr uint64_t kArenaSize = 8ull << 30;  // virtual; pages are allocated on touch
constexpr int kClasses = 16;                 // 32 << 0 .. 32 << 15 (1 MiB)
// Low bit of Block::size on a queued large block marks that MADV_REMOVE already
// punched its pages past the first host page back to zero holes.
constexpr uint64_t kPunchedBit = 1;

struct Block {  // header in front of every allocation
  uint64_t size;  // class size or page-run size
  Block* next;    // free list link
};

struct alignas(64) SizeClass {
  Lock lock;
  Block* head;
};

struct Header {
  Lock lock;
  uint64_t bump;  // offset of the first unused byte
  SizeClass classes[kClasses];
  Block* free_large;
};

Header* g_hdr;
uint8_t* g_base;
size_t g_page;

int class_of(size_t n) {
  size_t c = 32;
  for (int i = 0; i < kClasses; ++i, c <<= 1)
    if (n <= c) return i;
  return -1;
}

}  // namespace

namespace {

constexpr uint32_t kWaiters = FUTEX_WAITERS, kTid = FUTEX_TID_MASK;
// How long a locker sleeps before it looks whether the owner still exists.
constexpr long kOwnerCheckNs = 100 * 1000 * 1000;
constexpr uint64_t kLookUs = 4;  // brief spin for short critical sections without starving preempted holders

#ifndef MADV_WIPEONFORK
#define MADV_WIPEONFORK 18
#endif

// Process-local and cross-process exit quiescing:
//   bit 31      (kStopping):   local _exit() (quiesce_others()); stopper_tid may continue.
//   bits 20..30 (kPeerMask):   refcount of concurrent cross-process SIGKILL drainers
//                              (begin_peer_quiesce/cancel_peer_quiesce); recoverable if the
//                              kill is aborted, refused, or the drainer dies mid-drain.
//   bits 0..19  (kActiveMask): count of threads currently inside an outermost shm::Lock
//                              acquisition or critical section. Siblings already holding an
//                              outer lock may take nested shm::Locks so they unwind cleanly.
constexpr uint32_t kStopping = 1u << 31;
constexpr uint32_t kPeerShift = 20;
constexpr uint32_t kPeerOne = 1u << kPeerShift;
constexpr uint32_t kPeerMask = 0x7FFu << kPeerShift;
constexpr uint32_t kAnyStopping = kStopping | kPeerMask;
constexpr uint32_t kActiveMask = (1u << kPeerShift) - 1;
constexpr int64_t kQuiesceTimeoutNs = 50ll * 1000 * 1000;

struct alignas(64) QuiesceState {
  std::atomic<uint32_t> quiesce{0};
  std::atomic<int> stopper_tid{0};
  // Non-zero once initialized in this process; MADV_WIPEONFORK zeroes it across any
  // fork() or non-CLONE_VM clone(), automatically invalidating thread-local TID caches
  // and detaching shared_quiesce even when callers do not invoke reset_after_fork().
  std::atomic<int> owner_pid{0};
  std::atomic<PeerQuiesce*> shared_quiesce{nullptr};
};

QuiesceState g_quiesce_fallback;
QuiesceState* g_q = &g_quiesce_fallback;
thread_local uint32_t t_lock_depth = 0;
thread_local PeerQuiesce* t_lock_peer = nullptr;
thread_local int t_tid = 0;
thread_local int t_pid = 0;
thread_local uint32_t t_seen = 0;  // when this thread read its TID (boot_ticks)

inline PeerQuiesce* active_peer_quiesce() {
  return g_q->shared_quiesce.load(std::memory_order_acquire);
}

inline std::atomic<uint32_t>* quiesce_word_of(PeerQuiesce* pq) {
  return pq ? &pq->state : &g_q->quiesce;
}

bool thread_alive(uint32_t tid, uint32_t seen);

// Time since boot in the unit of a thread's start time in /proc/<tid>/stat (USER_HZ, 100 a
// second), modulo 2^32. The vDSO answers it: no system call.
uint32_t boot_ticks() {
  struct timespec ts;
  clock_gettime(CLOCK_BOOTTIME, &ts);
  return static_cast<uint32_t>(static_cast<uint64_t>(ts.tv_sec) * 100 + ts.tv_nsec / 10000000);
}

int refresh_tid() {
  const int tid = static_cast<int>(gettid());
  t_seen = boot_ticks();
  if (g_q == &g_quiesce_fallback) return tid;
  int qpid = g_q->owner_pid.load(std::memory_order_relaxed);
  if (qpid == 0) {
    const int pid = static_cast<int>(getpid());
    int zero = 0;
    if (g_q->owner_pid.compare_exchange_strong(zero, pid, std::memory_order_relaxed)) {
      qpid = pid;
    } else {
      qpid = zero;
    }
  }
  if (t_pid != 0 && t_pid != qpid) {
    t_lock_depth = 0;
    t_lock_peer = nullptr;
  }
  t_pid = qpid;
  t_tid = tid;
  return tid;
}

inline int cached_tid() {
  const int qpid = g_q->owner_pid.load(std::memory_order_relaxed);
  const int tid = t_tid;
  if (__builtin_expect(tid != 0 && qpid != 0 && qpid == t_pid, 1)) return tid;
  return refresh_tid();
}

[[noreturn]] void park_forever() {
  while (true) pause();
}

void wake_quiescer_if_low(PeerQuiesce* pq, uint32_t prev) {
  if ((prev & kActiveMask) <= 2) {
    const int op = pq ? FUTEX_WAKE : FUTEX_WAKE_PRIVATE;
    syscall(SYS_futex, quiesce_word_of(pq), op, INT_MAX, nullptr, nullptr, 0);
  }
}

// Waits while a cross-process SIGKILL drainer holds kPeerMask on `pq`. Returns once the
// peer drain is cancelled (or recovered after the drainer thread died). Parks forever if
// local _exit() (kStopping) also stops this non-stopper thread.
void wait_peer_stop(PeerQuiesce* pq) {
  if (!pq) return;
  struct timespec ts = {0, kOwnerCheckNs};
  for (;;) {
    uint32_t v = pq->state.load(std::memory_order_acquire);
    if ((v & kPeerMask) == 0) return;
    if ((v & kStopping) != 0 && cached_tid() != g_q->stopper_tid.load(std::memory_order_acquire)) {
      park_forever();
    }
    long r = syscall(SYS_futex, &pq->state, FUTEX_WAIT, v, &ts, nullptr, 0);
    if (r < 0 && errno == ETIMEDOUT) {
      uint64_t ow = pq->owner.load(std::memory_order_acquire);
      if (ow == 0 ||
          !thread_alive(static_cast<uint32_t>(ow & kTid), static_cast<uint32_t>(ow >> 32))) {
        if (ow == 0 || pq->owner.compare_exchange_strong(ow, 0, std::memory_order_acq_rel)) {
          uint32_t cur = pq->state.load(std::memory_order_acquire);
          while ((cur & kPeerMask) != 0 && pq->owner.load(std::memory_order_acquire) == 0) {
            if (pq->state.compare_exchange_weak(cur, cur & ~kPeerMask, std::memory_order_acq_rel)) {
              syscall(SYS_futex, &pq->state, FUTEX_WAKE, INT_MAX, nullptr, nullptr, 0);
              return;
            }
          }
          if ((cur & kPeerMask) == 0) return;
        }
      }
    }
  }
}

bool try_enter_lock(int tid, uint32_t* relay_word = nullptr) {
  if (t_lock_depth > 0) {
    ++t_lock_depth;
    return true;
  }
  for (;;) {
    PeerQuiesce* pq = active_peer_quiesce();
    std::atomic<uint32_t>* word = quiesce_word_of(pq);
    uint32_t prev = word->fetch_add(1, std::memory_order_acq_rel);
    if (__builtin_expect((prev & kAnyStopping) != 0, 0)) {
      const bool peer_stopping = (prev & kPeerMask) != 0;
      const bool local_park = (prev & kStopping) != 0 &&
                              tid != g_q->stopper_tid.load(std::memory_order_acquire);
      if (peer_stopping || local_park) {
        // Relay a consumed FUTEX_WAKE while still counted in *word so quiesce_others() or
        // wait_peer_quiesce() does not let termination happen before the wake is delivered.
        if (relay_word) {
          syscall(SYS_futex, relay_word, FUTEX_WAKE, 1, nullptr, nullptr, 0);
          relay_word = nullptr;
        }
        uint32_t before = word->fetch_sub(1, std::memory_order_acq_rel);
        wake_quiescer_if_low(pq, before);
        if (local_park) return false;
        wait_peer_stop(pq);
        continue;
      }
    }
    t_lock_peer = pq;
    t_lock_depth = 1;
    return true;
  }
}

bool leave_outer_lock() {
  PeerQuiesce* pq = t_lock_peer;
  t_lock_depth = 0;
  t_lock_peer = nullptr;
  // If unbind_quiesce() already detached our Proc slot during final exit teardown, do not
  // touch the possibly-reused slot's counter; park this late sibling instead.
  if (pq && pq != active_peer_quiesce()) {
    return cached_tid() != g_q->stopper_tid.load(std::memory_order_acquire);
  }
  std::atomic<uint32_t>* word = quiesce_word_of(pq);
  uint32_t prev = word->fetch_sub(1, std::memory_order_acq_rel);
  if (__builtin_expect((prev & kAnyStopping) != 0, 0)) {
    wake_quiescer_if_low(pq, prev);
    if ((prev & kStopping) != 0 &&
        cached_tid() != g_q->stopper_tid.load(std::memory_order_acquire)) {
      return true;
    }
    if ((prev & kPeerMask) != 0) wait_peer_stop(pq);
  }
  return false;
}

// The half of a lock's word that futex calls look at: the TID and the waiters bit.
uint32_t* futex_word(std::atomic<uint64_t>* w) {
  return reinterpret_cast<uint32_t*>(w);  // little-endian: the low half
}

inline uint64_t ticks() {
  uint64_t t;
  asm volatile("mrs %0, cntvct_el0" : "=r"(t));
  return t;
}
// The first call measures for 20 ms (kernel/counter.cpp): init() makes it, before anything forks.
inline uint64_t tick_rate() { return commpage::host_frequency(); }

// Does the thread that had id `tid` at time `seen` (boot_ticks) still run, in any process?
// /proc/<tid>/stat: "pid (comm) state ..."; a zombie (a main thread that ended, a process
// nobody has reaped yet) holds nothing. Linux gives an ended thread's id to a new one: that one
// started (field 22) after `seen`. (Within one 10 ms tick of it the two look alike: the owner
// would have to read its id, take the lock, end and have its id given out again within that tick.
// Ids are given in turn, but `seen` can be long after the owner's start: not impossible, only rare.)
bool thread_alive(uint32_t tid, uint32_t seen) {
  char path[40], buf[512];
  snprintf(path, sizeof path, "/proc/%u/stat", tid);
  int fd = open(path, O_RDONLY | O_CLOEXEC);
  if (fd < 0) return errno != ENOENT && errno != ESRCH;  // cannot tell: assume it runs
  ssize_t n = read(fd, buf, sizeof buf - 1);
  const int e = errno;
  close(fd);
  if (n <= 0) return n == 0 || e != ESRCH;  // ESRCH: it ended after the open
  buf[n] = 0;
  const char* paren = strrchr(buf, ')');
  if (!paren || paren[1] != ' ') return true;
  if (paren[2] == 'Z' || paren[2] == 'X') return false;
  const char* f = paren + 1;  // the space before field 3
  for (int i = 3; f && i < 22; ++i) f = strchr(f + 1, ' ');
  if (!f) return true;
  const uint32_t started = static_cast<uint32_t>(strtoull(f + 1, nullptr, 10));
  return static_cast<int32_t>(started - seen) <= 0;
}

}  // namespace

void Lock::lock() {
  const int tid_i = cached_tid();
  const uint32_t tid = static_cast<uint32_t>(tid_i);
  if (!try_enter_lock(tid_i)) park_forever();
  const uint64_t self = static_cast<uint64_t>(t_seen) << 32 | tid;
  bool waited = false, looked = false;
  while (true) {
    uint64_t v = s_.load(std::memory_order_relaxed);
    if ((v & kTid) == 0) {
      // Free: take it. After a wait keep the waiters bit, others may still sleep on it.
      uint64_t nv = self | (waited || (v & kWaiters) ? kWaiters : 0);
      if (s_.compare_exchange_weak(v, nv, std::memory_order_acquire)) return;
      continue;
    }
    if (!looked) {
      // Short spin for uncontended-microsecond critical sections; sleep quickly if the
      // holder is preempted or doing heavier work.
      looked = true;
      // Not a function-local static: a child forked while another thread sets one up waits for ever
      // for that thread, which it does not have.
      const uint64_t limit = tick_rate() * kLookUs / 1000000;
      uint64_t t0 = ticks();
      do {
        asm volatile("yield");
        v = s_.load(std::memory_order_relaxed);
      } while ((v & kTid) != 0 && ticks() - t0 < limit);
      continue;
    }
    if (!(v & kWaiters)) {
      if (!s_.compare_exchange_weak(v, v | kWaiters, std::memory_order_relaxed)) continue;
      v |= kWaiters;
    }
    // While waiting on an outermost lock this thread holds no shm::Lock yet: drop out of
    // the quiesce counter across FUTEX_WAIT so an exiting sibling or peer SIGKILL does not
    // wait on a lock held by another process, then re-enter (or pause/park) before taking s_.
    const PeerQuiesce* cur_pq = t_lock_peer;
    const std::atomic<uint32_t>* cur_word = cur_pq ? &cur_pq->state : &g_q->quiesce;
    const bool drop_quiesce =
        (t_lock_depth == 1) &&
        (tid_i != g_q->stopper_tid.load(std::memory_order_acquire) ||
         (cur_word->load(std::memory_order_acquire) & kPeerMask) != 0);
    if (drop_quiesce && leave_outer_lock()) park_forever();
    struct timespec ts = {0, kOwnerCheckNs};
    long r = syscall(SYS_futex, futex_word(&s_), FUTEX_WAIT, static_cast<uint32_t>(v), &ts,
                     nullptr, 0);
    const int wait_errno = errno;
    if (drop_quiesce && !try_enter_lock(tid_i, r == 0 ? futex_word(&s_) : nullptr)) {
      park_forever();
    }
    waited = true;
    if (r < 0 && wait_errno == ETIMEDOUT && !thread_alive(v & kTid, v >> 32)) {
      // The owner died holding it (SIGKILL from launchd, a crash inside the kernel):
      // whoever replaces the dead owner's word has the lock. The word cannot have come back
      // meanwhile through a new owner with the same TID: its time is a later one (thread_alive).
      if (s_.compare_exchange_strong(v, self | kWaiters, std::memory_order_acquire)) {
        logf("ikernel: recovered a lock whose owner (thread %u) died",
             static_cast<uint32_t>(v & kTid));
        return;
      }
    }
  }
}

void Lock::unlock() {
  uint64_t v = s_.exchange(0, std::memory_order_release);
  if (v & kWaiters) syscall(SYS_futex, futex_word(&s_), FUTEX_WAKE, 1, nullptr, nullptr, 0);
  if (t_lock_depth > 0) {
    if (t_lock_depth > 1) {
      --t_lock_depth;
    } else if (leave_outer_lock()) {
      park_forever();
    }
  }
}

QuiesceGuard::QuiesceGuard() {
  if (!try_enter_lock(cached_tid())) park_forever();
}

QuiesceGuard::~QuiesceGuard() {
  if (t_lock_depth > 0) {
    if (t_lock_depth > 1) {
      --t_lock_depth;
    } else if (leave_outer_lock()) {
      park_forever();
    }
  }
}

void quiesce_others() {
  const int tid = cached_tid();
  PeerQuiesce* pq = active_peer_quiesce();
  if (pq && t_lock_depth == 0 && (pq->state.load(std::memory_order_acquire) & kPeerMask) != 0) {
    wait_peer_stop(pq);
  }
  int none = 0;
  if (!g_q->stopper_tid.compare_exchange_strong(none, tid, std::memory_order_acq_rel)) {
    if (none != tid) {
      if (t_lock_depth == 0) park_forever();
      return;
    }
  }
  pq = active_peer_quiesce();
  std::atomic<uint32_t>* word = quiesce_word_of(pq);
  uint32_t v = word->fetch_or(kStopping, std::memory_order_acq_rel) | kStopping;
  if (pq && t_lock_depth == 0 && (v & kPeerMask) != 0) {
    wait_peer_stop(pq);
    v = word->load(std::memory_order_acquire);
  }
  const uint32_t self_active = t_lock_depth > 0 ? 1u : 0u;
  if ((v & kActiveMask) <= self_active) return;

  struct timespec deadline{};
  clock_gettime(CLOCK_MONOTONIC, &deadline);
  deadline.tv_nsec += kQuiesceTimeoutNs;
  if (deadline.tv_nsec >= 1000000000L) {
    deadline.tv_sec += deadline.tv_nsec / 1000000000L;
    deadline.tv_nsec %= 1000000000L;
  }

  const int wait_op = pq ? FUTEX_WAIT : FUTEX_WAIT_PRIVATE;
  while ((v & kActiveMask) > self_active) {
    struct timespec now{};
    clock_gettime(CLOCK_MONOTONIC, &now);
    int64_t rem_ns = (static_cast<int64_t>(deadline.tv_sec) - now.tv_sec) * 1000000000LL +
                     (deadline.tv_nsec - now.tv_nsec);
    if (rem_ns <= 0) break;
    struct timespec ts{static_cast<time_t>(rem_ns / 1000000000LL),
                       static_cast<long>(rem_ns % 1000000000LL)};
    long r = syscall(SYS_futex, word, wait_op, v, &ts, nullptr, 0);
    if (r < 0 && errno == ETIMEDOUT) break;
    v = word->load(std::memory_order_acquire);
  }
}

void bind_quiesce(PeerQuiesce* shared_block) {
  g_q->shared_quiesce.store(shared_block, std::memory_order_release);
}

void unbind_quiesce() {
  // Called after quiesce_others() with t_lock_depth == 0 before releasing our Proc slot,
  // so final Wakes / QuiesceGuard cleanup never decrements a reused slot's counter.
  g_q->quiesce.fetch_or(kStopping, std::memory_order_acq_rel);
  g_q->shared_quiesce.store(nullptr, std::memory_order_release);
}

bool begin_peer_quiesce(PeerQuiesce* peer) {
  if (!peer) return false;
  const uint32_t tid = static_cast<uint32_t>(cached_tid());
  const uint64_t me = (static_cast<uint64_t>(t_seen) << 32) | tid;
  peer->owner.store(me, std::memory_order_release);
  uint32_t cur = peer->state.load(std::memory_order_acquire);
  for (;;) {
    if ((cur & kPeerMask) == kPeerMask) return (cur & kActiveMask) != 0;
    if (peer->state.compare_exchange_weak(cur, cur + kPeerOne, std::memory_order_acq_rel)) {
      return (cur & kActiveMask) != 0;
    }
  }
}

void cancel_peer_quiesce(PeerQuiesce* peer) {
  if (!peer) return;
  uint32_t cur = peer->state.load(std::memory_order_acquire);
  while ((cur & kPeerMask) != 0) {
    const uint32_t next = cur - kPeerOne;
    if (peer->state.compare_exchange_weak(cur, next, std::memory_order_acq_rel)) {
      if ((next & kPeerMask) == 0) {
        peer->owner.store(0, std::memory_order_release);
        syscall(SYS_futex, &peer->state, FUTEX_WAKE, INT_MAX, nullptr, nullptr, 0);
      }
      return;
    }
  }
}

void wait_peer_quiesce(PeerQuiesce* peer) {
  if (!peer || t_lock_depth > 0) return;
  uint32_t v = peer->state.load(std::memory_order_acquire);
  if ((v & kPeerMask) == 0 || (v & kActiveMask) == 0) return;

  struct timespec deadline{};
  clock_gettime(CLOCK_MONOTONIC, &deadline);
  deadline.tv_nsec += kQuiesceTimeoutNs;
  if (deadline.tv_nsec >= 1000000000L) {
    deadline.tv_sec += deadline.tv_nsec / 1000000000L;
    deadline.tv_nsec %= 1000000000L;
  }

  while ((v & kPeerMask) != 0 && (v & kActiveMask) > 0) {
    struct timespec now{};
    clock_gettime(CLOCK_MONOTONIC, &now);
    int64_t rem_ns = (static_cast<int64_t>(deadline.tv_sec) - now.tv_sec) * 1000000000LL +
                     (deadline.tv_nsec - now.tv_nsec);
    if (rem_ns <= 0) break;
    struct timespec ts{static_cast<time_t>(rem_ns / 1000000000LL),
                       static_cast<long>(rem_ns % 1000000000LL)};
    long r = syscall(SYS_futex, &peer->state, FUTEX_WAIT, v, &ts, nullptr, 0);
    if (r < 0 && errno == ETIMEDOUT) break;
    v = peer->state.load(std::memory_order_acquire);
  }
}

void clear_tid_cache() { t_tid = 0; }

void reset_after_fork() {
  g_q->quiesce.store(0, std::memory_order_relaxed);
  g_q->stopper_tid.store(0, std::memory_order_relaxed);
  g_q->owner_pid.store(0, std::memory_order_relaxed);
  g_q->shared_quiesce.store(nullptr, std::memory_order_relaxed);
  t_lock_depth = 0;
  t_lock_peer = nullptr;
  t_tid = 0;
  t_pid = 0;
}

void futex_wake_one(std::atomic<uint32_t>* w) {
  syscall(SYS_futex, w, FUTEX_WAKE, 1, nullptr, nullptr, 0);
}

void futex_wake_all(std::atomic<uint32_t>* w) {
  syscall(SYS_futex, w, FUTEX_WAKE, INT_MAX, nullptr, nullptr, 0);
}

void wake_all(std::atomic<uint32_t>* w) {
  w->fetch_add(1, std::memory_order_release);
  futex_wake_all(w);
}

bool wait_raw(std::atomic<uint32_t>* w, uint32_t expect, int64_t timeout_ns, bool* interrupted) {
  struct timespec ts, *tp = nullptr;
  if (timeout_ns >= 0) {
    ts = {static_cast<time_t>(timeout_ns / 1000000000), static_cast<long>(timeout_ns % 1000000000)};
    tp = &ts;
  }
  long r = syscall(SYS_futex, w, FUTEX_WAIT, expect, tp, nullptr, 0);
  if (interrupted) *interrupted = r < 0 && errno == EINTR;
  return !(r < 0 && errno == ETIMEDOUT);
}

bool wait(std::atomic<uint32_t>* w, uint32_t expect, int64_t timeout_ns, bool* interrupted) {
  threads::BlockingGuard bg;
  return wait_raw(w, expect, timeout_ns, interrupted);
}

uint32_t g_spin_cap_us = 200;

bool SpinBudget::watch() {
  if (found >= kWatchMin) return true;
  if (++skip < (1u << backoff)) return false;
  skip = 0;
  return true;
}

void SpinBudget::watched(bool hit) {
  found = static_cast<uint16_t>(found + (((hit ? 256 : 0) - static_cast<int>(found)) >> 4));
  if (hit) backoff = 0;
  else if (backoff < kMaxBackoff) ++backoff;
}

namespace {

// A few objects per thread (a client's reply port, its run loop's port set); another object
// that hashes to the same slot starts over.
struct SpinSlot {
  uint64_t tag;
  SpinBudget budget;
};
thread_local SpinSlot t_spin[8];

}  // namespace

bool spin_for_change(SpinSite site, uint32_t key, std::atomic<uint32_t>* w, uint32_t expect,
                     int64_t* timeout_ns) {
  const uint32_t cap = g_spin_cap_us;
  // Never with an shm::Lock held (or inside a QuiesceGuard): an exiting sibling waits for those.
  if (!cap || t_lock_depth || (timeout_ns && *timeout_ns == 0)) return false;
  const uint64_t tag = static_cast<uint64_t>(site) << 32 | key;
  SpinSlot& slot = t_spin[(key * 0x9e3779b1u + static_cast<uint32_t>(site)) >> 29];
  if (slot.tag != tag) slot = {tag, {}};
  if (!slot.budget.watch()) return false;
  const uint64_t rate = tick_rate();
  uint64_t limit_ns = cap * 1000ull;
  if (timeout_ns && *timeout_ns > 0 && static_cast<uint64_t>(*timeout_ns) < limit_ns)
    limit_ns = static_cast<uint64_t>(*timeout_ns);
  const uint64_t limit = ns_to_ticks(limit_ns, rate);
  const uint32_t signals = t_signals.load(std::memory_order_relaxed);
  const uint64_t t0 = ticks();
  uint64_t spent;
  do {
    if (w->load(std::memory_order_acquire) != expect) {
      slot.budget.watched(true);
      return true;
    }
    if (t_signals.load(std::memory_order_relaxed) != signals) return true;
    asm volatile("yield");
  } while ((spent = ticks() - t0) < limit);
  slot.budget.watched(false);
  if (timeout_ns && *timeout_ns > 0) {
    const uint64_t ns = ticks_to_ns(spent, rate);
    *timeout_ns = static_cast<uint64_t>(*timeout_ns) > ns ? *timeout_ns - static_cast<int64_t>(ns) : 0;
  }
  return false;
}

void init() {
  tick_rate();
  // Arena reclamation follows host pages, independently of the guest granule.
  const long page = sysconf(_SC_PAGESIZE);
  if (page < 4096 || (page & (page - 1))) fatal("shared arena: bad host page size");
  g_page = static_cast<size_t>(page);
  // Keep per-process quiesce atomics on a MADV_WIPEONFORK page so launchd's worker
  // threads do not take COW page faults + TLB shootdowns after every fork().
  void* qp = mmap(nullptr, 4096, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  if (qp != MAP_FAILED) {
    if (madvise(qp, 4096, MADV_WIPEONFORK) == 0) {
      g_q = new (qp) QuiesceState();
    } else {
      munmap(qp, 4096);
    }
  }
  int fd = static_cast<int>(syscall(SYS_memfd_create, "ikernel-shared", 1 /*MFD_CLOEXEC*/));
  if (fd < 0 || ftruncate(fd, static_cast<off_t>(kArenaSize)) != 0) fatal("shared arena: memfd");
  void* p = mmap(nullptr, kArenaSize, PROT_READ | PROT_WRITE, MAP_SHARED | MAP_NORESERVE, fd, 0);
  if (p == MAP_FAILED) fatal("shared arena: mmap");
  close(fd);
#ifdef MADV_DONTDUMP
  // Exclude the 8 GiB sparse memfd arena from Linux core dumps: when
  // RLIMIT_CORE is unlimited (for example inside Docker containers),
  // elf_core_dump() would otherwise read all 8 GiB, faulting zero holes into
  // unreclaimable shmem and OOM-killing the container.
  madvise(p, kArenaSize, MADV_DONTDUMP);
#endif
  g_base = static_cast<uint8_t*>(p);
  g_hdr = reinterpret_cast<Header*>(g_base);
  new (g_hdr) Header();
  g_hdr->bump = (sizeof(Header) + 63) & ~63ull;
}

namespace {

void* alloc_impl(size_t n, bool zero_fill) {
  if (n > kArenaSize - sizeof(Block)) fatal("shared arena allocation overflow");
  int c = class_of(n + sizeof(Block));
  Block* b = nullptr;
  bool fresh = false;    // fresh arena memory is already zero (memfd pages)
  bool punched = false;  // MADV_REMOVE already cleared the tail of a reused large block
  if (c >= 0) {
    uint64_t size = 32ull << c;
    {
      Hold h(g_hdr->classes[c].lock);
      if ((b = g_hdr->classes[c].head)) {
        g_hdr->classes[c].head = b->next;
        punched = (b->size & kPunchedBit) != 0;
      }
    }
    if (!b) {
      const int batch = (size <= 1024) ? 4 : 1;
      Hold h(g_hdr->lock);
      if (size >= 65536 && size > g_page) {
        const uint64_t mask = g_page - 1;
        g_hdr->bump = (g_hdr->bump + mask) & ~mask;
      }
      uint64_t total = size * static_cast<uint64_t>(batch);
      if (g_hdr->bump + total > kArenaSize) total = size;
      if (g_hdr->bump + total <= kArenaSize) {
        uint64_t off = g_hdr->bump;
        g_hdr->bump += total;
        b = reinterpret_cast<Block*>(g_base + off);
        b->size = size;
        fresh = true;
        Block* extra_head = nullptr;
        Block* extra_tail = nullptr;
        for (uint64_t cur = off + size; cur < off + total; cur += size) {
          Block* e = reinterpret_cast<Block*>(g_base + cur);
          e->size = size;
          e->next = extra_head;
          if (!extra_tail) extra_tail = e;
          extra_head = e;
        }
        if (extra_head) {
          // Publish spares before dropping g_hdr->lock so a concurrent refiller seeing
          // bump exhausted is guaranteed to find any spares already on the class list.
          Hold ch(g_hdr->classes[c].lock);
          extra_tail->next = g_hdr->classes[c].head;
          g_hdr->classes[c].head = extra_head;
        }
      } else {
        Hold ch(g_hdr->classes[c].lock);
        if ((b = g_hdr->classes[c].head)) {
          g_hdr->classes[c].head = b->next;
          punched = (b->size & kPunchedBit) != 0;
        }
      }
      if (!b) fatal("shared arena exhausted");
    }
    b->size = size;
  } else {
    Hold h(g_hdr->lock);
    const uint64_t mask = g_page - 1;
    uint64_t size = (n + sizeof(Block) + mask) & ~mask;
    Block** prev = &g_hdr->free_large;
    for (b = g_hdr->free_large; b; prev = &b->next, b = b->next) {
      if ((b->size & ~kPunchedBit) == size) {
        *prev = b->next;
        punched = (b->size & kPunchedBit) != 0;
        break;
      }
    }
    if (!b) {
      fresh = true;
      g_hdr->bump = (g_hdr->bump + mask) & ~mask;
      if (g_hdr->bump + size > kArenaSize) fatal("shared arena exhausted");
      b = reinterpret_cast<Block*>(g_base + g_hdr->bump);
      g_hdr->bump += size;
    }
    b->size = size;
  }
  // The block is the caller's alone by now: cleared without the arena's lock, which every
  // message of every process takes.
  b->next = nullptr;
  void* r = b + 1;
  if (zero_fill && !fresh && n > 0) {
    if (punched) {
      const size_t head = g_page - sizeof(Block);
      memset(r, 0, n < head ? n : head);
    } else {
      memset(r, 0, n);
    }
  }
  return r;
}

}  // namespace

void* alloc(size_t n) { return alloc_impl(n, true); }
void* alloc_raw(size_t n) { return alloc_impl(n, false); }

void zero(void* p, size_t len) {
  uintptr_t a = reinterpret_cast<uintptr_t>(p), e = a + len;
  // The kernel rounds the end up. Only discard pages wholly inside [a, e).
  const uintptr_t mask = g_page - 1;
  uintptr_t pa = (a + mask) & ~mask, pe = e & ~mask;
  if (pe <= pa) { memset(p, 0, len); return; }
  memset(p, 0, pa - a);
  if (madvise(reinterpret_cast<void*>(pa), pe - pa, MADV_REMOVE) != 0)
    memset(reinterpret_cast<void*>(pa), 0, pe - pa);
  memset(reinterpret_cast<void*>(pe), 0, e - pe);
}

void free(void* p) {
  if (!p) return;
  Block* b = static_cast<Block*>(p) - 1;
  int c = class_of(b->size);
  const bool small = c >= 0 && (32ull << c) == b->size;
  // Give a large block's pages back to the memfd (before the lock: it is still the
  // caller's alone); the block stays reusable without re-faulting zeroed pages.
  bool punched = false;
  const bool reclaim_small = small && b->size >= 65536 && b->size > g_page &&
                             (reinterpret_cast<uintptr_t>(b) & (g_page - 1)) == 0;
  if ((!small || reclaim_small) && b->size > g_page) {
    punched = madvise(reinterpret_cast<uint8_t*>(b) + g_page, b->size - g_page, MADV_REMOVE) == 0;
  }
  if (small) {
    Hold h(g_hdr->classes[c].lock);
    if (punched) b->size |= kPunchedBit;
    b->next = g_hdr->classes[c].head;
    g_hdr->classes[c].head = b;
  } else {
    Hold h(g_hdr->lock);
    if (punched) b->size |= kPunchedBit;
    b->next = g_hdr->free_large;
    g_hdr->free_large = b;
  }
}

}  // namespace idroid::shm
