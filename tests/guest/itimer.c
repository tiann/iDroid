// SPDX-License-Identifier: GPL-3.0-or-later
#include <assert.h>
#include <errno.h>
#include <signal.h>
#include <stdio.h>
#include <sys/time.h>
#include <unistd.h>

static volatile sig_atomic_t fired;
static void tick(int sig) { fired = sig; }

int main(void) {
  struct itimerval off = {0}, old, current;
  struct itimerval armed = {{2, 123456}, {10, 456789}};
  int timers[] = {ITIMER_REAL, ITIMER_VIRTUAL, ITIMER_PROF};
  for (int i = 0; i < 3; ++i) {
    int t = timers[i];
    assert(setitimer(t, &armed, NULL) == 0);
    assert(setitimer(t, NULL, &old) == 0 && old.it_value.tv_sec > 0);
    assert(getitimer(t, &current) == 0);
    assert(current.it_value.tv_sec > 0 && current.it_value.tv_sec <= 11);
    assert(current.it_interval.tv_sec == 2);
    assert(setitimer(t, &off, &old) == 0 && old.it_value.tv_sec > 0);
    assert(getitimer(t, &current) == 0);
    assert(!current.it_value.tv_sec && !current.it_value.tv_usec);
  }
  assert(getitimer(-1, &old) == -1 && errno == EINVAL);
  armed.it_value.tv_usec = 1000000;
  assert(setitimer(ITIMER_REAL, &armed, NULL) == -1 && errno == EINVAL);
  assert(signal(SIGALRM, tick) != SIG_ERR);
  struct itimerval once = {{0, 0}, {0, 50000}};
  assert(setitimer(ITIMER_REAL, &once, NULL) == 0);
  for (int i = 0; !fired && i < 100; ++i) usleep(10000);
  assert(fired == SIGALRM);
  puts("done");
}
