// SPDX-License-Identifier: GPL-3.0-or-later

// Synchronized private/temporary host descriptors above fileport::kPrivate.
// In ikernel, bsd.cpp installs hooks backed by g_open_lock / g_pending_opens /
// OpenSyncGuard so temporary pins and persistent internal descriptors never collide
// with guest close/dup2/fork/exec. Standalone host tests that do not link bsd.cpp
// use the default direct fallback.
#pragma once

#include <fcntl.h>
#include <unistd.h>

#include <atomic>

#include "fileport.h"

namespace idroid::private_fd {

struct Hooks {
  int (*acquire_path)(const char* path, int flags, bool* need_sync);
  void (*release)(int fd, bool need_sync);
  int (*publish_persistent)(const char* path, int flags, std::atomic<int>& target);
};

inline std::atomic<const Hooks*> g_hooks{nullptr};

inline void set_hooks(const Hooks* hooks) {
  g_hooks.store(hooks, std::memory_order_release);
}

inline int acquire_path(const char* path, int flags, bool* need_sync) {
  *need_sync = false;
  if (const Hooks* h = g_hooks.load(std::memory_order_acquire)) {
    return h->acquire_path(path, flags, need_sync);
  }
  int raw = open(path, flags);
  if (raw < 0) return -1;
  int hi = fcntl(raw, F_DUPFD_CLOEXEC, fileport::kPrivate);
  close(raw);
  return hi;
}

inline void release(int fd, bool need_sync) {
  if (fd < 0) return;
  if (const Hooks* h = g_hooks.load(std::memory_order_acquire)) {
    h->release(fd, need_sync);
    return;
  }
  close(fd);
}

inline int publish_persistent(const char* path, int flags, std::atomic<int>& target) {
  int cur = target.load(std::memory_order_acquire);
  if (cur >= 0) return cur;
  if (const Hooks* h = g_hooks.load(std::memory_order_acquire)) {
    return h->publish_persistent(path, flags, target);
  }
  int raw = open(path, flags);
  if (raw < 0) return -1;
  int hi = fcntl(raw, F_DUPFD_CLOEXEC, fileport::kPrivate);
  close(raw);
  if (hi < 0) return -1;
  int expected = -1;
  if (target.compare_exchange_strong(expected, hi, std::memory_order_acq_rel)) return hi;
  close(hi);
  return expected;
}

}  // namespace idroid::private_fd
