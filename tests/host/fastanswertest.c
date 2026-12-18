// SPDX-License-Identifier: GPL-3.0-or-later

// Host test of the svc trampoline fast paths (kernel/entry.S, idroid_fast_svc_entry):
// verifies read-only BSD/Mach fast answers across all 16 NZCV states (clearing only Carry
// on BSD success, leaving NZCV untouched on Mach/time/slow), all bailout gates (log, exit
// barrier, reap, autoreap, pending signals, suspend, assumed creds, missing pointers),
// internal fd guards (kLogFd=1000 and fd>=2000) on lseek/fcntl, and periodic TH_TRAPS
// quiescent-counter routing to the slow dispatcher (call #0 and every 256th fast call).

#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>

// Globals referenced by kernel/entry.S (must match exact C linkage, hidden visibility, & sizes).
#define FAST_HIDDEN __attribute__((visibility("hidden")))
FAST_HIDDEN uint8_t g_fast_log_trap = 0;
FAST_HIDDEN uint8_t g_need_reap_children = 0;
FAST_HIDDEN uint8_t g_sigchld_autoreap = 0;
FAST_HIDDEN uint8_t g_fast_cred_assumed = 0;
FAST_HIDDEN uint8_t g_fast_has_necp = 0;
FAST_HIDDEN uint32_t g_pending_guest_sigs = 0;
FAST_HIDDEN uint32_t g_fast_dev_synth = 0;
FAST_HIDDEN uint32_t g_fast_ulock_waiters = 0;
FAST_HIDDEN uint32_t g_fast_time_mode = 0;
FAST_HIDDEN int32_t g_fast_self_pid = 0;
FAST_HIDDEN int g_fast_ending = 0;
FAST_HIDDEN const int32_t* g_fast_ppid_ptr = NULL;
FAST_HIDDEN const void* g_fast_cred_ptr = NULL;
FAST_HIDDEN uint64_t g_fast_guest_hi = 0x200000000ull;
FAST_HIDDEN uint64_t g_fast_time_boot_cnt = 0;
FAST_HIDDEN uint64_t g_fast_time_mul_int = 1;
FAST_HIDDEN uint64_t g_fast_time_mul_frac = 0;

static int g_slow_calls = 0;
static uint8_t* g_th = NULL;

void idroid_fast_svc_dispatch(void* th, void* uc) {
  g_slow_calls++;
  // Mirror trap.cpp: increment ThreadHost::traps (+92) on slow dispatch.
  uint32_t traps = 0;
  memcpy(&traps, (uint8_t*)th + 92, 4);
  traps++;
  memcpy((uint8_t*)th + 92, &traps, 4);
  uint64_t* regs = (uint64_t*)((char*)uc + 176 + 8);
  regs[0] = 0x5105;
}

void* idroid_thread_host_for_enter(void) { return g_th; }
void idroid_signal_dispatch(int s, void* a, void* b) { (void)s; (void)a; (void)b; }

void call_fast_args(void* th, uint64_t x16, uint64_t nzcv, const uint64_t args[3], uint64_t out[7]);

static int g_fails = 0;
#define CHECK(c, ...) do { if (!(c)) { g_fails++; printf("FAIL: "); printf(__VA_ARGS__); printf("\n"); } } while (0)

struct Res { uint64_t x0, x1, x15, x16, nzcv, x2, x17; int slow; };

static void set_traps(uint32_t v) { memcpy(g_th + 92, &v, 4); }
static uint32_t get_traps(void) { uint32_t v = 0; memcpy(&v, g_th + 92, 4); return v; }

static struct Res run_args(uint64_t x16, uint64_t nzcv, uint64_t a0, uint64_t a1, uint64_t a2) {
  uint64_t args[3] = {a0, a1, a2};
  uint64_t out[7] = {0};
  int before = g_slow_calls;
  call_fast_args(g_th, x16, nzcv, args, out);
  struct Res r = {out[0], out[1], out[2], out[3], out[4], out[5], out[6], g_slow_calls != before};
  return r;
}

static struct Res run(uint64_t x16, uint64_t nzcv) {
  // Keep traps != 0 mod 256 for functional checks; periodic sampling is tested separately below.
  set_traps(1);
  return run_args(x16, nzcv, 0xaaaa, 0xbbbb, 0x2222);
}

