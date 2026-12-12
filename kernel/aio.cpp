// SPDX-License-Identifier: GPL-3.0-or-later
// POSIX AIO requests belong to a process, not to a guest aiocb's writable fields.
// Keep the descriptor alive and perform ordered positioned I/O on a host worker.
// Interface values/layouts: public Darwin SDK sys/aio.h, sys/signal.h; behavior:
// aio_read/write/error/return/cancel/suspend/fsync(2). No Apple implementation code.
#include "aio.h"
#include "darwin.h"
#include "kevent.h"
#include "memobj.h"
#include "signals.h"
#include <atomic>
#include <climits>
#include <fcntl.h>
#include <linux/futex.h>
#include <pthread.h>
#include <cerrno>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>
#include <ctime>

namespace idroid::aio {
namespace {
namespace d = darwin;
using trap::Sys;
constexpr int kMax = 128;
enum State { Free, Queued, Running, Done };
struct Request {
  State state = Free;
  uint64_t cb = 0, order = 0;
  Control control{};
  int knote = -1, operation = 0, error = 0;
  int64_t result = -1;
};
Request requests[kMax];
pthread_mutex_t mutex = PTHREAD_MUTEX_INITIALIZER;
pthread_cond_t condition = PTHREAD_COND_INITIALIZER;
bool started = false;
Closing* closing = nullptr;
pthread_cond_t fd_available = PTHREAD_COND_INITIALIZER;
uint64_t order = 0;
std::atomic<uint32_t> sequence{0};
struct Hold {
  Hold() { pthread_mutex_lock(&mutex); }
  ~Hold() { pthread_mutex_unlock(&mutex); }
};
Request* find(uint64_t cb) {
  for (auto& r : requests) if (r.state != Free && r.cb == cb) return &r;
  return nullptr;
}
void changed() {
  sequence.fetch_add(1, std::memory_order_release);
  syscall(SYS_futex, &sequence, FUTEX_WAKE_PRIVATE, INT_MAX, nullptr, nullptr, 0);
  pthread_cond_broadcast(&condition);
}
// Lock order: AIO -> kevent. AIO knotes are registered by submit, never
// by calling back into AIO from a kevent change.
void finish(Request& r, int64_t result, int error) {
  r.result = result;
  r.error = error;
  r.state = Done;
  if (r.knote >= 0) kevent::aio_completed(r.knote, r.order, result, error);
}
void* worker(void*) {
  pthread_mutex_lock(&mutex);
  for (;;) {
    Request* next = nullptr;
    for (auto& r : requests)
      if (r.state == Queued && (!next || r.order < next->order)) next = &r;
    if (!next) { pthread_cond_wait(&condition, &mutex); continue; }
    next->state = Running;
    Request job = *next;
    pthread_mutex_unlock(&mutex);
    ssize_t result;
    do {
      if (job.operation == 3) result = fsync(job.control.fd);
      else if (job.operation == 1)
        result = pread_guest(job.control.fd, job.control.buffer, job.control.length, job.control.offset);
      else result = pwrite(job.control.fd, reinterpret_cast<void*>(job.control.buffer), job.control.length, job.control.offset);
    } while (result < 0 && errno == EINTR);
    int error = result < 0 ? d::err(errno) : 0;
    pthread_mutex_lock(&mutex);
    finish(*next, result, error);
    changed();
  }
}
int64_t now_ns() {
  timespec t{}; clock_gettime(CLOCK_MONOTONIC, &t);
  return t.tv_sec * 1000000000ll + t.tv_nsec;
}
}  // namespace

int64_t pread_guest(int fd, uint64_t buffer, uint64_t length, int64_t offset) {
  auto read = [&] { return pread(fd, reinterpret_cast<void*>(buffer), length, offset); };
  ssize_t n = read();
  if (n < 0 && errno == EFAULT) {
    if (memobj::prepare_write(buffer, length)) return read();
    errno = EFAULT;
  }
  return n;
}

// Use the guest fd itself. Closing even a private dup would drop the process's
// POSIX locks. Block new submissions for this number through close/dup2/dup3,
// cancel queued operations and wait for any running I/O before reuse.
static bool is_closing(int fd) {
  for (auto* p = closing; p; p = p->next) if (p->fd == fd) return true;
  return false;
}
Closing::Closing(int number) : fd(number) {
  if (fd < 0) return;
  Hold h;
  while (is_closing(fd)) pthread_cond_wait(&fd_available, &mutex);
  next = closing;
  closing = this;
  if (!started) return;
  bool cancelled = false;
  Request* running = nullptr;
  for (auto& r : requests) {
    if (r.state == Free || r.control.fd != fd) continue;
    if (r.state == Running) running = &r;
    if (r.state == Queued) {
      finish(r, -1, d::ECANCELED_);
      cancelled = true;
    }
  }
  if (cancelled) changed();
  // A reaped slot can be reused for a different fd while we sleep.
  while (running && running->state == Running && running->control.fd == fd)
    pthread_cond_wait(&condition, &mutex);
}
Closing::~Closing() {
  if (fd < 0) return;
  Hold h;
  auto** p = &closing;
  while (*p != this) p = &(*p)->next;
  *p = next;
  pthread_cond_broadcast(&fd_available);
}

trap::Sys submit(uint64_t cb, int operation) {
  Control c{};
  if (!trap::copy_in(&c, cb, sizeof c)) return Sys::fail(d::EFAULT_);
  if (c.offset < 0 || c.length > SSIZE_MAX || c.priority < 0 || c.priority > 20 ||
      (c.event.notify != 0 && c.event.notify != 1 && c.event.notify != 4)) return Sys::fail(d::EINVAL_);
  // Never inject a Linux signal from the worker. Guest AIO signal delivery
  // (including the queued value) is not implemented.
  if (c.event.notify == 1)
    return Sys::fail(c.event.signo <= 0 || c.event.signo >= 32 ? d::EINVAL_ : d::ENOTSUP_);
  Hold h;
  while (is_closing(c.fd)) pthread_cond_wait(&fd_available, &mutex);
  int flags = fcntl(c.fd, F_GETFL);
  if (flags < 0) return Sys::fail(d::EBADF_);
  if ((operation == 1 && (flags & O_ACCMODE) == O_WRONLY) ||
      (operation == 2 && (flags & O_ACCMODE) == O_RDONLY)) return Sys::fail(d::EBADF_);
  struct stat st{};
  if (fstat(c.fd, &st) < 0) return Sys::fail(d::err(errno));
  // Positioned AIO on ordinary files. Do not let a pipe stall this process's FIFO.
  if (!S_ISREG(st.st_mode) && !S_ISBLK(st.st_mode)) return Sys::fail(d::ESPIPE_);
  if (find(cb)) return Sys::fail(d::EINVAL_);
  Request* slot = nullptr;
  for (auto& r : requests) if (r.state == Free) { slot = &r; break; }
  if (!slot) return Sys::fail(d::EAGAIN_);
  if (!started) {
    pthread_t thread;
    int error = create_host_thread(&thread, nullptr, worker, nullptr);
    if (error) return Sys::fail(d::err(error));
    pthread_detach(thread);
    started = true;
  }
  int knote = -1;
  uint64_t id = ++order;
  if (c.event.notify == 4) {
    int e = kevent::aio_register(c.event.signo, cb, c.event.value, id, &knote);
    if (e) return Sys::fail(e);
  }
  *slot = {Queued, cb, id, c, knote, operation, d::EINPROGRESS_, -1};
  pthread_cond_broadcast(&condition);
  return Sys::ok();
}
trap::Sys error(uint64_t cb) {
  Hold h;
  auto* r = find(cb);
  return r ? Sys::ok(r->error) : Sys::fail(d::EINVAL_);
}
trap::Sys result(uint64_t cb) {
  Hold h;
  auto* r = find(cb);
  if (!r) return Sys::fail(d::EINVAL_);
  if (r->state != Done) return Sys::fail(d::EINPROGRESS_);
  auto answer = r->error ? Sys::fail(r->error) : Sys::ok(r->result);
  *r = {};
  return answer;
}
trap::Sys cancel(int fd, uint64_t cb) {
  Hold h;
  if (fd != -1 && (is_closing(fd) || fcntl(fd, F_GETFD) < 0)) return Sys::fail(d::EBADF_);
  if (cb && (!find(cb) || find(cb)->control.fd != fd)) return Sys::fail(d::EINVAL_);
  int count = 0, running = 0;
  for (auto& r : requests) {
    if (r.state == Free || (cb ? r.cb != cb : fd != -1 && r.control.fd != fd)) continue;
    if (r.state == Running) { ++running; continue; }
    if (r.state != Queued) continue;
    finish(r, -1, d::ECANCELED_);
    ++count;
  }
  if (count) changed();
  return Sys::ok(running ? 4 : count ? 2 : 1);  // AIO_NOTCANCELED/CANCELED/ALLDONE
}
trap::Sys suspend(uint64_t list, int count, uint64_t timeout) {
  if (count < 0 || count > 16) return Sys::fail(d::EINVAL_);
  uint64_t cbs[16]{};
  if (!trap::copy_in(cbs, list, count * sizeof(uint64_t))) return Sys::fail(d::EFAULT_);
  int64_t deadline = 0;
  if (timeout) {
    struct { int64_t sec, ns; } t{};
    if (!trap::copy_in(&t, timeout, sizeof t)) return Sys::fail(d::EFAULT_);
    const auto now = now_ns();
    if (t.sec < 0 || t.ns < 0 || t.ns >= 1000000000 || t.sec > (INT64_MAX - now - t.ns) / 1000000000)
      return Sys::fail(d::EINVAL_);
    deadline = now + t.sec * 1000000000 + t.ns;
  }
  for (;;) {
    uint32_t seen;
    {
      Hold h;
      seen = sequence.load(std::memory_order_acquire);
      bool done = false;
      for (int i = 0; i < count; ++i) if (cbs[i]) {
        auto* r = find(cbs[i]);
        if (!r) return Sys::fail(d::EINVAL_);
        done |= r->state == Done;
      }
      if (done) return Sys::ok();
    }
    timespec remaining{}, *tp = nullptr;
    if (timeout) {
      int64_t ns = deadline - now_ns();
      if (ns <= 0) return Sys::fail(d::EAGAIN_);
      remaining = {ns / 1000000000, ns % 1000000000}; tp = &remaining;
    }
    if (syscall(SYS_futex, &sequence, FUTEX_WAIT_PRIVATE, seen, tp, nullptr, 0) < 0) {
      if (errno == EINTR) return Sys::fail(d::EINTR_);
      if (errno == ETIMEDOUT) return Sys::fail(d::EAGAIN_);
    }
  }
}
void before_fork() { pthread_mutex_lock(&mutex); }
void after_fork(bool child) {
  if (child) {
    for (auto& r : requests) r = {};
    started = false; closing = nullptr; order = 0; sequence.store(0);
    condition = PTHREAD_COND_INITIALIZER;
    fd_available = PTHREAD_COND_INITIALIZER;
  }
  pthread_mutex_unlock(&mutex);
}
void before_exec() {
  Hold h;
  for (;;) {
    bool running = false;
    for (auto& r : requests) {
      if (r.state == Running) running = true;
      else r = {};
    }
    if (!running) return;
    pthread_cond_wait(&condition, &mutex);
  }
}
}  // namespace idroid::aio
