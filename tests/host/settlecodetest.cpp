// SPDX-License-Identifier: GPL-3.0-or-later

// Code rewritten in the shared cache goes into a memory file before a fork (vm::settle_code):
// the same instructions at the same addresses, in few mappings, with nothing left of the
// process's own memory there. Code that is not the cache's is left alone: a plugin's may be
// unmapped by then.
//   scripts/test-host.sh
#include <sys/mman.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>

#include <cstdarg>
#include <cstdio>
#include <cstdlib>
#include <cstring>

#include "../../kernel/identity.h"
#include "../../kernel/log.h"
#include "../../kernel/memobj.h"
#include "../../kernel/vm.h"

namespace idroid {

uint32_t g_log_mask = 0;
void logf(const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  vfprintf(stderr, fmt, ap);
  va_end(ap);
  fputc('\n', stderr);
}
[[noreturn]] void fatal(const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  vfprintf(stderr, fmt, ap);
  va_end(ap);
  fputc('\n', stderr);
  abort();
}

namespace identity {
bool mac() { return false; }
}  // namespace identity

namespace memobj {
bool prepare_write(uint64_t, uint64_t) { return false; }
void forget_region(uint64_t, uint64_t) {}
void note_fresh(uint64_t, uint64_t) {}
void on_unmap(uint64_t, uint64_t) {}
void on_protect(uint64_t, uint64_t, int) {}
void reset_local() {}
bool region(uint64_t, Region*) { return false; }
}  // namespace memobj

}  // namespace idroid

using namespace idroid;

static int failures;

static void check(bool ok, const char* what) {
  printf("%s %s\n", ok ? "ok" : "FAIL", what);
  if (!ok) ++failures;
}

constexpr uint64_t kCache = 0x190000000ull, kPlugin = 0x350000000ull;
constexpr int kPages = 200;

struct Code { uint32_t mov, ret; };
static Code returns(int value) { return {0x52800000u | static_cast<uint32_t>(value) << 5, 0xD65F03C0u}; }  // mov w0, #value; ret
static uint64_t page(int i) { return kCache + static_cast<uint64_t>(i) * vm::kPage; }
static int call(uint64_t at) { return reinterpret_cast<int (*)()>(at)(); }

// The mappings in [lo, hi), those of rewritten code, and the pages of the process's own memory.
struct Seen { int maps, in_code, own; };
static Seen look(uint64_t lo, uint64_t hi) {
  Seen s{};
  FILE* f = fopen("/proc/self/smaps", "r");
  char line[1024];
  bool in = false;
  while (f && fgets(line, sizeof line, f)) {
    unsigned long long a, b;
    int kib;
    if (sscanf(line, "%llx-%llx ", &a, &b) == 2) {
      in = b > lo && a < hi;
      s.maps += in;
      s.in_code += in && strstr(line, "ikernel-code");
    } else if (in && sscanf(line, "Anonymous: %d kB", &kib) == 1) {
      s.own += kib / 4;
    }
  }
  if (f) fclose(f);
  return s;
}

static int g_value[kPages];
static bool all_right() {
  for (int i = 0; i < kPages; ++i)
    if (call(page(i)) != g_value[i]) return false;
  return true;
}
static void rewrite(int i, int value) {
  const Code code = returns(value);
  if (!vm::write_code(page(i), &code, sizeof code, true)) abort();
  g_value[i] = value;
}

int main() {
  const int fd = static_cast<int>(syscall(SYS_memfd_create, "cache", 1));
  if (fd < 0 || ftruncate(fd, kPages * vm::kPage)) return 1;
  for (int i = 0; i < kPages; ++i) {
    const Code code = returns(i);
    if (pwrite(fd, &code, sizeof code, static_cast<off_t>(i * vm::kPage)) != sizeof code) return 1;
    g_value[i] = i;
  }
  constexpr int kRX = PROT_READ | PROT_EXEC, kFixed = MAP_PRIVATE | MAP_FIXED_NOREPLACE;
  if (mmap(reinterpret_cast<void*>(kCache), kPages * vm::kPage, kRX, kFixed, fd, 0) == MAP_FAILED ||
      mmap(reinterpret_cast<void*>(kPlugin), 32 * vm::kPage, kRX, kFixed, fd, 0) == MAP_FAILED) {
    perror("mmap");
    return 1;
  }
  const vm::Range cache{kCache, page(kPages)};
  vm::set_ro_cache_ranges(&cache, 1);

  for (int i = 0; i < 3; ++i) rewrite(i * 2, 1000 + i);
  vm::settle_code(&cache, 1);
  check(look(cache.lo, cache.hi).in_code == 0, "a few pages stay as they are");

  for (int i = 3; i < 12; ++i) rewrite(i * 2, 1000 + i);  // 0, 2, ... 22: short gaps
  rewrite(150, 1150);                                     // far from the others
  for (int i = 0; i < 16; ++i) {
    const Code code = returns(2000 + i);
    if (!vm::write_code(kPlugin + static_cast<uint64_t>(i) * vm::kPage, &code, sizeof code, true)) return 1;
  }
  munmap(reinterpret_cast<void*>(kPlugin), 8 * vm::kPage);  // unloaded since
  check(look(cache.lo, cache.hi).own >= 13, "rewritten pages are the process's own memory");

  vm::settle_code(&cache, 1);
  const Seen s = look(cache.lo, cache.hi);
  check(s.own == 0, "none is now");
  check(s.in_code == 2 && s.maps == 4, "the near ones are one mapping, the far one another");
  check(all_right(), "every function returns what it did");
  check(look(kPlugin, kPlugin + 32 * vm::kPage).in_code == 0, "the plugin's code is left alone");
  check(call(kPlugin + 9 * vm::kPage) == 2009, "and runs");

  const pid_t pid = fork();
  if (pid == 0) {
    bool ok = all_right();
    rewrite(4, 3000);  // the child's own
    for (int i = 100; i < 110; ++i) rewrite(i, 3000 + i);
    vm::settle_code(&cache, 1);
    ok = ok && all_right() && look(cache.lo, cache.hi).own == 0;
    _exit(ok ? 0 : 1);
  }
  int status = -1;
  waitpid(pid, &status, 0);
  check(status == 0, "a child runs it, rewrites more and settles that");
  check(all_right(), "which its parent does not see");

  for (int i = 30; i < 45; ++i) rewrite(i, 4000 + i);
  vm::forget_code();
  vm::settle_code(&cache, 1);
  check(look(30 * vm::kPage + kCache, page(45)).in_code == 0, "forgotten pages are not looked at");
  if (failures) return 1;
  puts("done");
  return 0;
}
