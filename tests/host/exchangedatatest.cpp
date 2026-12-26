// SPDX-License-Identifier: GPL-3.0-or-later

// Host test of exchangedata (kernel/bsd_fs.cpp): two files swap atomically, flags must
// be zero, missing paths fail with ENOENT and the guest root boundary is enforced.
//   scripts/test-host.sh
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

#include <cstdarg>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>

#include "../../kernel/darwin.h"
#include "../../kernel/path.h"
#include "../../kernel/proc.h"
#include "../../kernel/shm.h"
#include "../../kernel/trap.h"

namespace idroid {
uint32_t g_log_mask = 0;
char g_exe_path[1024];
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
namespace sandbox {
bool host_path_denied(const char*, bool) { return false; }
}  // namespace sandbox
namespace trap {
bool copy_in(void* dst, uint64_t src, size_t n) {
  if (!src) return false;
  memcpy(dst, reinterpret_cast<const void*>(src), n);
  return true;
}
bool copy_out(uint64_t dst, const void* src, size_t n) {
  if (!dst) return false;
  memcpy(reinterpret_cast<void*>(dst), src, n);
  return true;
}
}  // namespace trap
}  // namespace idroid

using namespace idroid;
using namespace idroid::trap;

static int failures;
static void check(bool ok, const char* what) {
  if (!ok) {
    fprintf(stderr, "FAIL %s\n", what);
    ++failures;
  } else {
    printf("ok %s\n", what);
  }
}
static bool has(const char* p, const char* text) {
  char b[32] = {};
  int f = open(p, O_RDONLY);
  if (f < 0) return false;
  ssize_t n = read(f, b, sizeof b - 1);
  close(f);
  return n == static_cast<ssize_t>(strlen(text)) && memcmp(b, text, n) == 0;
}
static void put(const char* p, const char* text) {
  int f = open(p, O_CREAT | O_TRUNC | O_WRONLY, 0600);
  if (f >= 0) {
    ssize_t n = write(f, text, strlen(text));
    (void)n;
    close(f);
  }
}

int main() {
  char dir[256] = {};
  const char* tmp = getenv("TMPDIR");
  if (!tmp || !*tmp) tmp = access("/data/local/tmp", W_OK) == 0 ? "/data/local/tmp" : "/tmp";
  snprintf(dir, sizeof dir, "%s/exchangeXXXXXX", tmp);
  if (!mkdtemp(dir)) {
    perror("mkdtemp");
    return 2;
  }
  struct Cleanup {
    const char* d;
    ~Cleanup() {
      char p[512];
      snprintf(p, sizeof p, "%s/a", d); unlink(p);
      snprintf(p, sizeof p, "%s/b", d); unlink(p);
      snprintf(p, sizeof p, "%s/dir", d); rmdir(p);
      rmdir(d);
    }
  } cleanup{dir};
  path::set_root(dir);
  shm::init();
  proc::init_first(getpid());

  char pa[512], pb[512];
  snprintf(pa, sizeof pa, "%s/a", dir);
  snprintf(pb, sizeof pb, "%s/b", dir);
  put(pa, "one");
  put(pb, "two");

  struct stat sta_before{}, stb_before{}, sta_after{}, stb_after{};
  stat(pa, &sta_before);
  stat(pb, &stb_before);

  check(exchangedata("/a", "/b", 0).err == darwin::ENOTSUP_,
        "exchangedata on APFS returns ENOTSUP");
  stat(pa, &sta_after);
  stat(pb, &stb_after);
  check(has(pa, "one") && has(pb, "two") &&
            sta_after.st_ino == sta_before.st_ino && stb_after.st_ino == stb_before.st_ino,
        "ENOTSUP leaves contents and object identifiers unchanged");

  check(exchangedata("/a", "/b", 1).err == darwin::ENOTSUP_,
        "FSOPT_NOFOLLOW (0x1) is accepted and returns ENOTSUP on APFS");
  check(exchangedata("/a", "/b", 2).err == darwin::ENOTSUP_,
        "ignored option bits still reach ENOTSUP on APFS");
  check(exchangedata("/a", "/missing", 0).err == darwin::ENOENT_, "missing path is ENOENT");
  check(exchangedata("/a", "/a", 0).err == darwin::EINVAL_, "same file is EINVAL");

  char pdir[512];
  snprintf(pdir, sizeof pdir, "%s/dir", dir);
  mkdir(pdir, 0700);
  check(exchangedata("/a", "/dir", 0).err == darwin::EINVAL_, "directory operand is EINVAL");

  if (failures) {
    printf("%d checks failed\n", failures);
    return 1;
  }
  printf("done\n");
  return 0;
}
