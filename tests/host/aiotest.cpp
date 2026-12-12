// SPDX-License-Identifier: GPL-3.0-or-later
// Exercise the real AIO queue on the Android host, without an iOS SDK. Callback
// plumbing is supplied here; the file data/status/lifetime behavior is not mocked.
#include "../../kernel/aio.h"
#include "../../kernel/darwin.h"
#include <atomic>
#include <cassert>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <pthread.h>
#include <sys/mman.h>
#include <sys/uio.h>
#include <sys/wait.h>
#include <unistd.h>

namespace idroid {
uint32_t g_log_mask = 0;
void logf(const char*, ...) {}
int create_host_thread(pthread_t* t, const pthread_attr_t* a, void* (*f)(void*), void* p) {
  return pthread_create(t, a, f, p);
}
namespace memobj {
// Hold a real EFAULT retry so a second request is deterministically queued.
std::atomic<int> gate{0};
void* page;
bool prepare_write(uint64_t p, uint64_t) {
  if (!page || reinterpret_cast<void*>(p) != page) return false;
  gate.store(1);
  while (gate.load() == 1) sched_yield();
  return mprotect(page, getpagesize(), PROT_READ | PROT_WRITE) == 0;
}
}
namespace trap {
bool copy_in(void* p, uint64_t q, size_t n) {
  iovec a{p, n}, b{reinterpret_cast<void*>(q), n};
  return process_vm_readv(getpid(), &a, 1, &b, 1, 0) == static_cast<ssize_t>(n);
}
}
namespace kevent {
std::atomic<int> notified{0};
uint64_t pending;
int aio_register(int fd, uint64_t, uint64_t value, uint64_t request, int* slot) {
  if (fd != 123) return darwin::EBADF_;
  assert(value == 42);
  pending = request;
  *slot = 7;
  return 0;
}
void aio_completed(int slot, uint64_t request, int64_t result, int error) {
  assert(slot == 7 && request == pending && result == 16 && !error);
  notified.fetch_add(1);
}
}
}
using namespace idroid;
uint64_t address(const void* p) { return reinterpret_cast<uint64_t>(p); }
void wait(aio::Control* c) {
  uint64_t list = address(c);
  struct { int64_t s, ns; } timeout{5, 0};
  assert(!aio::suspend(address(&list), 1, address(&timeout)).err);
}
// POSIX locks are process-owned. Only a second process can see our lock.
void check_lock(int fd) {
  aio::before_fork();
  pid_t child = fork();
  aio::after_fork(child == 0);
  assert(child >= 0);
  if (!child) {
    struct flock lock{};
    lock.l_type = F_WRLCK;
    lock.l_whence = SEEK_SET;
    _exit(fcntl(fd, F_GETLK, &lock) == 0 && lock.l_type == F_WRLCK ? 0 : 1);
  }
  int status;
  assert(waitpid(child, &status, 0) == child && WIFEXITED(status) && !WEXITSTATUS(status));
}

