// SPDX-License-Identifier: GPL-3.0-or-later

// The shared cache's pages every program reads, mapped in a new child by its parent.
//
// A fork's child has no page table for the shared cache: the host copies none for a file's
// unwritten pages. So each program takes some 280 page faults on the same pages, dyld's and
// libSystem's, a third of all it takes. Its parent mostly waits meanwhile, and a read of the
// child's memory from another process maps the page there as the child's own read would. The
// parent's observer thread (proc.cpp) does so for one byte a page, on another core.
//
// Which pages: those the first programs of a boot all had when they ended (the list is in shared
// memory). It holds one page for each run the host maps at a fault.
//
// Measured on a Snapdragon 888: 100 launches of /usr/bin/true from sh, 748 ms without and 688 ms
// with.
#pragma once

#include <sys/uio.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cerrno>
#include <cstdint>

#include "vm.h"

namespace idroid::cache_warm {

constexpr int kMaxPages = 1024;     // what one process_vm_readv takes
constexpr int kMinPages = 32;       // fewer in common are not worth a thread's time
constexpr uint32_t kPrograms = 4;   // that a page has to be in
constexpr uint64_t kRunBytes = 64 * 1024;  // what the host maps around a fault (fault_around_bytes)

// In shared memory. Written under the owner's lock, until `programs` is kPrograms; read after.
struct Pages {
  std::atomic<uint32_t> programs;
  int count;
  iovec at[kMaxPages];  // a byte of each, as process_vm_readv takes them: no process builds its own
};

// read(first, n, out): the /proc/self/pagemap entries of n host pages (of host_page bytes) from
// address `first`.
template <class Read>
bool present(Read& read, uint64_t at) {
  uint64_t entry = 0;
  return read(at, 1, &entry) && entry >> 63;
}

// The ending program's pages: the first's are the list, later ones strike out what they lack.
template <class Read>
void learn(Pages& p, const vm::Range* ranges, int nranges, uint64_t host_page, Read read) {
  const uint32_t seen = p.programs.load(std::memory_order_relaxed);
  if (seen >= kPrograms) return;
  if (seen == 0) {
    static uint64_t entries[4096];  // (under the owner's lock)
    const uint64_t step = std::size(entries) * host_page;
    p.count = 0;
    for (int i = 0; i < nranges; ++i) {
      for (uint64_t at = ranges[i].lo; at < ranges[i].hi; at += step) {
        const size_t n = static_cast<size_t>(std::min(step, ranges[i].hi - at) / host_page);
        if (!read(at, n, entries)) return;
        for (size_t k = 0; k < n;) {
          if (!(entries[k] >> 63)) {
            ++k;
            continue;
          }
          if (p.count == kMaxPages) return;  // a large program: the next one may do
          const uint64_t page = at + k * host_page;
          p.at[p.count++] = {reinterpret_cast<void*>(page), 1};
          k = static_cast<size_t>(((page | (kRunBytes - 1)) + 1 - at) / host_page);  // the next run
        }
      }
    }
  } else {
    int kept = 0;
    for (int i = 0; i < p.count; ++i)
      if (present(read, reinterpret_cast<uint64_t>(p.at[i].iov_base))) p.at[kept++] = p.at[i];
    p.count = kept;
  }
  p.programs.store(seen + 1, std::memory_order_release);
}

inline bool ready(const Pages& p) {
  return p.programs.load(std::memory_order_acquire) >= kPrograms && p.count >= kMinPages;
}

// Best effort: a page the child has mapped otherwise by now is passed over, and one that has
// ended ends this. False where the host refuses such a read at all.
inline bool warm(const Pages& p, pid_t child) {
  char bytes[kMaxPages];
  const int n = p.count;
  for (int i = 0; i < n;) {
    const iovec local{bytes, static_cast<size_t>(n - i)};
    const ssize_t got = process_vm_readv(child, &local, 1, p.at + i, static_cast<unsigned long>(n - i), 0);
    if (got < 0 && errno != EFAULT) return errno == ESRCH;
    i += static_cast<int>(std::max<ssize_t>(got, 0)) + 1;  // (past the page that stopped it)
  }
  return true;
}

}  // namespace idroid::cache_warm
