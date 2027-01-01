// SPDX-License-Identifier: GPL-3.0-or-later

#pragma once
#ifdef __ANDROID__
#include <android/api-level.h>
#endif
#include <fcntl.h>
#include <sys/syscall.h>
#include <unistd.h>

#include <atomic>
#include <cerrno>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>

namespace idroid::pidfd {

namespace detail {
// -1 = unknown, 0 = unavailable (ENOSYS / no syscall), 1 = available
inline std::atomic<int> g_open_state{-1};
inline std::atomic<int> g_getfd_state{-1};
}  // namespace detail

inline bool allowed(int since) {
#ifdef __ANDROID__
  static const int api = android_get_device_api_level();
  if (api >= 0 && api < since) return false;
#endif
  return true;
}

inline int open(pid_t pid) {
#ifndef SYS_pidfd_open
  (void)pid;
  errno = ENOSYS;
  return -1;
#else
  if (!allowed(30) || detail::g_open_state.load(std::memory_order_acquire) == 0) {
    errno = ENOSYS;
    return -1;
  }
  long rc = ::syscall(SYS_pidfd_open, pid, 0u);
  if (rc < 0) {
    if (errno == ENOSYS || errno == EPERM) {
      detail::g_open_state.store(0, std::memory_order_release);
    }
    return -1;
  }
  detail::g_open_state.store(1, std::memory_order_release);
  return static_cast<int>(rc);
#endif
}

// When a process started, in clock ticks since boot, or 0 with errno: with its pid, which process it is.
inline uint64_t start_time(pid_t pid) {
  char text[512];
  snprintf(text, sizeof text, "/proc/%d/stat", pid);
  int fd = ::open(text, O_RDONLY | O_CLOEXEC);
  if (fd < 0) return 0;
  ssize_t n = read(fd, text, sizeof text - 1);
  close(fd);
  text[n > 0 ? n : 0] = 0;
  char* p = strrchr(text, ')');  // the end of field 2, the name, which can have spaces
  for (int field = 2; p && field < 22; ++field) p = strchr(p + 1, ' ');
  return p ? strtoull(p, nullptr, 10) : 0;
}

// With started, only from the process that started then: its pid can be another one's by now.
inline int duplicate(pid_t pid, int fd, const uint64_t* started = nullptr) {
#ifndef SYS_pidfd_getfd
  (void)pid;
  (void)fd;
  (void)started;
  errno = ENOSYS;
  return -1;
#else
  if (!allowed(31) || detail::g_getfd_state.load(std::memory_order_acquire) == 0) {
    errno = ENOSYS;
    return -1;
  }
  int pfd = open(pid);
  if (pfd < 0) return -1;
  int copy = -1;
  // Looked at after pidfd_open, so a process that gets the pid later is not taken for this one.
  if (started && (!*started || start_time(pid) != *started)) {
    errno = ESRCH;
  } else {
    long rc = ::syscall(SYS_pidfd_getfd, pfd, fd, 0u);
    if (rc < 0) {
      if (errno == ENOSYS || errno == EPERM) {
        detail::g_getfd_state.store(0, std::memory_order_release);
      }
    } else {
      detail::g_getfd_state.store(1, std::memory_order_release);
      copy = static_cast<int>(rc);
    }
  }
  int err = errno;
  close(pfd);
  errno = err;
  return copy;
#endif
}

}  // namespace idroid::pidfd
