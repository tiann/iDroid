// SPDX-License-Identifier: GPL-3.0-or-later
#include <assert.h>
#include <stdio.h>
#include <sys/event.h>
#include <sys/socket.h>
#include <unistd.h>

int main(void) {
  int s[2], q = kqueue();
  assert(q >= 0 && socketpair(AF_UNIX, SOCK_STREAM, 0, s) == 0);
  struct kevent change, event;
  struct timespec wait = {1, 0}, quiet = {0, 50000000};
  EV_SET(&change, s[0], EVFILT_WRITE, EV_ADD | EV_CLEAR, 0, 0, NULL);
  assert(kevent(q, &change, 1, &event, 1, &wait) == 1 && event.filter == EVFILT_WRITE);
  EV_SET(&change, s[0], EVFILT_READ, EV_ADD | EV_CLEAR, 0, 0, NULL);
  assert(kevent(q, &change, 1, &event, 1, &quiet) == 0);
  for (int i = 0; i < 2; ++i) {
    char c;
    assert(write(s[1], "x", 1) == 1);
    assert(kevent(q, NULL, 0, &event, 1, &wait) == 1 && event.filter == EVFILT_READ);
    assert(kevent(q, NULL, 0, &event, 1, &quiet) == 0);
    assert(read(s[0], &c, 1) == 1);
  }
  close(q);
  close(s[0]);
  close(s[1]);
  puts("done");
}
