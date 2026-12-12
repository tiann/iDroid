// SPDX-License-Identifier: GPL-3.0-or-later
// Exercise the guest AIO ABI and real one-shot kqueue notifications.
#include <aio.h>
#include <errno.h>
#include <mach/mach.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/event.h>
#include <sys/mman.h>
#include <time.h>
#include <unistd.h>

// XNU bsd/sys/signal.h defines this notification mode privately.
#ifndef SIGEV_KEVENT
#define SIGEV_KEVENT 4
#endif

static volatile sig_atomic_t caught;
static void handler(int sig) { caught = sig; }
extern kern_return_t mach_vm_copy(vm_map_t, mach_vm_address_t, mach_vm_size_t, mach_vm_address_t);

static int reap(struct aiocb* cb) {
  const struct aiocb* list[] = {cb};
  struct timespec timeout = {5, 0};
  return aio_suspend(list, 1, &timeout) || aio_error(cb) || aio_return(cb) != (ssize_t)cb->aio_nbytes;
}

int main(void) {
  char path[] = "/tmp/idroid-aio-XXXXXX", data[8];
  int fd = mkstemp(path);
  if (fd < 0 || unlink(path) || write(fd, "abcdefgh", 8) != 8) return 1;
  struct aiocb cb = {0};
  cb.aio_fildes = fd;
  cb.aio_buf = data;
  cb.aio_nbytes = 1;
  if (signal(SIGUSR1, handler) == SIG_ERR) return 1;
  cb.aio_sigevent.sigev_notify = SIGEV_SIGNAL;
  cb.aio_sigevent.sigev_signo = SIGUSR1;
  if (aio_read(&cb) != -1 || errno != ENOTSUP || caught) return 1;

  int q = kqueue();
  if (q < 0) return 1;
  cb.aio_sigevent.sigev_notify = SIGEV_KEVENT;
  cb.aio_sigevent.sigev_signo = -1;
  if (aio_read(&cb) != -1 || errno != EBADF) return 1;
  cb.aio_sigevent.sigev_signo = q;
  // Reap and reuse the same aiocb without draining its previous event.
  for (int i = 1; i <= 2; ++i) {
    cb.aio_sigevent.sigev_value.sival_ptr = &data[i];
    cb.aio_nbytes = i;
    if (aio_read(&cb) || reap(&cb)) return 1;
  }
  struct kevent ev[2];
  struct timespec zero = {0, 0};
  if (kevent(q, NULL, 0, ev, 2, &zero) != 2) return 1;
  int seen = 0;
  for (int i = 0; i < 2; ++i) {
    if (ev[i].ident != (uintptr_t)&cb || ev[i].filter != EVFILT_AIO || ev[i].fflags ||
        ev[i].data < 1 || ev[i].data > 2 || ev[i].udata != &data[ev[i].data]) return 1;
    seen |= 1 << ev[i].data;
  }
  if (seen != 6 || caught) return 1;
  // Closing the queue must discard its pending or already active event.
  if (aio_read(&cb) || close(q)) return 1;
  int replacement = kqueue();
  if (replacement != q || reap(&cb) || kevent(replacement, NULL, 0, ev, 2, &zero) != 0) return 1;
  close(replacement);
  // A large private vm_copy can be write-protected until the first write.
  // AIO must break the destination's CoW without modifying the source.
  const size_t size = 128 * 1024;
  char* src = mmap(NULL, size, PROT_READ | PROT_WRITE, MAP_ANON | MAP_PRIVATE, -1, 0);
  char* dst = mmap(NULL, size, PROT_READ | PROT_WRITE, MAP_ANON | MAP_PRIVATE, -1, 0);
  if (src == MAP_FAILED || dst == MAP_FAILED) return 1;
  src[0] = 'Z';
  if (mach_vm_copy(mach_task_self(), (mach_vm_address_t)src, size, (mach_vm_address_t)dst) ||
      dst[0] != 'Z') return 1;
  cb.aio_sigevent.sigev_notify = SIGEV_NONE;
  cb.aio_buf = dst;
  if (aio_read(&cb) || reap(&cb) || dst[0] != 'a' || dst[1] != 'b' || src[0] != 'Z') return 1;
  munmap(src, size);
  munmap(dst, size);
  close(fd);
  puts("done");
  return 0;
}
