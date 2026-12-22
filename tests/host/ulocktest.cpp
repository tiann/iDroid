// SPDX-License-Identifier: GPL-3.0-or-later
#ifdef NDEBUG
#undef NDEBUG
#endif
#include <cassert>
#include <cstdio>

#include "../../kernel/ulock_waiters.h"

int main() {
  idroid::trap::UlockWaiters waiters;
  // Retiring a slot must not lose or duplicate any waiters on the last lock.
  waiters.enter(4);
  waiters.enter(8);
  waiters.enter(8);
  assert(waiters.count(4) == 1 && waiters.count(8) == 2 && waiters.count(12) == 0);
  assert(waiters.leave(4) == 0);
  assert(waiters.count(4) == 0 && waiters.count(8) == 2);
  waiters.enter(8);
  assert(waiters.leave(8) == 2);
  assert(waiters.leave(8) == 1);
  assert(waiters.leave(8) == 0);

  // A full table can still count existing addresses, then admit a new
  // one as soon as any address drains.
  for (unsigned i = 1; i <= 512; ++i) waiters.enter(i * 4);
  waiters.enter(4);
  assert(waiters.leave(4) == 1);
  assert(waiters.leave(12) == 0);
  waiters.enter(4096);
  waiters.enter(4096);
  assert(waiters.leave(4096) == 1);
  waiters.enter(2048);
  assert(waiters.leave(2048) == 1);

  waiters.reset();  // Child after fork has no inherited waiters.
  assert(waiters.count(4096) == 0 && waiters.count(2048) == 0);
  waiters.enter(4096);
  assert(waiters.leave(4096) == 0);
  assert(waiters.leave(8) == 0);

  // Fill, drain and refill in different orders. Every address has its own
  // count, even as the last active slot moves into a vacated slot.
  for (unsigned pass = 0; pass < 3; ++pass) {
    for (unsigned i = 0; i < 512; ++i) {
      const unsigned key = (i * 29 + pass) % 512;
      for (unsigned j = 0; j <= key % 5; ++j) waiters.enter(4 * (key + 1));
    }
    for (unsigned i = 0; i < 512; ++i) {
      const unsigned key = (i * 17 + pass) % 512;
      for (int left = key % 5; left >= 0; --left) {
        assert(waiters.count(4 * (key + 1)) == left + 1);
        assert(waiters.leave(4 * (key + 1)) == left);
      }
    }
  }
  std::puts("ulocktest: ok");
}
