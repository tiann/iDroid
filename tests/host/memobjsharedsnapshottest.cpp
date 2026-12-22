// SPDX-License-Identifier: GPL-3.0-or-later

// Exercise real shared extraction before and after mmap. Only this test
// translation unit interposes mmap; production has no scheduling/test hook.
#define main existing_memobjtest_main
#include "memobjtest.cpp"
#undef main
#include "../../kernel/lock.h"

// Observe the extracting thread's real lock acquisitions only in this translation
// unit. The production futex Lock deliberately exposes no lock-state accessor.
namespace idroid::memobj {
namespace {
thread_local idroid::Lock* g_test_held_lock = nullptr;
thread_local bool g_test_notify_lock = false;
idroid::Lock* g_test_local_lock = nullptr;
std::atomic<bool> g_test_lock_attempt{false};
static idroid::Lock& observe_lock(idroid::Lock& lock) {
  if (g_test_notify_lock && &lock == g_test_local_lock)
    g_test_lock_attempt.store(true, std::memory_order_release);
  return lock;
}
struct Hold {
  idroid::Hold real;
  idroid::Lock* previous;
  explicit Hold(idroid::Lock& lock) : real(observe_lock(lock)), previous(g_test_held_lock) {
    g_test_held_lock = &lock;
  }
  ~Hold() { g_test_held_lock = previous; }
};
}  // namespace
}  // namespace idroid::memobj

static void* shared_handoff_mmap(void*, size_t, int, int, int, off_t);
static bool shorten_write;
static ssize_t shared_handoff_pwrite(int fd, const void* src, size_t n, off_t off) {
  if (shorten_write) {
    shorten_write = false;
    return pwrite(fd, src, n / 2, off);
  }
  return pwrite(fd, src, n, off);
}
#define pwrite shared_handoff_pwrite
#define mmap shared_handoff_mmap
#ifndef MEMOBJ_SNAPSHOT_SOURCE
#define MEMOBJ_SNAPSHOT_SOURCE "../../kernel/memobj.cpp"
#endif
#include MEMOBJ_SNAPSHOT_SOURCE
#undef mmap
#undef pwrite

static constexpr uint64_t kSource = 0x402000000ull;
static constexpr uint64_t kDest = 0x402100000ull;
static constexpr uint64_t kView = 0x402200000ull;
static constexpr uint64_t kLength = 128 * 1024;
static bool g_intercept = false;
static bool g_intercepted = false;
static bool g_split = false;
static bool g_before_mmap = false;
static uint32_t g_copy_port = 0;
static int g_copy_result = -1;
static int g_replacement = 0;
static pthread_t g_observer;
static bool g_observer_pending = false;

static void check_shared(bool ok, const char* message) {
  char label[160];
  snprintf(label, sizeof label, "%s %s shared handoff %s", g_before_mmap ? "before" : "after",
           g_split ? "split" : "single", message);
  check(ok, label);
}

static void* observe_shared(void*) {
  {
    memobj::SnapshotBacking snap;
    check_shared(!memobj::find_local_snapshot(kSource, kLength, &snap), "rejects stale snapshot records");
  }
  if (mmap(reinterpret_cast<void*>(kDest), kLength, PROT_READ | PROT_WRITE,
           MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0) == MAP_FAILED)
    fatal("map shared handoff copy target");
  const int copy_result = memobj::vm_copy(kSource, kLength, kDest);
  check_shared(copy_result == 0 && *reinterpret_cast<const uint8_t*>(kDest) == 0x69 &&
                   *reinterpret_cast<const uint8_t*>(kDest + kLength - 1) == 0x69,
               "vm_copy returns the current source bytes");
  vm::release(kDest, kLength);
  uint64_t size = kLength, entry_id = 0;
  uint32_t port = 0;
  const int entry_result = memobj::make_entry(&size, kSource, PROT_READ | 0x200000u, 0, &port);
  bool mapped = false;
  if (!entry_result && entry_of(port, &entry_id) == mig::Kobj::kMemEntry) {
    uint64_t view = kView;
    mapped = !memobj::map_entry(entry_id, &view, kLength, 0, 0, 0, true, PROT_READ);
  }
  check_shared(mapped && *reinterpret_cast<const uint8_t*>(kView) == 0x69 &&
                   *reinterpret_cast<const uint8_t*>(kView + kLength - 1) == 0x69,
               "VM_COPY entry returns the current source bytes");
  if (mapped) vm::release(kView, kLength);
  if (port) ipc::port_deallocate(port);
  return nullptr;
}