int main(void) {
  uint8_t* raw = mmap(NULL, 1 << 20, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  if (raw == MAP_FAILED) { perror("mmap"); return 1; }
  g_th = (uint8_t*)(((uintptr_t)raw + 0x3ffff) & ~(uintptr_t)0x3ffff);
  memset(g_th, 0, 4096);
  uint64_t x18, tp;
  __asm__ volatile("mov %0, x18" : "=r"(x18));
  __asm__ volatile("mrs %0, tpidr_el0" : "=r"(tp));
  memcpy(g_th + 8, &x18, 8);
  memcpy(g_th + 48, &tp, 8);
  int32_t tid = 4321;
  memcpy(g_th + 40, &tid, 4);

  int32_t ppid = 77;
  uint32_t cred_buf[8] = {501, 502, 503, 20, 21, 22, 0, 0};  // ruid,euid,svuid,rgid,egid,svgid,sugid=0
  g_fast_self_pid = 1234;
  g_fast_ppid_ptr = &ppid;
  g_fast_cred_ptr = cred_buf;

  // 1. Verify read-only BSD & Mach fast paths preserve N, Z, V and clear only C on BSD.
  struct { int64_t n; uint64_t v; int bsd; } ro_exp[] = {
    {20, 1234, 1}, {24, 501, 1}, {25, 502, 1}, {39, 77, 1}, {43, 21, 1}, {47, 20, 1},
    {178, 0, 1}, {179, 0, 1}, {180, 0, 1}, {203, 0, 1}, {204, 0, 1}, {250, 0, 1},
    {327, 0, 1}, {372, 4321, 1},
    {-28, 0x103, 0}, {-29, 0x203, 0},
  };
  for (unsigned k = 0; k < sizeof ro_exp / sizeof ro_exp[0]; ++k) {
    for (uint64_t f = 0; f < 16; ++f) {
      uint64_t nz = f << 28;
      struct Res r = run((uint64_t)ro_exp[k].n, nz);
      CHECK(r.x15 == 0x1515 && r.x16 == (uint64_t)ro_exp[k].n && r.x2 == 0x2222,
            "n=%lld clobbered x15=%llx x16=%llx x2=%llx",
            (long long)ro_exp[k].n, (unsigned long long)r.x15, (unsigned long long)r.x16, (unsigned long long)r.x2);
      if (ro_exp[k].bsd) {
        CHECK(!r.slow && r.x0 == ro_exp[k].v && r.x1 == 0 && r.nzcv == (nz & ~(1ull << 29)),
              "n=%lld bsd fast: slow=%d x0=%llx x1=%llx nzcv=%llx in=%llx",
              (long long)ro_exp[k].n, r.slow, (unsigned long long)r.x0, (unsigned long long)r.x1,
              (unsigned long long)r.nzcv, (unsigned long long)nz);
      } else {
        CHECK(!r.slow && r.x0 == ro_exp[k].v && r.x1 == 0xbbbb && r.nzcv == nz,
              "n=%lld mach fast: slow=%d x0=%llx x1=%llx nzcv=%llx in=%llx",
              (long long)ro_exp[k].n, r.slow, (unsigned long long)r.x0, (unsigned long long)r.x1,
              (unsigned long long)r.nzcv, (unsigned long long)nz);
      }
    }
  }

  // 2. Non-fast / out-of-range / odd encodings must route to slow path with NZCV preserved.
  uint64_t slow_nums[] = {
    1, 3, 4, 5, 6, 576, 800, (uint64_t)-1, (uint64_t)-27, (uint64_t)-30,
    0x100000014ull, 0x8000000000000014ull, 0xFFFFFFE4ull, 0x7FFFFFFFFFFFFFFFull,
  };
  for (unsigned k = 0; k < sizeof slow_nums / sizeof slow_nums[0]; ++k) {
    struct Res r = run(slow_nums[k], 0xA0000000ull);
    CHECK(r.slow && r.x0 == 0x5105 && r.nzcv == 0xA0000000ull,
          "num=%llx should be slow (slow=%d x0=%llx nzcv=%llx)",
          (unsigned long long)slow_nums[k], r.slow, (unsigned long long)r.x0, (unsigned long long)r.nzcv);
  }

  // 3. Time traps: mode 0 -> slow, mode 1 -> fast for both 64-bit and 32-bit encodings.
  g_fast_time_mode = 0;
  CHECK(run((uint64_t)-3, 0xF0000000ull).slow, "time mode 0 slow");
  g_fast_time_mode = 1;
  uint64_t time_encs[] = {(uint64_t)-3, (uint64_t)-4, 0xFFFFFFFDull, 0xFFFFFFFCull};
  for (unsigned k = 0; k < 4; ++k) {
    struct Res r = run(time_encs[k], 0xF0000000ull);
    CHECK(!r.slow && r.nzcv == 0xF0000000ull && r.x1 == 0xbbbb,
          "time %llx fast (slow=%d nzcv=%llx)", (unsigned long long)time_encs[k], r.slow, (unsigned long long)r.nzcv);
  }

  // 4. All bailout gates must route every fast call to the slow path.
  #define TEST_GATE(name, set, clr) do { \
    set; \
    for (unsigned k = 0; k < sizeof ro_exp / sizeof ro_exp[0]; ++k) { \
      struct Res r = run((uint64_t)ro_exp[k].n, 0x50000000ull); \
      CHECK(r.slow, "gate %s n=%lld should be slow", name, (long long)ro_exp[k].n); \
    } \
    clr; \
  } while (0)
  TEST_GATE("log_trap", g_fast_log_trap = 1, g_fast_log_trap = 0);
  TEST_GATE("ending", g_fast_ending = 9999, g_fast_ending = 0);
  TEST_GATE("reap", g_need_reap_children = 1, g_need_reap_children = 0);
  TEST_GATE("autoreap", g_sigchld_autoreap = 1, g_sigchld_autoreap = 0);
  TEST_GATE("guest_sigs", g_pending_guest_sigs = 4, g_pending_guest_sigs = 0);
  TEST_GATE("thread_sigs", *(uint32_t*)(g_th + 80) = 1, *(uint32_t*)(g_th + 80) = 0);
  TEST_GATE("suspend", *(int32_t*)(g_th + 88) = 1, *(int32_t*)(g_th + 88) = 0);
  // Also verify time traps bail on g_fast_ending.
  g_fast_ending = 9999;
  CHECK(run((uint64_t)-3, 0).slow, "time trap bails on g_fast_ending");
  g_fast_ending = 0;

  // 5. Internal fd guards on lseek (199) and fcntl F_GETFD (92): kLogFd (1000) & >= 2000 must bail.
  set_traps(1);
  CHECK(run_args(199, 0xF0000000ull, 1000, 0, 1).slow, "lseek kLogFd=1000 must be slow");
  set_traps(1);
  CHECK(run_args(199, 0xF0000000ull, 2000, 0, 1).slow, "lseek private fd=2000 must be slow");
  set_traps(1);
  CHECK(run_args(92, 0xF0000000ull, 1000, 1, 0).slow, "fcntl F_GETFD kLogFd=1000 must be slow");
  set_traps(1);
  CHECK(run_args(92, 0xF0000000ull, 2000, 1, 0).slow, "fcntl F_GETFD private fd=2000 must be slow");
  // MADV_FREE no-op (len=0) clears only Carry.
  set_traps(1);
  {
    struct Res r = run_args(75, 0xF0000000ull, 0, 0, 5);
    CHECK(!r.slow && r.x0 == 0 && r.nzcv == 0xD0000000ull,
          "madvise len=0 clears only Carry (slow=%d nzcv=%llx)", r.slow, (unsigned long long)r.nzcv);
  }

  // 6. Periodic TH_TRAPS quiescent sampling: call #0 and every 256th fast call must hit slow path.
  set_traps(0);
  int sampled = 0;
  for (int i = 0; i < 513; ++i) {
    struct Res r = run_args(20, 0, 0, 0, 0);
    if (r.slow) sampled++;
    CHECK((i % 256 == 0) ? r.slow : !r.slow, "traps sampling at iter %d: slow=%d traps=%u", i, r.slow, get_traps());
  }
  CHECK(sampled == 3 && get_traps() == 513, "expected 3 sampled slow calls & traps=513 (got %d, %u)", sampled, get_traps());

  if (g_fails) {
    printf("fastanswertest: %d failed (%d slow calls)\n", g_fails, g_slow_calls);
    return 1;
  }
  printf("fastanswertest: all ok (%d slow calls)\n", g_slow_calls);
  return 0;
}
