// SPDX-License-Identifier: GPL-3.0-or-later

#include "log.h"

#include <sys/mman.h>
#include <sys/stat.h>

#include <cstring>

#include <cstdio>
#include <cstdlib>
#include <fcntl.h>
#include <unistd.h>

namespace idroid::trap {
const char* bsd_name(int n);  // gen/trap_names.inc, by syscall number
}

namespace idroid {

// Silent by default (pass --log missing,trap,... to enable): unbuffered kMissing writes
// otherwise emit hundreds of thousands of lines per boot. Fatal/crash/dump logf() lines
// are unconditional.
uint32_t g_log_mask = 0;
char g_log_only[256];
namespace {
uint32_t g_full = 0;
}
uint32_t g_log_full_mask() { return g_full; }

void log_program(const char* base) {
  if (!g_log_only[0]) return;
  if (!g_full) g_full = g_log_mask;
  constexpr uint32_t kDetail = static_cast<uint32_t>(Log::kTrap) | static_cast<uint32_t>(Log::kEnter) |
                               static_cast<uint32_t>(Log::kVm) | static_cast<uint32_t>(Log::kPath) |
                               static_cast<uint32_t>(Log::kCaller);
  bool match = false;
  size_t n = strlen(base);
  for (const char* p = g_log_only; *p;) {
    const char* e = strchr(p, ',');
    size_t len = e ? static_cast<size_t>(e - p) : strlen(p);
    if (len == n && strncmp(p, base, n) == 0) match = true;
    p += len + (e ? 1 : 0);
  }
  g_log_mask = match ? g_full : (g_full & ~kDetail);
}

namespace {
// One entry per (program, call, errno). Shared memory, so a process that forks into a guest
// sees what the ones before it recorded, and the three-print limit holds for the boot.
struct FailSlot {
  uint64_t program;  // hash of the program's path
  char name[40];     // and its base name, for the summary
  uint32_t num;
  uint32_t err;
  uint32_t count;
};
constexpr int kFailSlots = 512;
FailSlot* g_fails = nullptr;

uint64_t program_hash(const char* p) {
  uint64_t h = 1469598103934665603ull;  // FNV-1a
  for (; p && *p; ++p) h = (h ^ static_cast<uint8_t>(*p)) * 1099511628211ull;
  return h;
}
}  // namespace

void log_init_fails() {
  void* p = mmap(nullptr, sizeof(FailSlot) * kFailSlots, PROT_READ | PROT_WRITE,
                 MAP_SHARED | MAP_ANONYMOUS, -1, 0);
  if (p != MAP_FAILED) g_fails = static_cast<FailSlot*>(p);
}

void log_fail(int num, int err, const char* name, const char* program, const char* path) {
  uint64_t prog = program_hash(program);
  uint32_t shown = 0;
  if (g_fails) {
    for (int i = 0; i < kFailSlots; ++i) {
      FailSlot& s = g_fails[i];
      if (s.count && s.program == prog && static_cast<int>(s.num) == num && static_cast<int>(s.err) == err) {
        shown = s.count++;
        break;
      }
      if (!s.count) {
        s.program = prog;
        const char* base = program ? strrchr(program, '/') : nullptr;
        snprintf(s.name, sizeof s.name, "%s", base ? base + 1 : (program ? program : "?"));
        s.num = static_cast<uint32_t>(num);
        s.err = static_cast<uint32_t>(err);
        s.count = 1;
        break;
      }
    }
  }
  // The path is the one this thread resolved last: for a call that takes a path that is the
  // file it failed on, and for the rest it is the file the program was working on.
  if (shown < 3)
    logf("ikernel: fail %s(%d) = errno %d in %s%s%s%s", name, num, err, program ? program : "?",
         path && path[0] ? " path " : "", path && path[0] ? path : "",
         shown ? " (again)" : "");
}

void log_fail_summary() {
  if (!g_fails) return;
  logf("ikernel: system calls that returned an error, by program:");
  for (int i = 0; i < kFailSlots && g_fails[i].count; ++i)
    logf("  %-28s %-24s errno %-3u %u time(s)", g_fails[i].name, trap::bsd_name(static_cast<int>(g_fails[i].num)),
         g_fails[i].err, g_fails[i].count);
}

void log_init() {
  // Its own open file description in append mode when stderr is a file: guests share
  // stdout/stderr's offset and may seek it (or write over the kernel's lines).
  char link[64], path[512];
  snprintf(link, sizeof link, "/proc/self/fd/2");
  ssize_t n = readlink(link, path, sizeof path - 1);
  struct stat st;
  if (n > 0 && fstat(2, &st) == 0 && S_ISREG(st.st_mode)) {
    path[n] = 0;
    int fd = open(path, O_WRONLY | O_APPEND | O_CLOEXEC);
    if (fd >= 0) {
      dup3(fd, kLogFd, O_CLOEXEC);
      close(fd);
      return;
    }
  }
  dup3(2, kLogFd, O_CLOEXEC);
}

bool is_log_file(int fd, const char* path) {
  struct stat a, b;
  if (fstat(kLogFd, &a) != 0 || !S_ISREG(a.st_mode)) return false;
  int r = path ? stat(path, &b) : fstat(fd, &b);
  return r == 0 && a.st_dev == b.st_dev && a.st_ino == b.st_ino;
}

void vlogf(const char* fmt, va_list ap) {
  char buf[4608];
  int n = vsnprintf(buf, sizeof buf - 1, fmt, ap);
  if (n < 0) return;
  if (n > static_cast<int>(sizeof buf) - 2) n = sizeof buf - 2;
  if (n == 0 || buf[n - 1] != '\n') buf[n++] = '\n';
  ssize_t ignored = write(kLogFd, buf, n);
  (void)ignored;
}

void logf(const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  vlogf(fmt, ap);
  va_end(ap);
}

void fatal(const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  logf("ikernel: fatal:");
  vlogf(fmt, ap);
  va_end(ap);
  _exit(134);
}

}  // namespace idroid