static void* copy_during_replacement(void*) {
  memobj::g_test_notify_lock = true;
  uint64_t size = kLength;
  g_copy_result = memobj::make_entry(&size, kSource, PROT_READ | 0x200000u, 0, &g_copy_port);
  return nullptr;
}

static void* shared_handoff_mmap(void* addr, size_t len, int prot, int flags, int fd, off_t off) {
  const bool intercept = g_intercept && reinterpret_cast<uint64_t>(addr) == kSource &&
      len == kLength && (flags & (MAP_SHARED | MAP_FIXED)) == (MAP_SHARED | MAP_FIXED);
  if (intercept && g_before_mmap) {
    g_intercept = false;
    g_intercepted = true;
    // The final old record is gone but the private VMA has not changed yet.
    // Wait for the peer's real LocalGuard attempt, not an arbitrary sleep.
    memobj::g_test_lock_attempt.store(false, std::memory_order_relaxed);
    if (pthread_create(&g_observer, nullptr, copy_during_replacement, nullptr))
      fatal("start pre-mmap shared observer");
    while (!memobj::g_test_lock_attempt.load(std::memory_order_acquire)) sched_yield();
    g_observer_pending = true;
    return mmap(addr, len, prot, flags, fd, off);
  }
  void* result = mmap(addr, len, prot, flags, fd, off);
  if (!intercept || result == MAP_FAILED) return result;
  g_intercept = false;
  g_intercepted = true;
  // The original file is no longer mapped. Force collect/reuse before the
  // extraction caller can replace its LocalMaps, then use both public APIs.
  memobj::collect_unlocked();
  int replacement_fd = memobj::new_backing(kLength, &g_replacement, true);
  void* replacement = mmap(nullptr, kLength, PROT_READ | PROT_WRITE, MAP_SHARED, replacement_fd, 0);
  if (replacement_fd < 0 || replacement == MAP_FAILED) fatal("create shared handoff replacement");
  memset(replacement, 0xa7, kLength);
  munmap(replacement, kLength);
  close(replacement_fd);
  // No observer exists yet: this samples the extracting thread's guard, not
  // a lock the new peer might itself acquire just after pthread_create.
  const bool remap_guarded = memobj::g_test_held_lock == &memobj::g_local_lock;
  if (pthread_create(&g_observer, nullptr, observe_shared, nullptr))
    fatal("start shared handoff observer");
  // The old implementation leaves lookup unlocked here: finish the observer
  // before returning. A serialized replacement holds LocalGuard, so join only
  // after make_entry has published its records and released that guard.
  if (remap_guarded) g_observer_pending = true;
  else pthread_join(g_observer, nullptr);
  return result;
}

static void test_code_ranges() {
  const uint64_t p = vm::kPage, a = kSource;
  auto generation = [] { return memobj::g_maps_gen.load(std::memory_order_acquire); };
  memobj::PrivateCode code{{{a, a + 6 * p}, {a + 6 * p, a + 9 * p}}, generation(), getpid()};
  check(!code.covers(a + 5 * p, a + 7 * p, generation()),
        "shared extraction rejects a request crossing adjacent RX mappings");
  memobj::bump_maps_gen(a + p, a + 2 * p);
  memobj::bump_maps_gen(a + 5 * p, a + 6 * p);
  check(code.covers(a + 2 * p, a + 5 * p, generation()) &&
            !code.covers(a + p, a + 3 * p, generation()) &&
            !code.covers(a + 4 * p, a + 6 * p, generation()),
        "shared extraction keeps only the unchanged middle of a private RX mapping");
  memobj::bump_maps_gen(a + 3 * p, a + 4 * p);
  check(!code.covers(a + 2 * p, a + 5 * p, generation()),
        "shared extraction rechecks a request spanning a changed page");
  check(code.covers(a + 7 * p, a + 8 * p, generation()) &&
            !code.covers(a + 3 * p, a + 4 * p, generation()),
        "a hit in another mapping does not validate an overwritten page");
  memobj::bump_maps_gen();
  check(!code.covers(a + 2 * p, a + 3 * p, generation()),
        "shared extraction discards a range after an unlocated change");
  code = {{{a, a + p}}, generation(), getpid()};
  for (uint64_t i = 0; i <= memobj::kMapsChanges; ++i) memobj::bump_maps_gen(a + p, a + 2 * p);
  check(!code.covers(a, a + p, generation()), "shared extraction rejects an expired change log");

  // Force the text fallback and distinguish real RX pages from a hole
  // and a readable page in the middle of the same allocation.
  void* src = mmap(reinterpret_cast<void*>(a), 5 * p, PROT_READ | PROT_EXEC,
                   MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0);
  if (src == MAP_FAILED || mprotect(reinterpret_cast<void*>(a + p), p, PROT_READ) ||
      munmap(reinterpret_cast<void*>(a + 3 * p), p))
    fatal("prepare split private code");
  const bool query = memobj::procmap_query_enabled().exchange(false);
  code.refresh();
  memobj::procmap_query_enabled().store(query);
  check(code.covers(a, a + p, generation()) && code.covers(a + 4 * p, a + 5 * p, generation()) &&
            !code.covers(a + p, a + 2 * p, generation()) &&
            !code.covers(a + 3 * p, a + 4 * p, generation()),
        "the text snapshot covers disjoint private RX pages but not data or holes");
  munmap(src, 5 * p);
  memobj::bump_maps_gen(a, a + 5 * p);
}

