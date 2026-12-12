// SPDX-License-Identifier: GPL-3.0-or-later

// The file calls the firmware's fileproviderd makes: copyfile(3) in its states, delete(2),
// exchangedata(2), listxattr(2) and the vnode watch (EVFILT_VNODE), which is how a file
// provider learns that a file it shows has changed.
#include <fcntl.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <copyfile.h>
#include <sys/event.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <sys/xattr.h>
#include <unistd.h>

static int bad;

static void check(bool ok, const char* what) {
  printf("%s %s\n", ok ? "ok  " : "FAIL", what);
  if (!ok) ++bad;
}

static void write_file(const char* path, const char* text, mode_t mode) {
  int fd = open(path, O_CREAT | O_WRONLY | O_TRUNC, mode);
  if (fd < 0) { perror(path); exit(2); }
  if (write(fd, text, strlen(text)) != (ssize_t)strlen(text)) { perror("write"); exit(2); }
  close(fd);
}

static char* slurp(const char* path) {
  static char buf[256];
  int fd = open(path, O_RDONLY);
  if (fd < 0) return NULL;
  ssize_t n = read(fd, buf, sizeof buf - 1);
  close(fd);
  if (n < 0) return NULL;
  buf[n] = 0;
  return buf;
}

int main(void) {
  system("rm -rf /tmp/fileops-test");
  mkdir("/tmp/fileops-test", 0755);

  // copyfile(3): COPYFILE_ALL copies the bytes, the mode and the times.
  write_file("/tmp/fileops-test/a", "hello", 0640);
  struct timeval times[2] = {{1000000, 0}, {2000000, 0}};
  utimes("/tmp/fileops-test/a", times);
  int r = copyfile("/tmp/fileops-test/a", "/tmp/fileops-test/b", NULL, COPYFILE_ALL);
  struct stat a, b;
  stat("/tmp/fileops-test/a", &a);
  stat("/tmp/fileops-test/b", &b);
  check(r == 0 && b.st_size == 5 && (b.st_mode & 0777) == 0640, "copyfile ALL: bytes and mode");
  check(b.st_mtimespec.tv_sec == a.st_mtimespec.tv_sec, "copyfile ALL: the source's time");
  char* copied = slurp("/tmp/fileops-test/b");
  check(copied && !strcmp(copied, "hello"), "copyfile ALL: contents");

  // COPYFILE_DATA alone leaves the destination's own metadata; COPYFILE_METADATA without
  // COPYFILE_DATA makes the file without its bytes.
  r = copyfile("/tmp/fileops-test/a", "/tmp/fileops-test/c", NULL, COPYFILE_DATA);
  stat("/tmp/fileops-test/c", &b);
  check(r == 0 && b.st_size == 5, "copyfile DATA: bytes only");
  r = copyfile("/tmp/fileops-test/a", "/tmp/fileops-test/d", NULL, COPYFILE_METADATA);
  stat("/tmp/fileops-test/d", &b);
  check(r == 0 && b.st_size == 0 && (b.st_mode & 0777) == 0640, "copyfile METADATA: no bytes");

  // COPYFILE_EXCL refuses a name taken, and COPYFILE_UNLINK takes it instead.
  r = copyfile("/tmp/fileops-test/a", "/tmp/fileops-test/b", NULL, COPYFILE_ALL | COPYFILE_EXCL);
  check(r != 0, "copyfile EXCL: refused an existing name");
  r = copyfile("/tmp/fileops-test/a", "/tmp/fileops-test/b", NULL, COPYFILE_ALL | COPYFILE_UNLINK);
  check(r == 0, "copyfile UNLINK: replaced it");

  // delete(2): a file goes, and so does an empty directory.
  mkdir("/tmp/fileops-test/dir", 0755);
  check(delete("/tmp/fileops-test/dir") == 0, "delete: an empty directory");
  check(delete("/tmp/fileops-test/c") == 0, "delete: a file");
  check(access("/tmp/fileops-test/c", F_OK) != 0, "delete: it is gone");

  // exchangedata(2): the two files trade places.
  write_file("/tmp/fileops-test/x", "one", 0644);
  write_file("/tmp/fileops-test/y", "two", 0644);
  r = exchangedata("/tmp/fileops-test/x", "/tmp/fileops-test/y", 0);
  check(r == 0 && !strcmp(slurp("/tmp/fileops-test/x"), "two") && !strcmp(slurp("/tmp/fileops-test/y"), "one"),
        "exchangedata: the files traded places");

  // listxattr(2): the names come back NUL-separated, and only those this system's caller
  // may see; an attribute set through setxattr is one of them.
  r = setxattr("/tmp/fileops-test/a", "com.idroid.test", "v", 1, 0, 0);
  char names[1024];
  ssize_t n = r == 0 ? listxattr("/tmp/fileops-test/a", names, sizeof names, 0) : -1;
  bool found = false;
  for (ssize_t i = 0; n > 0 && i < n; i += (ssize_t)strlen(names + i) + 1)
    if (!strcmp(names + i, "com.idroid.test")) found = true;
  check(r == 0 && n > 0 && found, "listxattr: names the attribute set");
  check(listxattr("/tmp/fileops-test/a", NULL, 0, 0) == n, "listxattr: the size first");

  // EVFILT_VNODE: a write to the file the descriptor is open on wakes the kqueue.
  int kq = kqueue();
  int fd = open("/tmp/fileops-test/a", O_RDONLY);
  struct kevent change, event;
  EV_SET(&change, fd, EVFILT_VNODE, EV_ADD | EV_ENABLE | EV_CLEAR, NOTE_WRITE, 0, NULL);
  r = kevent(kq, &change, 1, NULL, 0, NULL);
  check(r == 0, "EVFILT_VNODE: registered");
  write_file("/tmp/fileops-test/a", "changed", 0640);
  // A kqueue's own descriptor is not the file's: the event comes to this one.
  struct timespec wait = {2, 0};
  r = kevent(kq, NULL, 0, &event, 1, &wait);
  check(r == 1 && event.filter == EVFILT_VNODE && (event.fflags & NOTE_WRITE), "EVFILT_VNODE: a write woke it");
  close(fd);
  close(kq);

  printf(bad ? "FAILED\n" : "done\n");
  return bad != 0;
}
