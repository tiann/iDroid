// SPDX-License-Identifier: GPL-3.0-or-later

// Host test for vm::memfd_exec_allowed() and dual-mapped PROT_READ|PROT_EXEC sharing
// used by LiveExec32/Dynarmic's oaknut::DualCodeBlock.
#include <sys/mman.h>
#include <unistd.h>

#include <cstdarg>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>

#include "../../kernel/identity.h"
#include "../../kernel/log.h"
#include "../../kernel/memobj.h"
#include "../../kernel/vm.h"

namespace idroid {

uint32_t g_log_mask = 0;
void logf(const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  vfprintf(stderr, fmt, ap);
  va_end(ap);
  fputc('\n', stderr);
}
[[noreturn]] void fatal(const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  vfprintf(stderr, fmt, ap);
  va_end(ap);
  fputc('\n', stderr);
  abort();
}

namespace identity {
bool mac() { return false; }
}  // namespace identity

namespace memobj {
bool prepare_write(uint64_t, uint64_t) { return false; }
void forget_region(uint64_t, uint64_t) {}
void on_unmap(uint64_t, uint64_t) {}
void on_protect(uint64_t, uint64_t, int) {}
void reset_local() {}
bool region(uint64_t, Region*) { return false; }
}  // namespace memobj

}  // namespace idroid

using namespace idroid;

static int g_fails = 0;
static void check(bool ok, const char* what) {
  printf("  %-64s %s\n", what, ok ? "ok" : "FAIL");
  if (!ok) ++g_fails;
}

int main() {
  printf("jitremaptest:\n");
  const bool exec_ok = vm::memfd_exec_allowed();
  check(exec_ok == vm::memfd_exec_allowed(), "memfd_exec_allowed returns stable cached value");
  if (!exec_ok) {
    printf("  (host forbids memfd PROT_READ|PROT_EXEC; skipping alias test)\n");
    return g_fails ? 1 : 0;
  }

  const size_t len = vm::kPage;
  void* rx = mmap(nullptr, len, PROT_READ | PROT_EXEC, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  void* rw = mmap(nullptr, len, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  check(rx != MAP_FAILED && rw != MAP_FAILED, "reserve RX and alias ranges");
  if (rx == MAP_FAILED || rw == MAP_FAILED) return 1;

  const uint64_t rx_addr = reinterpret_cast<uint64_t>(rx);
  const uint64_t rw_addr = reinterpret_cast<uint64_t>(rw);
  check(vm::make_shareable(rx_addr, len, PROT_READ | PROT_EXEC),
        "make_shareable promotes private anonymous RX to memfd");
  check(vm::share_at(rx_addr, len, rw_addr), "share_at maps second alias");
  check(mprotect(rw, len, PROT_READ | PROT_WRITE) == 0, "switch second alias to RW");

  auto* w = reinterpret_cast<volatile uint32_t*>(rw);
  auto* r = reinterpret_cast<volatile uint32_t*>(rx);
  w[0] = 0xD503201Fu;  // NOP
  w[1] = 0xD65F03C0u;  // RET
  check(r[0] == 0xD503201Fu && r[1] == 0xD65F03C0u,
        "writes through RW alias appear in RX alias");

  munmap(rw, len);
  munmap(rx, len);
  return g_fails ? 1 : 0;
}