int main() {
  alarm(30);
  const char* tmp = access("/data/local/tmp", W_OK) == 0 ? "/data/local/tmp" : "/tmp";
  char name[128]; snprintf(name, sizeof name, "%s/idroid-aiotest-XXXXXX", tmp);
  int fd = mkstemp(name); assert(fd >= 0); unlink(name);
  constexpr int count = 64, size = 4096;
  static char data[count][size], readback[count][size];
  aio::Control cb[count]{};
  assert(lseek(fd, 13, SEEK_SET) == 13);
  for (int i = 0; i < count; ++i) {
    memset(data[i], i + 1, size);
    cb[i].fd = fd; cb[i].offset = i * size; cb[i].buffer = address(data[i]); cb[i].length = size;
    assert(!aio::submit(address(&cb[i]), 2).err);
  }
  // Reap writes before close, which may cancel queued requests.
  for (auto& c : cb) { wait(&c); assert(aio::result(address(&c)).v0 == size); }
  int verify = dup(fd); assert(verify >= 0);
  { aio::Closing guard(fd); close(fd); }
  char check[size];
  for (int i = 0; i < count; ++i) {
    assert(pread(verify, check, size, i * size) == size);
    assert(!memcmp(check, data[i], size));
  }
  close(verify);
  // Keep another descriptor for a second real file and cover positioned reads,
  // EOF, invalid buffers, request reaping, fsync ordering and notifications.
  snprintf(name, sizeof name, "%s/idroid-aiotest-XXXXXX", tmp);
  fd = mkstemp(name); assert(fd >= 0); unlink(name);
  for (int i = 0; i < count; ++i) assert(pwrite(fd, data[i], size, i * size) == size);
  assert(lseek(fd, 13, SEEK_SET) == 13);
  for (int i = 0; i < count; ++i) {
    cb[i] = {}; cb[i].fd = fd; cb[i].offset = i * size; cb[i].buffer = address(readback[i]); cb[i].length = size;
    assert(!aio::submit(address(&cb[i]), 1).err);
  }
  for (int i = 0; i < count; ++i) {
    wait(&cb[i]); assert(aio::result(address(&cb[i])).v0 == size);
    assert(!memcmp(data[i], readback[i], size));
    assert(aio::result(address(&cb[i])).err == darwin::EINVAL_);
  }
  assert(lseek(fd, 0, SEEK_CUR) == 13);
  auto& c = cb[0]; c = {}; c.fd = fd; c.length = 16; c.buffer = address(data[0]);
  c.event.notify = 1; c.event.signo = 30;  // Darwin SIGUSR1
  assert(aio::submit(address(&c), 2).err == darwin::ENOTSUP_);
  assert(aio::error(address(&c)).err == darwin::EINVAL_);
  c.event.notify = 4; c.event.signo = -1;
  assert(aio::submit(address(&c), 2).err == darwin::EBADF_);
  c.event.signo = 123; c.event.value = 42;
  assert(!aio::submit(address(&c), 2).err); wait(&c); assert(aio::result(address(&c)).v0 == 16);
  while (!kevent::notified.load()) sched_yield();
  c.event = {}; c.buffer = 1;
  assert(!aio::submit(address(&c), 1).err); wait(&c);
  assert(aio::error(address(&c)).v0 == darwin::EFAULT_);
  assert(aio::result(address(&c)).err == darwin::EFAULT_);
  c.buffer = address(data[0]); c.offset = count * size;
  assert(!aio::submit(address(&c), 1).err); wait(&c); assert(aio::result(address(&c)).v0 == 0);
  assert(aio::submit(1, 1).err == darwin::EFAULT_);
  c.fd = -1; assert(aio::submit(address(&c), 1).err == darwin::EBADF_); c.fd = fd;
  c.offset = 0; assert(!aio::submit(address(&c), 3).err); wait(&c); assert(!aio::result(address(&c)).err);
  assert(!aio::submit(address(&c), 2).err);
  auto cancelled = aio::cancel(fd, address(&c)); assert(!cancelled.err);
  wait(&c); auto result = aio::result(address(&c));
  assert((result.err == darwin::ECANCELED_) || (!result.err && result.v0 == 16));
  aio::before_fork(); pid_t child = fork(); aio::after_fork(child == 0);
  if (!child) {
    assert(!aio::submit(address(&c), 1).err); wait(&c); assert(aio::result(address(&c)).v0 == 16); _exit(0);
  }
  int status; assert(waitpid(child, &status, 0) == child && WIFEXITED(status) && !WEXITSTATUS(status));
  struct flock lock{};
  lock.l_type = F_WRLCK;
  lock.l_whence = SEEK_SET;
  assert(fcntl(fd, F_SETLK, &lock) == 0);
  assert(!aio::submit(address(&c), 1).err);
  wait(&c);
  assert(aio::result(address(&c)).v0 == 16);
  check_lock(fd);

  memobj::page = mmap(nullptr, getpagesize(), PROT_READ, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  assert(memobj::page != MAP_FAILED);
  c.buffer = address(memobj::page);
  assert(!aio::submit(address(&c), 1).err);
  while (!memobj::gate.load()) sched_yield();
  auto queued = c;
  assert(!aio::submit(address(&queued), 1).err);
  assert(aio::cancel(fd, address(&queued)).v0 == 2);
  assert(aio::result(address(&queued)).err == darwin::ECANCELED_);
  check_lock(fd);

  int alias = dup(fd);
  assert(alias >= 0);
  queued.fd = alias;
  assert(!aio::submit(address(&queued), 1).err);
  {
    aio::Closing guard(alias);
    assert(aio::error(address(&queued)).v0 == darwin::ECANCELED_);
    assert(close(alias) == 0);
    assert(dup2(fd, alias) == alias);
  }
  assert(aio::cancel(alias, 0).v0 == 1);
  assert(aio::result(address(&queued)).err == darwin::ECANCELED_);
  memobj::gate.store(2);
  wait(&c);
  assert(aio::result(address(&c)).v0 == 16 && !memcmp(memobj::page, data[0], 16));
  munmap(memobj::page, getpagesize());
  close(alias);
  aio::before_exec(); close(fd);
  puts("AIO: positioned reads/writes, fd lifetime, errors, EOF, completion, cancel, fork PASS");
}
