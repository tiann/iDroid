// SPDX-License-Identifier: GPL-3.0-or-later

// Host test of path::resolve (built for Android, run on the device): "." and ".." are
// looked up inside a directory, as XNU's namei does, so a path prefix that is a file is
// ENOTDIR and one that is not there ENOENT; symbolic links are resolved before them.
//   scripts/test-host.sh
#include <cerrno>
#include <cstdarg>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <sys/stat.h>
#include <unistd.h>

#include "../../kernel/darwin.h"
#include "../../kernel/path.h"

namespace idroid {
uint32_t g_log_mask = 0;
void logf(const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  vfprintf(stderr, fmt, ap);
  va_end(ap);
  fputc(10, stderr);
}
[[noreturn]] void fatal(const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  vfprintf(stderr, fmt, ap);
  va_end(ap);
  abort();
}
}  // namespace idroid

using namespace idroid;

static int failures;

// Resolves path; it has to fail with want (0: succeed), into host_want when given, and to
// report want_nofollow (when not -1) as whether the path asked for its last link not to be
// followed.
static void expect(const char* path, int want, const char* host_want = nullptr, bool follow = true,
                   int want_nofollow = -1) {
  char host[path::kMax];
  bool nofollow = false;
  int e = path::resolve(path, follow, host, nullptr, nullptr, &nofollow);
  if (e != want) {
    fprintf(stderr, "FAIL %s: errno %d, want %d\n", path, e, want);
    ++failures;
  } else if (want == 0 && host_want && strcmp(host, host_want) != 0) {
    fprintf(stderr, "FAIL %s: host %s, want %s\n", path, host, host_want);
    ++failures;
  } else if (want_nofollow >= 0 && nofollow != (want_nofollow != 0)) {
    fprintf(stderr, "FAIL %s: nofollow %d, want %d\n", path, nofollow, want_nofollow);
    ++failures;
  } else {
    printf("ok %s\n", path);
  }
}

// Linux CI normally permits link(2). Exercise the same fallback as a denied Android link.
static bool cache_links() {
  std::string cache = std::string(path::root()) + "/NetworkCache";
  std::string blobs = cache + "/Blobs", records = cache + "/Records";
  std::string hash = blobs + "/hash", record = records + "/key-blob", other = records + "/other-blob";
  if (mkdir(cache.c_str(), 0700) || mkdir(blobs.c_str(), 0700) || mkdir(records.c_str(), 0700)) return false;
  FILE* f = fopen(hash.c_str(), "w");
  if (!f) return false;
  fputs("body", f);
  fclose(f);

  char body[path::kMax];
  auto check = [&](const char* guest, unsigned links) {
    struct stat st;
    if (path::resolve(guest, true, body) || stat(body, &st)) return false;
    darwin::apply_guest_mode(st, body, -1);
    return st.st_nlink == links && st.st_size == 4;
  };
  const char* source = "/NetworkCache/Blobs/hash";
  bool ok = path::link_fallback(hash.c_str(), record.c_str(), EACCES) == 0 && check(source, 2);
  if (ok) ok = path::link_fallback(body, other.c_str(), EPERM) == 0 && check(source, 3);
  if (ok) ok = check("/NetworkCache/Records/key-blob", 3);
  if (path::unlink_file(record.c_str()) || !check(source, 2)) ok = false;
  if (path::unlink_file(other.c_str()) || !check(source, 1)) ok = false;
  if (path::unlink_file(hash.c_str()) || access(body, F_OK) == 0 || errno != ENOENT) ok = false;
  rmdir((blobs + "/.idroid").c_str());
  rmdir(blobs.c_str());
  rmdir(records.c_str());
  rmdir(cache.c_str());
  return ok;
}

