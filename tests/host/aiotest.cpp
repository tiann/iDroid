// SPDX-License-Identifier: GPL-3.0-or-later

// Host test of POSIX AIO (kernel/bsd_aio.cpp): Darwin arm64 struct aiocb/sigevent layouts,
// aio_write/aio_read/aio_fsync/aio_error/aio_return/aio_suspend/aio_cancel/lio_listio,
// O_APPEND handling, SIGEV_SIGNAL delivery, error paths and fork/exec reset.
//   scripts/test-host.sh
#include <fcntl.h>
#include <pthread.h>
#include <sched.h>
#include <signal.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#include <atomic>
#include <cstdarg>
#include <cstdio>
#include <cstdlib>
#include <cstring>

#include "../../kernel/bsd_aio.h"
#include "../../kernel/darwin.h"
#include "../../kernel/shm.h"
#include "../../kernel/signals.h"
#include "../../kernel/threads.h"
#include "../../kernel/gen/trap_names.inc"

namespace idroid {
static std::atomic<bool> g_thread_ending{false};
static volatile sig_atomic_t g_sig_pending = 0;
static ThreadHost g_fake_thread{};
bool thread_ending() { return g_thread_ending.load(std::memory_order_acquire); }
ThreadHost* current_thread() { return &g_fake_thread; }
bool guest_signal_has_pending(ThreadHost*) { return g_sig_pending != 0; }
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
}  // namespace idroid

using namespace idroid;
using namespace idroid::bsd_aio;
using namespace idroid::gen;
namespace d = idroid::darwin;

static int failures;
static int g_last_signal;
static int g_signal_count;
static int g_signals[16];
static uint64_t g_deny_addr;
static uint64_t g_prep_addr;
static int g_prep_calls;

struct WriteGate {
  pthread_mutex_t mu = PTHREAD_MUTEX_INITIALIZER;
  pthread_cond_t cv = PTHREAD_COND_INITIALIZER;
  bool entered = false;
  bool release = false;
};
static WriteGate g_write_gate;
static std::atomic<uint64_t> g_gate_addr{0};

static void check(bool ok, const char* what) {
  if (!ok) {
    fprintf(stderr, "FAIL %s\n", what);
    ++failures;
  } else {
    printf("ok %s\n", what);
  }
}

static bool test_copy_in(void* dst, uint64_t src, size_t n) {
  if (!src || src == g_deny_addr) return false;
  memcpy(dst, reinterpret_cast<const void*>(src), n);
  return true;
}

static bool test_range_in_guest(uint64_t addr, size_t n) {
  if (addr != 0 && addr == g_gate_addr.load(std::memory_order_acquire)) {
    pthread_mutex_lock(&g_write_gate.mu);
    g_write_gate.entered = true;
    pthread_cond_broadcast(&g_write_gate.cv);
    while (!g_write_gate.release) {
      pthread_cond_wait(&g_write_gate.cv, &g_write_gate.mu);
    }
    pthread_mutex_unlock(&g_write_gate.mu);
  }
  return addr != 0 && addr != g_deny_addr && n <= (1u << 28);
}

static bool test_prepare_write(uint64_t addr, size_t n) {
  ++g_prep_calls;
  if (addr != g_prep_addr || n == 0) return false;
  long pg = sysconf(_SC_PAGESIZE);
  return mprotect(reinterpret_cast<void*>(addr), static_cast<size_t>(pg), PROT_READ | PROT_WRITE) ==
         0;
}

static void test_deliver_signal(int dsig) {
  g_last_signal = dsig;
  if (g_signal_count < static_cast<int>(sizeof g_signals / sizeof g_signals[0])) {
    g_signals[g_signal_count] = dsig;
  }
  ++g_signal_count;
}

static void reset_signals() {
  g_last_signal = 0;
  g_signal_count = 0;
  memset(g_signals, 0, sizeof g_signals);
}

static const Ops kOps{
    test_copy_in,
    test_range_in_guest,
    test_prepare_write,
    test_deliver_signal,
    1000,
};

static trap::Sys run(int num, uint64_t a0 = 0, uint64_t a1 = 0, uint64_t a2 = 0, uint64_t a3 = 0) {
  uint64_t a[4] = {a0, a1, a2, a3};
  trap::Sys r{};
  bool handled = call(num, a, &r, kOps);
  if (!handled) {
    fprintf(stderr, "FAIL unhandled syscall %d\n", num);
    ++failures;
  }
  return r;
}

static DarwinAiocb make_cb(int fd, int64_t off, void* buf, size_t n, int op = 0) {
  DarwinAiocb cb;
  // Fill padding with non-zero bytes to prove padding is ignored.
  memset(&cb, 0xa5, sizeof cb);
  cb.fildes = fd;
  cb.offset = off;
  cb.buf = reinterpret_cast<uint64_t>(buf);
  cb.nbytes = n;
  cb.reqprio = 0;
  memset(&cb.sigevent, 0, sizeof cb.sigevent);
  cb.lio_opcode = op;
  return cb;
}

static uint64_t ptr(const void* p) { return reinterpret_cast<uint64_t>(p); }

struct WriteThreadArgs {
  DarwinAiocb* cb;
  trap::Sys res{};
};

static void* writer_thread_fn(void* arg) {
  auto* a = static_cast<WriteThreadArgs*>(arg);
  a->res = run(B_aio_write, ptr(a->cb));
  return nullptr;
}

struct FsyncThreadArgs {
  int op;
  int read_fd;
  off_t read_off;
  DarwinAiocb* cb;
  trap::Sys res{};
  std::atomic<bool> done{false};
  char after_bytes[4]{};
};

