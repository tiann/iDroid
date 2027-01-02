// SPDX-License-Identifier: GPL-3.0-or-later

// kernel/cache_warm.h: which pages the first programs have in common, and that a parent's read of
// them maps them in its child.
#include "../../kernel/cache_warm.h"

#include <fcntl.h>
#include <signal.h>
#include <sys/mman.h>
#include <sys/wait.h>

#include <algorithm>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <set>
#include <string>

using namespace idroid;

namespace {

int g_failed;
#define CHECK(x) \
  do { \
    if (!(x)) printf("FAIL %s:%d: %s\n", __FILE__, __LINE__, #x), ++g_failed; \
  } while (0)

constexpr uint64_t kPage = 4096;  // of the made-up programs
constexpr uint64_t kRun = cache_warm::kRunBytes / kPage;

// A program that has these pages.
struct Has {
  const std::set<uint64_t>& pages;
  bool operator()(uint64_t at, size_t n, uint64_t* out) const {
    for (size_t i = 0; i < n; ++i) out[i] = pages.count(at + i * kPage) ? 1ull << 63 : 1ull << 61;
    return true;
  }
};

cache_warm::Pages g_pages;

uint64_t at(int i) { return reinterpret_cast<uint64_t>(g_pages.at[i].iov_base); }

void learning() {
  const vm::Range ranges[] = {{0x100000000, 0x100000000 + 70000 * kPage}, {0x200000000, 0x200000000 + 32 * kPage}};
  auto& p = g_pages;
  // A program with more than the list takes is not the first.
  std::set<uint64_t> large;
  for (uint64_t i = 0; i <= cache_warm::kMaxPages; ++i) large.insert(ranges[0].lo + i * kRun * kPage);
  cache_warm::learn(p, ranges, 2, kPage, Has{large});
  CHECK(p.programs == 0);

  // One page of each run of 16, whatever part of the run is there.
  std::set<uint64_t> first;
  for (uint64_t run = 0; run < 40; ++run)
    for (uint64_t k = run ? 0 : 3; k < 16; ++k) first.insert(ranges[0].lo + (run * 100 * 16 + k) * kPage);
  first.insert(ranges[1].lo + 31 * kPage);
  cache_warm::learn(p, ranges, 2, kPage, Has{first});
  CHECK(p.programs == 1 && p.count == 41);
  CHECK(at(0) == ranges[0].lo + 3 * kPage && at(1) == ranges[0].lo + 1600 * kPage);
  CHECK(at(40) == ranges[1].lo + 31 * kPage);
  CHECK(!cache_warm::ready(p));

  // Each later program strikes out what it lacks, and adds nothing.
  auto second = first;
  second.erase(ranges[0].lo + 1600 * kPage);
  second.insert(ranges[1].lo);
  cache_warm::learn(p, ranges, 2, kPage, Has{second});
  CHECK(p.programs == 2 && p.count == 40 && at(1) == ranges[0].lo + 3200 * kPage);
  // A pagemap that cannot be read is no program without pages.
  cache_warm::Pages unread;
  memset(static_cast<void*>(&unread), 0, sizeof unread);
  cache_warm::learn(unread, ranges, 2, kPage, [](uint64_t, size_t, uint64_t*) { return false; });
  CHECK(unread.programs == 0);
  // Pages of 16 KiB: four to a run.
  const vm::Range one{0x100000000, 0x100000000 + 2 * cache_warm::kRunBytes};
  int asked = 0;
  cache_warm::learn(unread, &one, 1, 16384, [&](uint64_t, size_t n, uint64_t* out) {
    asked += static_cast<int>(n);
    std::fill_n(out, n, 1ull << 63);
    return true;
  });
  CHECK(asked == 8 && unread.count == 2);
  CHECK(reinterpret_cast<uint64_t>(unread.at[1].iov_base) == one.lo + cache_warm::kRunBytes);

  while (p.programs < cache_warm::kPrograms) cache_warm::learn(p, ranges, 2, kPage, Has{second});
  CHECK(cache_warm::ready(p) && p.count == 40);
  cache_warm::learn(p, ranges, 2, kPage, Has{{}});  // done: the list stays
  CHECK(p.count == 40);
}

// 1: mapped there, 0: not, -1: this host does not say.
int mapped_in(pid_t pid, uint64_t page) {
  char name[64];
  snprintf(name, sizeof name, "/proc/%d/pagemap", pid);
  const int fd = open(name, O_RDONLY | O_CLOEXEC);
  uint64_t entry = 0;
  const bool ok = fd >= 0 && pread(fd, &entry, 8, static_cast<off_t>(page / static_cast<uint64_t>(getpagesize()) * 8)) == 8;
  if (fd >= 0) close(fd);
  return ok ? static_cast<int>(entry >> 63) : -1;
}

void warming() {
  constexpr uint64_t kLen = 64 * cache_warm::kRunBytes;
  const int fd = memfd_create("cachewarmtest", MFD_CLOEXEC);
  CHECK(fd >= 0 && ftruncate(fd, kLen) == 0);
  for (uint64_t at = 0; at < kLen; at += 4096) CHECK(pwrite(fd, "x", 1, static_cast<off_t>(at)) == 1);
  auto* m = static_cast<char*>(mmap(nullptr, kLen, PROT_READ, MAP_PRIVATE, fd, 0));
  if (g_failed || m == MAP_FAILED) {
    CHECK(m != MAP_FAILED);
    return;
  }
  auto& p = g_pages;
  p.count = 0;
  for (int i = 0; i < 64; ++i) p.at[p.count++] = {m + static_cast<uint64_t>(i) * cache_warm::kRunBytes, 1};
  munmap(m + 10 * cache_warm::kRunBytes, static_cast<size_t>(getpagesize()));  // one the child has not
  const pid_t child = fork();
  if (child == 0) {
    pause();
    _exit(0);
  }
  CHECK(child > 0);
  if (child < 0) return;  // (kill(-1) would be everyone)
  const int before = mapped_in(child, at(5));
  if (before < 0) printf("no pagemap here: whether the pages are mapped is not checked\n");
  CHECK(before <= 0);
  CHECK(cache_warm::warm(p, child));
  for (int i = 0; before == 0 && i < 64; ++i) CHECK(mapped_in(child, at(i)) == (i != 10));
  kill(child, SIGKILL);
  waitpid(child, nullptr, 0);
  CHECK(cache_warm::warm(p, child));  // gone: nothing to do, and no reason to stop for good
}

}  // namespace

int main() {
  learning();
  warming();
  printf(g_failed ? "%d FAILED\n" : "ok\n", g_failed);
  return g_failed != 0;
}