static void test_short_code_write() {
  uint64_t len = vm::kPage;
  void* src = mmap(reinterpret_cast<void*>(kSource), len, PROT_READ | PROT_WRITE,
                   MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0);
  if (src == MAP_FAILED) fatal("map code write source");
  memset(src, 0x3a, len);
  if (mprotect(src, len, PROT_READ | PROT_EXEC)) fatal("protect code write source");
  memobj::bump_maps_gen(kSource, kSource + len);
  uint32_t port = 0;
  shorten_write = true;
  int kr = memobj::make_entry(&len, kSource, PROT_READ | PROT_EXEC, 0, &port);
  const auto* bytes = static_cast<const uint8_t*>(src);
  // A noexec backing directory can refuse extraction before the first write.
  check(((kr == 0 && port && !shorten_write) || (kr == 2 && !port && shorten_write)) &&
            std::all_of(bytes, bytes + vm::kPage, [](uint8_t c) { return c == 0x3a; }),
        "a short backing write preserves every byte of the extracted code page");
  shorten_write = false;
  vm::release(kSource, vm::kPage);
  if (port) ipc::port_deallocate(port);
  memobj::collect_unlocked();
}

// Keep simulated survivors isolated from the real file-backed handoff tests.
static void test_sweep_claims() {
  using namespace idroid::memobj;
  static Table table{};
  Table* original = g;
  g = &table;
  bool examined[kEntries]{};
  uint32_t generations[kEntries]{};
  constexpr int survivors = 3 * kDeadCollectStep;
  for (int i = 1; i <= survivors; ++i) {
    table.entries[i].used = true;
    examined[i] = true;
  }
  auto finish = [&](uint64_t token, bool complete) {
    table.used = survivors;
    table.dead_entries = survivors;
    table.dead_bytes = 0;
    int used = 0;
    shm::Hold hold(table.lock);
    finish_collect_locked(token, complete, examined, generations, &used);
  };
  auto trigger = [&] {
    table.dead_entries = table.dead_collect_at.load();
    table.used = table.dead_entries.load();
    return claim_threshold_collect();
  };
  auto take = [&] { return table.sweep.take([](auto*) { abort(); }); };
  finish(0, true);
  uint64_t token = trigger();
  check_shared(token != 0, "without the worker count collection stays synchronous");
  finish(token, false);
  table.sweep.start();
  token = trigger();
  check_shared(token != 0, "an incomplete scan cannot enable deferral");
  finish(token, true);
  check_shared(trigger() == 0 && take() == static_cast<uint32_t>(getpid()),
               "a routine pass queues the creator after a complete scan");
  table.dead_entries = survivors;
  check_shared(claim_threshold_collect(true) == 0, "worker skips a stale request");
  table.sweep.finish();

  for (bool bytes : {false, true}) {
    check_shared(trigger() == 0, "routine request remains pending");
    if (bytes) table.dead_bytes = table.dead_bytes_collect_at.load();
    else table.used = table.collect_at.load();
    token = claim_threshold_collect();
    check_shared(token != 0, bytes ? "byte pressure overrides a pending request"
                                   : "table pressure overrides a pending request");
    take();
    check_shared(claim_threshold_collect(true) == 0, "worker cannot duplicate an active scan");
    finish(token, true);
    table.sweep.finish();
  }
  check_shared(trigger() == 0, "worker can be requested again after pressure");
  take();
  token = claim_threshold_collect(true);
  check_shared(token != 0, "worker obtains a regular collection token without requeueing");
  finish(token, true);
  table.sweep.finish();
  g = original;
}