static void* fsync_thread_fn(void* arg) {
  auto* a = static_cast<FsyncThreadArgs*>(arg);
  a->res = run(B_aio_fsync, static_cast<uint64_t>(a->op), ptr(a->cb));
  if (pread(a->read_fd, a->after_bytes, 4, a->read_off) != 4) {
    memset(a->after_bytes, 0, sizeof a->after_bytes);
  }
  a->done.store(true, std::memory_order_release);
  return nullptr;
}

static void test_fsync_waits_for_write(int wfd, int sfd, int sync_op, off_t off, const char* tag) {
  char label[128];
  check(pwrite(wfd, "OLD!", 4, off) == 4, "seed concurrent fsync ordering region");

  char wbuf[] = "NEW!";
  DarwinAiocb wcb = make_cb(wfd, off, wbuf, 4);
  DarwinAiocb fcb = make_cb(sfd, 0, nullptr, 0);

  pthread_mutex_lock(&g_write_gate.mu);
  g_write_gate.entered = false;
  g_write_gate.release = false;
  pthread_mutex_unlock(&g_write_gate.mu);
  g_gate_addr.store(ptr(wbuf), std::memory_order_release);

  WriteThreadArgs wargs{&wcb};
  pthread_t wtid{};
  check(pthread_create(&wtid, nullptr, writer_thread_fn, &wargs) == 0, "spawn writer thread");

  pthread_mutex_lock(&g_write_gate.mu);
  while (!g_write_gate.entered) {
    pthread_cond_wait(&g_write_gate.cv, &g_write_gate.mu);
  }
  pthread_mutex_unlock(&g_write_gate.mu);

  // Writer has reserved its slot (gen G1) and is paused before pwrite().
  auto wr = run(B_aio_error, ptr(&wcb));
  snprintf(label, sizeof label, "%s: in-flight write reports EINPROGRESS", tag);
  check(wr.err == 0 && wr.v0 == d::EINPROGRESS_, label);
  snprintf(label, sizeof label, "%s: aio_cancel on in-flight write returns AIO_NOTCANCELED", tag);
  check(run(B_aio_cancel, static_cast<uint64_t>(wfd), ptr(&wcb)).v0 == kAioNotCanceled, label);

  FsyncThreadArgs fargs{sync_op, wfd, off, &fcb};
  pthread_t ftid{};
  check(pthread_create(&ftid, nullptr, fsync_thread_fn, &fargs) == 0, "spawn fsync thread");

  // Wait deterministically until aio_fsync has reserved its slot (gen G2 > G1).
  trap::Sys fr{};
  while (true) {
    fr = run(B_aio_error, ptr(&fcb));
    if (fr.err == 0) break;
    sched_yield();
  }
  snprintf(label, sizeof label, "%s: waits behind earlier write (EINPROGRESS)", tag);
  check(fr.err == 0 && fr.v0 == d::EINPROGRESS_, label);

  // Hold the write paused briefly and verify fsync still cannot overtake it.
  struct timespec delay{0, 20 * 1000 * 1000};
  nanosleep(&delay, nullptr);
  fr = run(B_aio_error, ptr(&fcb));
  char pre[4] = {};
  bool pre_ok = pread(wfd, pre, 4, off) == 4 && memcmp(pre, "OLD!", 4) == 0;
  snprintf(label, sizeof label, "%s: does not overtake paused write", tag);
  check(!fargs.done.load(std::memory_order_acquire) && fr.err == 0 && fr.v0 == d::EINPROGRESS_ &&
            pre_ok,
        label);
  snprintf(label, sizeof label, "%s: aio_cancel on waiting fsync returns AIO_NOTCANCELED", tag);
  check(run(B_aio_cancel, static_cast<uint64_t>(sfd), ptr(&fcb)).v0 == kAioNotCanceled, label);

  // Release the write; fsync must now unblock and observe the written payload.
  pthread_mutex_lock(&g_write_gate.mu);
  g_write_gate.release = true;
  pthread_cond_broadcast(&g_write_gate.cv);
  pthread_mutex_unlock(&g_write_gate.mu);

  pthread_join(wtid, nullptr);
  pthread_join(ftid, nullptr);
  g_gate_addr.store(0, std::memory_order_release);

  snprintf(label, sizeof label, "%s: completes after write commits payload", tag);
  check(wargs.res.err == 0 && fargs.res.err == 0 && fargs.done.load(std::memory_order_acquire) &&
            memcmp(fargs.after_bytes, "NEW!", 4) == 0,
        label);
  snprintf(label, sizeof label, "%s: reap write and fsync results", tag);
  check(run(B_aio_return, ptr(&wcb)).v0 == 4 && run(B_aio_return, ptr(&fcb)).v0 == 0, label);
}

