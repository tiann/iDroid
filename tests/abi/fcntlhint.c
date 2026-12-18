// SPDX-License-Identifier: GPL-3.0-or-later

// fcntl(2)'s hints about a file's reading and writing (F_NOCACHE, F_RDAHEAD, F_FULLFSYNC,
// F_BARRIERFSYNC) are of a file: not of a pipe, a socket or a descriptor that is not open.

#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/socket.h>
#include <sys/stat.h>

#include "abi.h"

static void all(const char* what, int fd) {
  static const struct { const char* name; int cmd; int arg; } hints[] = {
    {"F_NOCACHE", F_NOCACHE, 1}, {"F_RDAHEAD", F_RDAHEAD, 1},
    {"F_FULLFSYNC", F_FULLFSYNC, 0}, {"F_BARRIERFSYNC", F_BARRIERFSYNC, 0},
  };
  for (unsigned i = 0; i < sizeof hints / sizeof *hints; i++) {
    char key[64];
    snprintf(key, sizeof key, "%s of %s", hints[i].name, what);
    int r = fcntl(fd, hints[i].cmd, hints[i].arg);
    REC(key, "r=%d errno=%d", r, r < 0 ? errno : 0);
  }
}

int main(void) {
  char dir[] = "/tmp/fcntlhint.XXXXXX";
  if (!mkdtemp(dir) || chdir(dir)) return 1;
  int file = open("file", O_CREAT | O_RDWR, 0644);
  int pair[2], socks[2];
  if (file < 0 || pipe(pair) || socketpair(AF_UNIX, SOCK_STREAM, 0, socks) || mkfifo("fifo", 0644)) return 1;
  int fifo = open("fifo", O_RDWR);
  int folder = open(".", O_RDONLY);
  int closed = dup(file);
  if (fifo < 0 || folder < 0 || closed < 0 || close(closed)) return 1;
  all("a file", file);
  all("a directory", folder);
  all("a named pipe", fifo);
  all("a pipe", pair[0]);
  all("a socket", socks[0]);
  all("a closed descriptor", closed);
  unlink("fifo");
  unlink("file");
  chdir("/");
  rmdir(dir);
  ABI_END();
  return 0;
}