int main() {
  test_code_ranges();
  const char* base = getenv("TMPDIR");
  if (!base || !*base) base = access("/data/local/tmp", W_OK) == 0 ? "/data/local/tmp" : "/tmp";
  char root[256];
  snprintf(root, sizeof root, "%s/memobj-shared.XXXXXX", base);
  if (!mkdtemp(root)) fatal("make shared handoff directory");
  snprintf(path::g_shm_dir, sizeof path::g_shm_dir, "%s/.ikernel-shm", root);
  shm::init();
  memobj::init();
  test_sweep_claims();
  memobj::g_test_local_lock = &memobj::g_local_lock;
  test_short_code_write();
  for (bool before : {true, false}) {
    g_before_mmap = before;
    for (bool split : {false, true}) {
      g_split = split;
      if (mmap(reinterpret_cast<void*>(kSource), kLength, PROT_READ | PROT_WRITE,
               MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0) == MAP_FAILED)
        fatal("map shared handoff source");
      memset(reinterpret_cast<void*>(kSource), 0x69, kLength);
      uint64_t size = kLength;
      uint32_t snapshot_port = 0;
      if (memobj::make_entry(&size, kSource, PROT_READ | 0x200000u, 0, &snapshot_port))
        fatal("snapshot shared handoff source");
      ipc::port_deallocate(snapshot_port);
      // Logically READ-only guards survive prepare_write, the review's exact case.
      memobj::on_protect(kSource, kLength, PROT_READ);
      if (split) memobj::on_protect(kSource + kLength / 2, kLength / 2, PROT_READ | PROT_EXEC);
      g_intercept = true;
      g_intercepted = false;
      g_replacement = 0;
      g_copy_port = 0;
      g_copy_result = -1;
      size = kLength;
      uint32_t shared_port = 0;
      const int shared_result = memobj::make_entry(&size, kSource, PROT_READ | 0x400000u, 0, &shared_port);
      if (g_observer_pending) {
        pthread_join(g_observer, nullptr);
        g_observer_pending = false;
      }
      g_intercept = false;
      check_shared(shared_result == 0 && g_intercepted, "exercises the real replacement boundary");
      check_shared(*reinterpret_cast<const uint8_t*>(kSource) == 0x69 &&
                       *reinterpret_cast<const uint8_t*>(kSource + kLength - 1) == 0x69,
                   "preserves the owner's source bytes");
      if (before) {
        uint64_t shared_id = 0, copy_id = 0, view = kView;
        bool copy_ok = !g_copy_result && entry_of(g_copy_port, &copy_id) == mig::Kobj::kMemEntry &&
            !memobj::map_entry(copy_id, &view, kLength, 0, 0, 0, true, PROT_READ);
        check_shared(copy_ok, "VM_COPY completes across the pre-mmap boundary");
        int fd = entry_of(shared_port, &shared_id) == mig::Kobj::kMemEntry
            ? memobj::fd_for(static_cast<int>(shared_id), false) : -1;
        const uint8_t byte = 0xb3;
        bool written = fd >= 0 && pwrite(fd, &byte, 1, 0) == 1;
        if (fd >= 0) close(fd);
        check_shared(written && *reinterpret_cast<const uint8_t*>(kSource) == byte,
                     "VM_COPY leaves the owner's shared alias coherent");
        check_shared(copy_ok && *reinterpret_cast<const uint8_t*>(kView) == 0x69,
                     "VM_COPY bytes remain isolated from later shared writes");
        if (copy_ok) vm::release(kView, kLength);
        if (g_copy_port) ipc::port_deallocate(g_copy_port);
      }
      vm::release(kSource, kLength);
      if (shared_port) ipc::port_deallocate(shared_port);
      if (g_replacement) memobj::port_gone(g_replacement);
      memobj::collect_unlocked();
    }
  }
  cleanup_dir(path::g_shm_dir);
  if (rmdir(root)) fatal("remove shared handoff directory");
  printf("memobjsharedsnapshottest: %d passed, %d failed\n", g_pass, g_fail);
  return g_fail ? 1 : 0;
}
