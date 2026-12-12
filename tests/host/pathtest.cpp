// SPDX-License-Identifier: GPL-3.0-or-later

// Host test of path::resolve (built for Android, run on the device): "." and ".." are
// looked up inside a directory, as XNU's namei does, so a path prefix that is a file is
// ENOTDIR and one that is not there ENOENT; symbolic links are resolved before them.
// A guest path keeps what the file system call decides on too: a path that ends in a
// slash names a directory, and the host lookup only knows that if the slash is still
// there when it sees it.
//   scripts/test-host.sh
#include <cerrno>
#include <cstdarg>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <string>
#include <sys/stat.h>
#include <unistd.h>

#include <cerrno>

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

// What a check that passes a resolved host path around carries.
static char g_host[path::kMax];

static void check(bool ok, const char* what, const char* detail = "") {
  if (ok) {
    printf("ok %s\n", what);
  } else {
    fprintf(stderr, "FAIL %s%s%s\n", what, detail[0] ? " -> " : "", detail);
    ++failures;
  }
}

static bool ends_with(const char* s, const char* end) {
  size_t n = strlen(s), m = strlen(end);
  return n >= m && strcmp(s + n - m, end) == 0;
}

// Resolves p, then opens the host path; the errno (0 when it opened) is the result.
static int resolve_open(const char* p, bool follow, char* host, int flags = O_RDONLY) {
  int e = path::resolve(p, follow, host);
  if (e) return e;
  int fd = open(host, flags);
  int result = fd < 0 ? errno : 0;
  if (fd >= 0) close(fd);
  return result;
}

// Resolves path; it has to fail with want (0: succeed), into host_want when given.
static void expect(const char* path_want, int want, const char* host_want = nullptr,
                   bool follow = true) {
  char host[path::kMax];
  int e = path::resolve(path_want, follow, host);
  if (e != want) {
    fprintf(stderr, "FAIL %s: errno %d, want %d\n", path_want, e, want);
    ++failures;
  } else if (want == 0 && host_want && strcmp(host, host_want) != 0) {
    fprintf(stderr, "FAIL %s: host %s, want %s\n", path_want, host, host_want);
    ++failures;
  } else {
    printf("ok %s\n", path_want);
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

  // A file with a trailing slash is not a directory, and the lookup says so.
  path::chdir("/");
  char* host = g_host;
  check(resolve_open("dir/file/", true, host) == ENOTDIR, "open dir/file/ is ENOTDIR", host);
  check(ends_with(host, "/dir/file/"), "dir/file/ keeps its slash", host);
  // So is a link to one: the slash makes the link the directory it names.
  at("/linkfile", p); symlink("dir/file", p);
  check(resolve_open("linkfile/", true, host) == ENOTDIR, "open linkfile/ is ENOTDIR", host);
  check(ends_with(host, "/dir/file/"), "linkfile/ resolves through the link", host);
  // A directory with a slash is one.
  check(resolve_open("dir/", true, host, O_RDONLY | O_DIRECTORY) == 0, "open dir/ works", host);
  // Without a slash nothing changes.
  check(resolve_open("dir/file", true, host) == 0, "open dir/file works", host);
  check(ends_with(host, "/dir/file"), "dir/file has no slash added", host);
  // Many slashes are one.
  check(resolve_open("dir//", true, host, O_RDONLY | O_DIRECTORY) == 0, "open dir// works", host);
  check(ends_with(host, "/dir/") && !ends_with(host, "//"), "dir// has one slash", host);
  // The operations that do not follow a last link still see the slash: unlink(2) of
  // "linkfile/" fails ENOTDIR, and the link stays.
  {
    int e = path::resolve("linkfile/", false, host);
    if (e) check(false, "resolve linkfile/ without following", strerror(e));
    else {
      int r = unlink(host);
      bool notdir = r != 0 && errno == ENOTDIR;
      check(notdir, "unlink linkfile/ is ENOTDIR",
            notdir ? "" : (r == 0 ? "unlinked" : strerror(errno)));
      struct stat st;
      at("/linkfile", p);
      check(lstat(p, &st) == 0, "the link is still there");
    }
  }
  // A new name with a slash can still be made: mkdir(2) makes the directory.
  {
    int e = path::resolve("new/", false, host);
    if (e) check(false, "resolve new/", strerror(e));
    else {
      check(ends_with(host, "/new/"), "new/ keeps its slash", host);
      int r = mkdir(host, 0755);
      check(r == 0, "mkdir new/ works", r == 0 ? "" : strerror(errno));
    }
  }
  // The root itself is already a slash.
  {
    int e = path::resolve("/", true, host);
    check(e == 0 && ends_with(host, "/") && !ends_with(host, "//"), "the root has one slash",
          e ? strerror(e) : host);
  }

  // Clean up.
  at("/dir/file", p); unlink(p);
  at("/linkfile", p); unlink(p);
  at("/link", p); unlink(p);
  at("/new", p); rmdir(p);
  at("/dir/sub", p); rmdir(p);
  at("/dir", p); rmdir(p);
  at("/other", p); rmdir(p);
  rmdir(root);

  if (failures) {
    fprintf(stderr, "pathtest: %d failed\n", failures);
    return 1;
  }
  printf("pathtest: all ok\n");
  return 0;
}
