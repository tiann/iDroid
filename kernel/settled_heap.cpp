// SPDX-License-Identifier: GPL-3.0-or-later
#include "settled_heap.h"

#include <malloc.h>
#include <sys/mman.h>
#include <sys/syscall.h>
#include <unistd.h>

#include <cstdint>
#include <cstdlib>
#include <new>

namespace idroid::settled {
namespace {
// Set before the objects are there and never taken back: any thread may free one.
uintptr_t g_lo = 0, g_hi = 0;
uintptr_t g_next = 0;
thread_local bool t_filling = false;

void* take(size_t n) {
  const uintptr_t at = (g_next + 15) & ~uintptr_t{15};
  if (n > g_hi - at || at > g_hi) return nullptr;
  g_next = at + n;
  return reinterpret_cast<void*>(at);
}
}  // namespace

Fill::Fill(size_t room) {
  const size_t page = static_cast<size_t>(sysconf(_SC_PAGESIZE));
  room = (room + page - 1) & ~(page - 1);
  fd_ = static_cast<int>(syscall(SYS_memfd_create, "ikernel-settled", 1 /* MFD_CLOEXEC */));
  if (fd_ < 0) return;
  void* p = ftruncate(fd_, static_cast<off_t>(room)) == 0
                ? mmap(nullptr, room, PROT_READ | PROT_WRITE, MAP_SHARED, fd_, 0)
                : MAP_FAILED;
  if (p == MAP_FAILED) {
    close(fd_);
    fd_ = -1;
    return;
  }
  g_lo = g_next = reinterpret_cast<uintptr_t>(p);
  g_hi = g_lo + room;
  t_filling = true;
}

Fill::~Fill() {
  if (fd_ < 0) return;
  t_filling = false;
  const size_t page = static_cast<size_t>(sysconf(_SC_PAGESIZE));
  const uintptr_t end = (g_next + page - 1) & ~(page - 1);
  if (end < g_hi) munmap(reinterpret_cast<void*>(end), g_hi - end);
  g_hi = end;
  // The same bytes at the same place. Left shared, a process would see what another wrote.
  if (end > g_lo && mmap(reinterpret_cast<void*>(g_lo), end - g_lo, PROT_READ | PROT_WRITE,
                         MAP_PRIVATE | MAP_FIXED, fd_, 0) == MAP_FAILED)
    abort();
  close(fd_);
}

bool holds(const void* p) {
  const uintptr_t a = reinterpret_cast<uintptr_t>(p);
  return a >= g_lo && a < g_hi;
}

void give_heap_back() {
#ifdef M_PURGE
  mallopt(M_PURGE, 0);
#endif
}

}  // namespace idroid::settled

// The other forms of new and delete come to these two. Weak, as the C++ library's are: a test
// that counts objects has its own.
[[gnu::weak]] void* operator new(size_t n) {
  if (idroid::settled::t_filling)
    if (void* p = idroid::settled::take(n)) return p;
  if (void* p = malloc(n ? n : 1)) return p;
#if defined(__cpp_exceptions)
  throw std::bad_alloc();
#else
  abort();
#endif
}

[[gnu::weak]] void operator delete(void* p) noexcept {
  if (!idroid::settled::holds(p)) free(p);
}
