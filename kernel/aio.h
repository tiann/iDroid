// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <cstdint>
#include "trap.h"

namespace idroid::aio {
// Darwin arm64 aiocb/sigevent ABI, from the public SDK sys/aio.h and sys/signal.h.
struct Event { int32_t notify, signo; uint64_t value, function, attributes; };
struct Control {
  int32_t fd, pad; int64_t offset; uint64_t buffer, length;
  int32_t priority, pad2; Event event; int32_t opcode, pad3;
};
static_assert(sizeof(Control) == 80);
trap::Sys submit(uint64_t cb, int operation);  // 1 read, 2 write, 3 fsync
trap::Sys error(uint64_t cb);
trap::Sys result(uint64_t cb);
trap::Sys cancel(int fd, uint64_t cb);
trap::Sys suspend(uint64_t list, int count, uint64_t timeout);
int64_t pread_guest(int fd, uint64_t buffer, uint64_t length, int64_t offset);
struct Closing {
  explicit Closing(int number);
  ~Closing();
  Closing(const Closing&) = delete;
  Closing& operator=(const Closing&) = delete;
  int fd;
  Closing* next = nullptr;
};
void before_fork();
void after_fork(bool child);
void before_exec();
}