int main() {
  const char* tmp = getenv("TMPDIR");
  if (!tmp || !*tmp) tmp = access("/data/local/tmp", W_OK) == 0 ? "/data/local/tmp" : "/tmp";
  char root[path::kMax], p[path::kMax], want[path::kMax];
  snprintf(root, sizeof root, "%s/pathtest.XXXXXX", tmp);
  if (!mkdtemp(root)) {
    perror("mkdtemp");
    return 2;
  }
  auto at = [&](const char* rel, char* out) { snprintf(out, path::kMax, "%s%s", root, rel); };
  at("/dir", p); mkdir(p, 0755);
  at("/dir/sub", p); mkdir(p, 0755);
  at("/dir/file", p); if (FILE* f = fopen(p, "w")) fclose(f);
  at("/other", p); mkdir(p, 0755);
  at("/link", p); symlink("dir", p);
  path::set_root(root);
  if (!cache_links()) {
    fprintf(stderr, "FAIL NetworkCache blob links\n");
    ++failures;
  }

  // A path through directories: "." and ".." take back what they follow.
  at("/dir/file", want);
  expect("/dir/sub/../file", 0, want);
  at("/dir", want);
  expect("/dir/../dir", 0, want);
  expect("/dir/sub/../../dir", 0, want);
  // The guest's "/" is the root and a slash: resolve keeps it as root + "/".
  snprintf(want, sizeof want, "%s/", root);
  expect("/..", 0, want);
  expect("/.", 0, want);

  // What ".." follows must be a directory, as XNU's namei checks: a file is ENOTDIR,
  // and a component that is not there is ENOENT, never skipped over.
  expect("/dir/file/..", darwin::ENOTDIR_);
  expect("/dir/file/.", darwin::ENOTDIR_);
  expect("/dir/file/.", darwin::ENOTDIR_, nullptr, false);
  expect("/missing/../dir", darwin::ENOENT_);

  // A symbolic link is resolved first: ".." is the target's.
  at("/dir/file", want);
  expect("/link/../dir/file", 0, want);

  // Relative paths start from the working directory, which is a directory too.
  if (path::chdir("/dir")) {
    fprintf(stderr, "FAIL chdir /dir\n");
    ++failures;
  } else {
    at("/dir/file", want);
    expect("sub/../file", 0, want);
    snprintf(want, sizeof want, "%s/", root);
    expect("..", 0, want);
  }

  // "/.nofollow/" is the guest's way of saying the last component is not a link: the path
  // under it is the path, and a link there is what the caller wanted to see, not to follow.
  // The resolver also says so, because the host call has to be told too - open(2) with
  // O_NOFOLLOW, stat(2)'s lstat - or it would follow the link itself. The two lines below
  // are the same call with and without the prefix: only one of them follows the link.
  at("/dir/file", want);
  expect("/.nofollow/dir/file", 0, want, true, 1);
  at("/dir", want);  // a link followed is the file it names
  expect("/link", 0, want, true, 0);
  at("/link", want);  // and one left alone is the link itself
  expect("/.nofollow/link", 0, want, true, 1);
  at("/dir", want);
  expect("/.nofollow/link/../dir", 0, want, true, 1);  // ".." is the link's target's
  at("/dir/file", want);
  expect("/.nofollow/dir/../dir/file", 0, want);
  expect("/.nofollow/missing", 0, nullptr);  // resolve does not look: the host call reports it
  // A lookup that may not pass through a link anywhere stops at one in the middle, as XNU
  // answers FSOPT_NOFOLLOW_ANY: the flag is what makes the difference, not the path.
  {
    char through[path::kMax];
    at("/dir/file", want);
    if (path::resolve("/link/file", true, through) != 0 || strcmp(through, want) != 0) {
      fprintf(stderr, "FAIL /link/file: a link on the way is followed by default\n");
      ++failures;
    }
    if (path::resolve("/link/file", true, through, nullptr, nullptr, nullptr, true) != darwin::ELOOP_) {
      fprintf(stderr, "FAIL /link/file: no link anywhere\n");
      ++failures;
    }
    at("/dir/file", want);
    if (path::resolve("/dir/sub/../file", true, through, nullptr, nullptr, nullptr, true) != 0 ||
        strcmp(through, want) != 0) {
      fprintf(stderr, "FAIL /dir/sub/../file: no link anywhere, and none\n");
      ++failures;
    }
  }
  // The name alone is not the prefix: it is an ordinary component, which is not there.
  snprintf(want, sizeof want, "%s/.nofollow", root);
  expect("/.nofollow", 0, want, true, 0);

  // Clean up.
  at("/dir/file", p); unlink(p);
  at("/dir/sub", p); rmdir(p);
  at("/dir", p); rmdir(p);
  at("/link", p); unlink(p);
  at("/other", p); rmdir(p);
  rmdir(root);

  if (failures) {
    fprintf(stderr, "pathtest: %d failed\n", failures);
    return 1;
  }
  printf("pathtest: all ok\n");
  return 0;
}