int main() {
  const char* tmp = getenv("TMPDIR");
  char path[256] = {};
  int fd = -1;
  if (tmp && *tmp) {
    snprintf(path, sizeof path, "%s/aiotest-XXXXXX", tmp);
    fd = mkstemp(path);
  }
  if (fd < 0) {
    strcpy(path, "/data/local/tmp/aiotest-XXXXXX");
    fd = mkstemp(path);
  }
  if (fd < 0) {
    strcpy(path, "/tmp/aiotest-XXXXXX");
    fd = mkstemp(path);
  }
  if (fd < 0) {
    perror("mkstemp");
    return 1;
  }
  unlink(path);

  // 1. aio_write at offset 8, verify file cursor untouched, aio_error == 0, aio_return == 11,
  // and second aio_return returns EINVAL.
  char wbuf[] = "hello-idroid";
  DarwinAiocb wcb = make_cb(fd, 8, wbuf, 12);
  auto r = run(B_aio_write, ptr(&wcb));
  check(r.err == 0 && r.v0 == 0, "aio_write succeeds");
  check(lseek(fd, 0, SEEK_CUR) == 0, "aio_write leaves file offset at 0");

  // Duplicate active/unreturned aiocbp is refused with EAGAIN.
  r = run(B_aio_write, ptr(&wcb));
  check(r.err == d::EAGAIN_, "duplicate unreturned aiocbp returns EAGAIN");

  r = run(B_aio_error, ptr(&wcb));
  check(r.err == 0 && r.v0 == 0, "aio_error reports 0 after write");

  // aio_suspend with {0, 0} sees completed request immediately.
  uint64_t list1[1] = {ptr(&wcb)};
  d::timespec_ zero{0, 0};
  r = run(B_aio_suspend, ptr(list1), 1, ptr(&zero));
  check(r.err == 0 && r.v0 == 0, "aio_suspend returns 0 for completed request");
  r = run(B_aio_suspend_nocancel, ptr(list1), 1, 0);
  check(r.err == 0 && r.v0 == 0, "aio_suspend_nocancel returns 0 for completed request");

  // aio_cancel on completed request returns AIO_ALLDONE (0x1).
  r = run(B_aio_cancel, static_cast<uint64_t>(fd), ptr(&wcb));
  check(r.err == 0 && r.v0 == kAioAllDone, "aio_cancel returns AIO_ALLDONE");
  r = run(B_aio_cancel, static_cast<uint64_t>(fd), 0);
  check(r.err == 0 && r.v0 == kAioAllDone, "aio_cancel(fd, NULL) returns AIO_ALLDONE");

  r = run(B_aio_return, ptr(&wcb));
  check(r.err == 0 && r.v0 == 12, "aio_return returns 12 bytes written");
  r = run(B_aio_return, ptr(&wcb));
  check(r.err == d::EINVAL_, "second aio_return returns EINVAL");
  r = run(B_aio_error, ptr(&wcb));
  check(r.err == d::EINVAL_, "aio_error after aio_return returns EINVAL");

  // 2. Reusing the same aiocb after aio_return works; aio_read verifies bytes + EOF.
  char rbuf[32] = {};
  DarwinAiocb rcb = make_cb(fd, 8, rbuf, 12);
  r = run(B_aio_read, ptr(&rcb));
  check(r.err == 0, "aio_read succeeds");
  r = run(B_aio_error, ptr(&rcb));
  check(r.err == 0 && r.v0 == 0, "aio_read error is 0");
  r = run(B_aio_return, ptr(&rcb));
  check(r.err == 0 && r.v0 == 12 && memcmp(rbuf, "hello-idroid", 12) == 0,
        "aio_read returns written payload");

  DarwinAiocb eofcb = make_cb(fd, 1024, rbuf, 16);
  r = run(B_aio_read, ptr(&eofcb));
  check(r.err == 0, "aio_read at EOF succeeds");
  r = run(B_aio_return, ptr(&eofcb));
  check(r.err == 0 && r.v0 == 0, "aio_read at EOF returns 0 bytes");

  // 3. O_APPEND ignores aio_offset and appends to EOF.
  char apath[256] = {};
  int afd = -1;
  if (tmp && *tmp) {
    snprintf(apath, sizeof apath, "%s/aioapp-XXXXXX", tmp);
    afd = mkstemp(apath);
  }
  if (afd < 0) {
    strcpy(apath, "/data/local/tmp/aioapp-XXXXXX");
    afd = mkstemp(apath);
  }
  if (afd < 0) {
    strcpy(apath, "/tmp/aioapp-XXXXXX");
    afd = mkstemp(apath);
  }
  check(afd >= 0, "create append test file");
  if (afd >= 0) {
    check(write(afd, "AB", 2) == 2, "seed append file");
    int afl = fcntl(afd, F_GETFL);
    check(fcntl(afd, F_SETFL, afl | O_APPEND) == 0, "set O_APPEND");
    char abuf[] = "CD";
    DarwinAiocb acb = make_cb(afd, 0, abuf, 2);
    r = run(B_aio_write, ptr(&acb));
    check(r.err == 0, "O_APPEND aio_write succeeds");
    r = run(B_aio_return, ptr(&acb));
    check(r.err == 0 && r.v0 == 2, "O_APPEND aio_write returns 2");
    char checkbuf[8] = {};
    check(pread(afd, checkbuf, 4, 0) == 4 && memcmp(checkbuf, "ABCD", 4) == 0,
          "O_APPEND aio_write appended at EOF");
    close(afd);
    unlink(apath);
  }

  // 4. aio_fsync accepts O_SYNC, O_DSYNC, legacy 0; rejects unknown op.
  DarwinAiocb fcb = make_cb(fd, 0, nullptr, 0);
  r = run(B_aio_fsync, kDarwinOSync, ptr(&fcb));
  check(r.err == 0 && run(B_aio_return, ptr(&fcb)).v0 == 0, "aio_fsync(O_SYNC)");
  r = run(B_aio_fsync, kDarwinODSync, ptr(&fcb));
  check(r.err == 0 && run(B_aio_return, ptr(&fcb)).v0 == 0, "aio_fsync(O_DSYNC)");
  r = run(B_aio_fsync, 0, ptr(&fcb));
  check(r.err == 0 && run(B_aio_return, ptr(&fcb)).v0 == 0, "aio_fsync(0)");
  r = run(B_aio_fsync, 0x1234, ptr(&fcb));
  check(r.err == d::EINVAL_, "aio_fsync rejects bad op");

  // 5. SIGEV_SIGNAL notification + invalid sigevent validation.
  reset_signals();
  DarwinAiocb scb = make_cb(fd, 0, wbuf, 4);
  scb.sigevent.notify = kSigevSignal;
  scb.sigevent.signo = 30;  // Darwin SIGUSR1
  r = run(B_aio_write, ptr(&scb));
  check(r.err == 0 && g_signal_count == 1 && g_last_signal == 30, "SIGEV_SIGNAL delivers signal");
  check(run(B_aio_return, ptr(&scb)).v0 == 4, "reap signaled aiocb");

  scb.sigevent.notify = kSigevThread;
  check(run(B_aio_write, ptr(&scb)).err == d::EINVAL_, "SIGEV_THREAD rejected with EINVAL");
  scb.sigevent.notify = kSigevSignal;
  scb.sigevent.signo = 9;   // SIGKILL
  check(run(B_aio_write, ptr(&scb)).err == d::EINVAL_, "SIGEV_SIGNAL(SIGKILL) rejected");
  scb.sigevent.signo = 17;  // Darwin SIGSTOP
  check(run(B_aio_write, ptr(&scb)).err == d::EINVAL_, "SIGEV_SIGNAL(SIGSTOP) rejected");

  // 6. lio_listio (LIO_WAIT, LIO_NOWAIT signal suppression, LIO_NOP, NULL, pre-validation vs enqueue).
  char lbuf1[] = "0123", lbuf2[4] = {};
  DarwinAiocb l1 = make_cb(fd, 32, lbuf1, 4, kLioWrite);
  l1.sigevent.notify = kSigevSignal;
  l1.sigevent.signo = 30;  // Darwin SIGUSR1: must be suppressed for LIO_WAIT too
  DarwinAiocb l2 = make_cb(fd, 32, lbuf2, 4, kLioNop);
  uint64_t llist[3] = {ptr(&l1), 0, ptr(&l2)};
  reset_signals();
  r = run(B_lio_listio, kLioWait, ptr(llist), 3, 0);
  check(r.err == 0 && g_signal_count == 0,
        "lio_listio LIO_WAIT suppresses per-entry signal with write + NULL + NOP");
  check(run(B_aio_return, ptr(&l1)).v0 == 4, "lio_listio write reaped");
  check(run(B_aio_error, ptr(&l2)).err == d::EINVAL_, "LIO_NOP not queued");

  // LIO_NOWAIT with competing per-entry SIGUSR1 (30) and list-level SIGUSR2 (31):
  // only the single list-level SIGUSR2 must fire; per-entry SIGUSR1 must be suppressed.
  char lbuf3[4] = {};
  l1 = make_cb(fd, 32, lbuf2, 4, kLioRead);
  l1.sigevent.notify = kSigevSignal;
  l1.sigevent.signo = 30;  // Darwin SIGUSR1
  l2 = make_cb(fd, 32, lbuf3, 4, kLioRead);
  l2.sigevent.notify = kSigevSignal;
  l2.sigevent.signo = 30;  // Darwin SIGUSR1
  DarwinSigevent lsig{};
  lsig.notify = kSigevSignal;
  lsig.signo = 31;  // Darwin SIGUSR2
  reset_signals();
  uint64_t llist2[2] = {ptr(&l1), ptr(&l2)};
  r = run(B_lio_listio, kLioNoWait, ptr(llist2), 2, ptr(&lsig));
  check(r.err == 0 && g_signal_count == 1 && g_signals[0] == 31,
        "lio_listio LIO_NOWAIT suppresses per-entry SIGUSR1 and delivers only list SIGUSR2");
  check(run(B_aio_return, ptr(&l1)).v0 == 4 && memcmp(lbuf2, "0123", 4) == 0 &&
            run(B_aio_return, ptr(&l2)).v0 == 4 && memcmp(lbuf3, "0123", 4) == 0,
        "lio_listio read payloads match");

  // LIO_NOWAIT with NULL list event and per-entry SIGUSR1: zero signals delivered.
  reset_signals();
  l1 = make_cb(fd, 32, lbuf2, 4, kLioRead);
  l1.sigevent.notify = kSigevSignal;
  l1.sigevent.signo = 30;  // Darwin SIGUSR1
  uint64_t lnullsig[1] = {ptr(&l1)};
  r = run(B_lio_listio, kLioNoWait, ptr(lnullsig), 1, 0);
  check(r.err == 0 && g_signal_count == 0,
        "lio_listio LIO_NOWAIT with NULL list event suppresses per-entry signal");
  check(run(B_aio_return, ptr(&l1)).v0 == 4, "lio_listio NULL-event op reaped");

  // LIO_WAIT ignores sig even when non-null/invalid per POSIX.
  g_deny_addr = 0xdeadbeefULL;
  l1 = make_cb(fd, 32, lbuf1, 4, kLioWrite);
  uint64_t lwait_ig[1] = {ptr(&l1)};
  check(run(B_lio_listio, kLioWait, ptr(lwait_ig), 1, g_deny_addr).err == 0 &&
            run(B_aio_return, ptr(&l1)).v0 == 4,
        "lio_listio LIO_WAIT ignores sig pointer");
  g_deny_addr = 0;

  check(run(B_lio_listio, 99, ptr(llist2), 1, 0).err == d::EINVAL_, "lio_listio bad mode");
  check(run(B_lio_listio, kLioWait, ptr(llist2), kAioListioMax + 1, 0).err == d::EINVAL_,
        "lio_listio nent > AIO_LISTIO_MAX");

  // Validation failure in lio_listio rejects the entire batch before executing any I/O:
  // file remains unmodified and earlier valid entries are not queued.
  check(pwrite(fd, "KEEP", 4, 48) == 4, "seed lio_listio validation region");
  char overbuf[] = "OVER";
  char check48[4] = {};
  DarwinAiocb lwr = make_cb(fd, 48, overbuf, 4, kLioWrite);
  DarwinAiocb lbad = make_cb(999999, 0, lbuf2, 4, kLioRead);
  uint64_t lbadlist[2] = {ptr(&lwr), ptr(&lbad)};
  check(run(B_lio_listio, kLioWait, ptr(lbadlist), 2, 0).err == d::EBADF_,
        "lio_listio propagates EBADF on invalid entry");
  check(pread(fd, check48, 4, 48) == 4 && memcmp(check48, "KEEP", 4) == 0,
        "lio_listio validation failure leaves file untouched");
  check(run(B_aio_error, ptr(&lwr)).err == d::EINVAL_ &&
            run(B_aio_error, ptr(&lbad)).err == d::EINVAL_,
        "lio_listio validation failure queues no entries");

  // Bad opcode after valid write also rejects batch with EINVAL and no writes.
  DarwinAiocb lbadop = make_cb(fd, 48, lbuf2, 4, 99);
  uint64_t lbadop_list[2] = {ptr(&lwr), ptr(&lbadop)};
  check(run(B_lio_listio, kLioWait, ptr(lbadop_list), 2, 0).err == d::EINVAL_ &&
            pread(fd, check48, 4, 48) == 4 && memcmp(check48, "KEEP", 4) == 0 &&
            run(B_aio_error, ptr(&lwr)).err == d::EINVAL_,
        "lio_listio bad opcode rejects whole batch with EINVAL");

  // Faulting aiocb pointer after valid write rejects batch with EFAULT and no writes.
  g_deny_addr = 0xfeedfaceULL;
  uint64_t lfault_list[2] = {ptr(&lwr), g_deny_addr};
  check(run(B_lio_listio, kLioWait, ptr(lfault_list), 2, 0).err == d::EFAULT_ &&
            pread(fd, check48, 4, 48) == 4 && memcmp(check48, "KEEP", 4) == 0 &&
            run(B_aio_error, ptr(&lwr)).err == d::EINVAL_,
        "lio_listio bad aiocb pointer rejects whole batch with EFAULT");
  g_deny_addr = 0;

  // Enqueue failure (duplicate unreturned aiocb) is distinct from validation failure:
  // earlier valid entry in the batch runs and can be reaped, and lio_listio returns EAGAIN.
  char enqbuf[] = "ENQ!";
  DarwinAiocb held = make_cb(fd, 32, lbuf1, 4, kLioWrite);
  check(run(B_aio_write, ptr(&held)).err == 0, "seed unreturned aiocb for enqueue-failure check");
  DarwinAiocb lenq = make_cb(fd, 48, enqbuf, 4, kLioWrite);
  uint64_t lenq_list[2] = {ptr(&lenq), ptr(&held)};
  check(run(B_lio_listio, kLioNoWait, ptr(lenq_list), 2, 0).err == d::EAGAIN_,
        "lio_listio duplicate active aiocb returns EAGAIN");
  check(run(B_aio_return, ptr(&lenq)).v0 == 4 && pread(fd, check48, 4, 48) == 4 &&
            memcmp(check48, "ENQ!", 4) == 0,
        "lio_listio earlier valid entry runs and is reapable on enqueue EAGAIN");
  check(run(B_aio_return, ptr(&held)).v0 == 4, "reap held aiocb after enqueue-failure check");

  // 7. Error cases: pipe -> ESPIPE, bad fd / log fd / wrong mode -> EBADF, bad fields -> EINVAL/EFAULT.
  int rofd = open("/dev/null", O_RDONLY);
  int wofd = open("/dev/null", O_WRONLY);
  check(rofd >= 0 && wofd >= 0, "open /dev/null RO and WO");
  if (rofd >= 0 && wofd >= 0) {
    DarwinAiocb mro = make_cb(rofd, 0, wbuf, 4);
    check(run(B_aio_write, ptr(&mro)).err == d::EBADF_, "aio_write on O_RDONLY returns EBADF");
    check(run(B_aio_fsync, kDarwinOSync, ptr(&mro)).err == d::EBADF_,
          "aio_fsync on O_RDONLY returns EBADF");
    DarwinAiocb mwo = make_cb(wofd, 0, rbuf, 4);
    check(run(B_aio_read, ptr(&mwo)).err == d::EBADF_, "aio_read on O_WRONLY returns EBADF");
    close(rofd);
    close(wofd);
  }

  // Failed I/O completion: aio_read on a directory submits, completes with EISDIR and ret == -1.
  // Android app users may read their temporary directory but not the filesystem root.
  int dirfd = tmp && *tmp ? open(tmp, O_RDONLY | O_DIRECTORY) : -1;
  if (dirfd < 0) dirfd = open("/", O_RDONLY | O_DIRECTORY);
  check(dirfd >= 0, "open directory for aio_read");
  if (dirfd >= 0) {
    DarwinAiocb dcb = make_cb(dirfd, 0, rbuf, 4);
    check(run(B_aio_read, ptr(&dcb)).err == 0, "aio_read on dir submits");
    r = run(B_aio_error, ptr(&dcb));
    check(r.err == 0 && r.v0 == d::EISDIR_, "aio_error on dir read reports EISDIR");
    r = run(B_aio_return, ptr(&dcb));
    check(r.err == 0 && static_cast<int64_t>(r.v0) == -1,
          "aio_return on failed I/O returns -1 with err=0");

    // Runtime I/O failure inside LIO_WAIT: both ops are valid and queued, call returns EIO.
    DarwinAiocb lok_rd = make_cb(fd, 48, lbuf2, 4, kLioRead);
    DarwinAiocb ldir_rd = make_cb(dirfd, 0, rbuf, 4, kLioRead);
    uint64_t lio_fail[2] = {ptr(&lok_rd), ptr(&ldir_rd)};
    check(run(B_lio_listio, kLioWait, ptr(lio_fail), 2, 0).err == d::EIO_,
          "lio_listio LIO_WAIT runtime I/O error returns EIO");
    check(run(B_aio_return, ptr(&lok_rd)).v0 == 4 && memcmp(lbuf2, "ENQ!", 4) == 0,
          "lio_listio LIO_WAIT valid op completes alongside runtime I/O error");
    r = run(B_aio_error, ptr(&ldir_rd));
    check(r.err == 0 && r.v0 == d::EISDIR_ &&
              static_cast<int64_t>(run(B_aio_return, ptr(&ldir_rd)).v0) == -1,
          "lio_listio LIO_WAIT failed op reports EISDIR and ret -1");
    close(dirfd);
  }

  // aio_read retries once after prepare_write clears a read-only/unwritable page.
  long pg = sysconf(_SC_PAGESIZE);
  void* ro_page = mmap(nullptr, static_cast<size_t>(pg), PROT_READ, MAP_PRIVATE | MAP_ANONYMOUS, -1,
                       0);
  check(ro_page != MAP_FAILED, "mmap PROT_READ page");
  if (ro_page != MAP_FAILED) {
    g_prep_addr = ptr(ro_page);
    g_prep_calls = 0;
    DarwinAiocb prcb = make_cb(fd, 8, ro_page, 12);
    check(run(B_aio_read, ptr(&prcb)).err == 0 && g_prep_calls == 1,
          "aio_read invokes prepare_write on EFAULT");
    r = run(B_aio_return, ptr(&prcb));
    check(r.err == 0 && r.v0 == 12 && memcmp(ro_page, "hello-idroid", 12) == 0,
          "aio_read succeeds after prepare_write");
    g_prep_addr = 0;
    munmap(ro_page, static_cast<size_t>(pg));
  }
  int pfd[2];
  check(pipe(pfd) == 0, "create pipe");
  DarwinAiocb pcb = make_cb(pfd[0], 0, rbuf, 4);
  check(run(B_aio_read, ptr(&pcb)).err == d::ESPIPE_, "aio_read on pipe returns ESPIPE");
  DarwinAiocb pwcb = make_cb(pfd[1], 0, wbuf, 4);
  check(run(B_aio_write, ptr(&pwcb)).err == d::ESPIPE_, "aio_write on pipe returns ESPIPE");
  close(pfd[0]);
  close(pfd[1]);

  DarwinAiocb bad = make_cb(1000, 0, wbuf, 4);
  check(run(B_aio_write, ptr(&bad)).err == d::EBADF_, "kLogFd rejected with EBADF");
  bad = make_cb(fd, -1, wbuf, 4);
  check(run(B_aio_write, ptr(&bad)).err == d::EINVAL_, "negative offset returns EINVAL");
  bad = make_cb(fd, 0, nullptr, 4);
  check(run(B_aio_write, ptr(&bad)).err == d::EINVAL_, "null buf returns EINVAL");

  // XNU ignores aio_reqprio (uninitialized stack aiocb with negative reqprio is accepted).
  DarwinAiocb priocb = make_cb(fd, 0, wbuf, 4);
  priocb.reqprio = -42;
  check(run(B_aio_write, ptr(&priocb)).err == 0 && run(B_aio_return, ptr(&priocb)).v0 == 4,
        "negative aio_reqprio ignored like XNU");

  // Out-of-guest aio_buf (e.g. __PAGEZERO < 4 GiB) never touches host memory and completes
  // with aio_error == EFAULT and aio_return == -1, matching unmapped guest pages.
  g_deny_addr = ptr(wbuf);
  bad = make_cb(fd, 0, wbuf, 4);
  check(run(B_aio_write, ptr(&bad)).err == 0, "out-of-guest buf submits without touching host mem");
  r = run(B_aio_error, ptr(&bad));
  check(r.err == 0 && r.v0 == d::EFAULT_, "aio_error on out-of-guest buf reports EFAULT");
  r = run(B_aio_return, ptr(&bad));
  check(r.err == 0 && static_cast<int64_t>(r.v0) == -1,
        "aio_return on out-of-guest buf returns -1");
  g_deny_addr = 0;

  // aio_cancel fd mismatch -> EBADF, plus concurrent aio_write -> aio_fsync ordering
  // on both the same fd (O_SYNC) and a dup'd fd to the same inode (O_DSYNC).
  int dupfd = dup(fd);
  check(dupfd >= 0, "dup fd");
  DarwinAiocb mcb = make_cb(fd, 0, wbuf, 4);
  check(run(B_aio_cancel, static_cast<uint64_t>(dupfd), ptr(&mcb)).err == d::EBADF_,
        "aio_cancel fd mismatch returns EBADF");
  test_fsync_waits_for_write(fd, fd, kDarwinOSync, 64, "O_SYNC same fd");
  if (dupfd >= 0) {
    test_fsync_waits_for_write(fd, dupfd, kDarwinODSync, 72, "O_DSYNC dup fd");
    close(dupfd);
  }

  // 8. aio_suspend when empty -> EINVAL; timeout with unrelated work -> EAGAIN; reset clears table.
  check(run(B_aio_suspend, ptr(list1), 1, ptr(&zero)).err == d::EINVAL_,
        "aio_suspend with empty table returns EINVAL");
  DarwinAiocb kcb = make_cb(fd, 0, wbuf, 4);
  check(run(B_aio_write, ptr(&kcb)).err == 0, "queue request for suspend/reset check");
  uint64_t other[1] = {ptr(&bad)};
  check(run(B_aio_suspend, ptr(other), 1, ptr(&zero)).err == d::EAGAIN_,
        "aio_suspend timeout on unmatched aiocbp returns EAGAIN");
  reset();
  check(run(B_aio_error, ptr(&kcb)).err == d::EINVAL_, "reset() clears pending/done requests");

  // 9. Fill the completion table, then punch a hole before the last live request.
  static DarwinAiocb slots[257];
  bool filled = true;
  for (int i = 0; i <= 256; ++i) {
    slots[i] = make_cb(fd, 0, rbuf, 1);
    if (i < 256 && run(B_aio_read, ptr(&slots[i])).err) filled = false;
  }
  check(filled && run(B_aio_read, ptr(&slots[256])).err == d::EAGAIN_, "full AIO table refuses overflow");
  check(run(B_aio_return, ptr(&slots[1])).v0 == 1 &&
            run(B_aio_read, ptr(&slots[255])).err == d::EAGAIN_ &&
            run(B_aio_read, ptr(&slots[256])).err == 0,
        "reuse a hole without admitting a duplicate beyond it");
  bool drained = true;
  for (int i = 2; i < 256; ++i)
    if (run(B_aio_return, ptr(&slots[i])).v0 != 1) drained = false;
  uint64_t last[] = {ptr(&slots[256])};
  check(drained && run(B_aio_suspend, ptr(last), 1, ptr(&zero)).err == 0 &&
            run(B_aio_return, ptr(&slots[256])).v0 == 1 && run(B_aio_return, ptr(&slots[0])).v0 == 1 &&
            run(B_aio_suspend, ptr(last), 1, ptr(&zero)).err == d::EINVAL_,
        "trimming a sparse tail preserves other requests and eventually empties the table");

  // 10. aio_suspend releases constrained workqueue concurrency via BlockingGuard.
  {
    static int guard_enters = 0;
    static int guard_leaves = 0;
    guard_enters = 0;
    guard_leaves = 0;
    auto* prev_enter = idroid::threads::g_blocking_enter;
    auto* prev_leave = idroid::threads::g_blocking_leave;
    bool prev_worker = idroid::threads::t_constrained_worker;
    idroid::threads::g_blocking_enter = [](bool* active) {
      ++guard_enters;
      *active = true;
    };
    idroid::threads::g_blocking_leave = [](bool active) {
      if (active) ++guard_leaves;
    };
    idroid::threads::t_constrained_worker = true;

    DarwinAiocb qcb = make_cb(fd, 0, wbuf, 4);
    check(run(B_aio_write, ptr(&qcb)).err == 0, "queue request for BlockingGuard suspend check");
    uint64_t other_bg[1] = {ptr(&bad)};
    d::timespec_ short_ts{0, 1000000};  // 1 ms
    check(run(B_aio_suspend, ptr(other_bg), 1, ptr(&short_ts)).err == d::EAGAIN_,
          "aio_suspend timeout returns EAGAIN under BlockingGuard");
    check(run(B_aio_return, ptr(&qcb)).v0 == 4, "consume completed request after BlockingGuard check");

    idroid::threads::t_constrained_worker = prev_worker;
    idroid::threads::g_blocking_enter = prev_enter;
    idroid::threads::g_blocking_leave = prev_leave;
    check(guard_enters >= 1 && guard_enters == guard_leaves,
          "aio_suspend enters and leaves BlockingGuard on constrained worker");
  }

  // 11. aio_suspend honors thread_ending and guest signals via location_wait while
  // retrying across host-internal EINTR (e.g. thread_suspend).
  {
    static volatile sig_atomic_t usr1_hits = 0;
    static volatile sig_atomic_t usr1_set_guest = 0;
    struct sigaction sa{}, old_sa{};
    sa.sa_handler = [](int) {
      ++usr1_hits;
      if (usr1_set_guest) {
        g_sig_pending = 1;
        if (auto* w = __atomic_load_n(&g_fake_thread.location_wait, __ATOMIC_ACQUIRE)) {
          w->fetch_add(1, std::memory_order_release);
        }
      }
    };
    sigemptyset(&sa.sa_mask);
    const bool installed_sig = sigaction(SIGUSR1, &sa, &old_sa) == 0;
    check(installed_sig, "aio_suspend signal test: install SIGUSR1 handler");

    if (installed_sig) {
      // Seed one in-flight gated write so aio_suspend has an active pending entry.
      char gdata[] = "WAIT";
      DarwinAiocb gcb = make_cb(fd, 80, gdata, 4);
      uint64_t glist[1] = {ptr(&gcb)};
      d::timespec_ long_ts{5, 0};

      auto start_gated_write = [&](pthread_t* out_th) -> bool {
        pthread_mutex_lock(&g_write_gate.mu);
        g_write_gate.entered = false;
        g_write_gate.release = false;
        pthread_mutex_unlock(&g_write_gate.mu);
        g_gate_addr.store(ptr(gdata), std::memory_order_release);
        struct Arg { DarwinAiocb* cb; };
        static Arg arg;
        arg.cb = &gcb;
        if (pthread_create(out_th, nullptr,
                           [](void* p) -> void* {
                             auto* a = static_cast<Arg*>(p);
                             run(B_aio_write, ptr(a->cb));
                             return nullptr;
                           },
                           &arg) != 0) {
          g_gate_addr.store(0, std::memory_order_release);
          return false;
        }
        pthread_mutex_lock(&g_write_gate.mu);
        while (!g_write_gate.entered) pthread_cond_wait(&g_write_gate.cv, &g_write_gate.mu);
        pthread_mutex_unlock(&g_write_gate.mu);
        return true;
      };
      auto finish_gated_write = [&](pthread_t th) {
        pthread_mutex_lock(&g_write_gate.mu);
        g_write_gate.release = true;
        pthread_cond_broadcast(&g_write_gate.cv);
        pthread_mutex_unlock(&g_write_gate.mu);
        pthread_join(th, nullptr);
        g_gate_addr.store(0, std::memory_order_release);
        run(B_aio_return, ptr(&gcb));
      };

      // 11a. thread_ending() returns EINTR immediately without sleeping.
      pthread_t wth{};
      if (start_gated_write(&wth)) {
        g_thread_ending.store(true, std::memory_order_release);
        auto tr = run(B_aio_suspend, ptr(glist), 1, ptr(&long_ts));
        g_thread_ending.store(false, std::memory_order_release);
        check(tr.err == d::EINTR_ && g_fake_thread.location_wait == nullptr,
              "aio_suspend returns EINTR immediately when thread_ending");

        // 11b. Guest signal arriving after pre-check (via BlockingGuard hook) wakes via location_wait.
        static bool saw_loc = false;
        saw_loc = false;
        auto* prev_enter = idroid::threads::g_blocking_enter;
        auto* prev_leave = idroid::threads::g_blocking_leave;
        bool prev_worker = idroid::threads::t_constrained_worker;
        idroid::threads::t_constrained_worker = true;
        idroid::threads::g_blocking_enter = [](bool* active) {
          *active = true;
          if (auto* w = __atomic_load_n(&g_fake_thread.location_wait, __ATOMIC_ACQUIRE)) {
            saw_loc = true;
            g_sig_pending = 1;
            w->fetch_add(1, std::memory_order_release);
            shm::futex_wake_all(w);
          }
        };
        idroid::threads::g_blocking_leave = [](bool) {};
        g_sig_pending = 0;
        timespec t0{}, t1{};
        clock_gettime(CLOCK_MONOTONIC, &t0);
        auto wr = run(B_aio_suspend, ptr(glist), 1, ptr(&long_ts));
        clock_gettime(CLOCK_MONOTONIC, &t1);
        idroid::threads::t_constrained_worker = prev_worker;
        idroid::threads::g_blocking_enter = prev_enter;
        idroid::threads::g_blocking_leave = prev_leave;
        g_sig_pending = 0;
        const int64_t win_ms =
            (t1.tv_sec - t0.tv_sec) * 1000LL + (t1.tv_nsec - t0.tv_nsec) / 1000000LL;
        check(wr.err == d::EINTR_ && saw_loc && win_ms < 1000 &&
                  g_fake_thread.location_wait == nullptr,
              "aio_suspend wakes via location_wait on check-to-sleep guest signal");

        // 11c. Host-internal SIGUSR1 (no pending guest signal) retries until write finishes.
        struct SigCtx { pthread_t target; bool release_write; };
        SigCtx sctx{pthread_self(), true};
        usr1_hits = 0;
        usr1_set_guest = 0;
        pthread_t sth{};
        const bool spawned_host =
            pthread_create(&sth, nullptr,
                           [](void* p) -> void* {
                             auto* c = static_cast<SigCtx*>(p);
                             timespec dly{0, 15000000};
                             nanosleep(&dly, nullptr);
                             pthread_kill(c->target, SIGUSR1);
                             if (c->release_write) {
                               nanosleep(&dly, nullptr);
                               pthread_mutex_lock(&g_write_gate.mu);
                               g_write_gate.release = true;
                               pthread_cond_broadcast(&g_write_gate.cv);
                               pthread_mutex_unlock(&g_write_gate.mu);
                             }
                             return nullptr;
                           },
                           &sctx) == 0;
        check(spawned_host, "aio_suspend signal test: spawn host-EINTR waker");
        if (spawned_host) {
          auto hr = run(B_aio_suspend, ptr(glist), 1, ptr(&long_ts));
          pthread_join(sth, nullptr);
          check(hr.err == 0 && usr1_hits >= 1 && g_fake_thread.location_wait == nullptr,
                "aio_suspend ignores host-internal EINTR and completes once write finishes");
        }
        finish_gated_write(wth);
      } else {
        check(false, "aio_suspend signal test: start gated write");
      }

      // 11d. Pending guest signal via real SIGUSR1 interrupts 5 s aio_suspend promptly.
      if (start_gated_write(&wth)) {
        struct SigOnly { pthread_t target; };
        SigOnly so{pthread_self()};
        usr1_hits = 0;
        usr1_set_guest = 1;
        g_sig_pending = 0;
        pthread_t sth2{};
        const bool spawned_guest =
            pthread_create(&sth2, nullptr,
                           [](void* p) -> void* {
                             auto* c = static_cast<SigOnly*>(p);
                             timespec dly{0, 15000000};
                             nanosleep(&dly, nullptr);
                             pthread_kill(c->target, SIGUSR1);
                             return nullptr;
                           },
                           &so) == 0;
        check(spawned_guest, "aio_suspend signal test: spawn guest-signal waker");
        if (spawned_guest) {
          timespec t0{}, t1{};
          clock_gettime(CLOCK_MONOTONIC, &t0);
          auto gr = run(B_aio_suspend, ptr(glist), 1, ptr(&long_ts));
          clock_gettime(CLOCK_MONOTONIC, &t1);
          pthread_join(sth2, nullptr);
          const int64_t g_ms =
              (t1.tv_sec - t0.tv_sec) * 1000LL + (t1.tv_nsec - t0.tv_nsec) / 1000000LL;
          check(gr.err == d::EINTR_ && g_ms < 1000 && usr1_hits >= 1 &&
                    g_fake_thread.location_wait == nullptr,
                "aio_suspend returns EINTR promptly on pending guest signal");
        }
        g_sig_pending = 0;
        usr1_set_guest = 0;
        finish_gated_write(wth);
      } else {
        check(false, "aio_suspend signal test: start gated write for guest signal");
      }

      sigaction(SIGUSR1, &old_sa, nullptr);
    }
  }

  close(fd);
  if (failures) return 1;
  puts("done");
  return 0;
}
