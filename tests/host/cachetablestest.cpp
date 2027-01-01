// SPDX-License-Identifier: GPL-3.0-or-later

// vm::drop_cache_tables: the shared cache's clean read-only file mappings give their page tables
// back and keep their bytes and protection; rewritten, writable and foreign ones stay as they
// are. And ipc::ask_drop_tables, which has a process's watcher do it.
#include "syscalls.h"

#include <sys/mman.h>

#include <atomic>
#include <string>
#include <thread>

#include "../../kernel/ipc.h"

extern "C" void* __real_mremap(void*, size_t, size_t, int, void*);
extern "C" int __real_clock_gettime(clockid_t, timespec*);

namespace {

std::atomic<int> g_fail{0};        // the next calls of mremap to fail
std::atomic<bool> g_late{false};   // the next one comes long after the drop's last look
std::atomic<bool> g_slept{false};  // the phone slept a minute, as the other threads see it

const uint64_t kHostPage = static_cast<uint64_t>(sysconf(_SC_PAGESIZE));
const uint64_t kTable = kHostPage / 8 * kHostPage;  // what one table of pages maps
constexpr int kTables = 64;
const uint64_t kSize = kTables * kTable;

long table_kb() {
  long kb = -1;
  if (FILE* f = fopen("/proc/self/status", "re")) {
    char line[128];
    while (kb < 0 && fgets(line, sizeof line, f)) sscanf(line, "VmPTE: %ld", &kb);
    fclose(f);
  }
  return kb;
}

// The protection of the mapping that starts at `at`, "" if there is none.
std::string perms(uint64_t at) {
  std::string found;
  if (FILE* f = fopen("/proc/self/maps", "re")) {
    char line[768], prot[5];
    unsigned long long lo;
    while (found.empty() && fgets(line, sizeof line, f))
      if (sscanf(line, "%llx-%*x %4s", &lo, prot) == 2 && lo == at) found = prot;
    fclose(f);
  }
  return found;
}

// A sparse file with its own number at the start of every kTable bytes.
int numbered_file(const std::string& path) {
  const int fd = open(path.c_str(), O_RDWR | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
  if (fd < 0 || ftruncate(fd, static_cast<off_t>(kSize))) return -1;
  for (uint64_t at = 0; at < kSize; at += kTable)
    if (pwrite(fd, &at, sizeof at, static_cast<off_t>(at)) != sizeof at) return -1;
  return fd;
}

bool map(uint64_t at, int prot, int flags, int fd) {
  return mmap(reinterpret_cast<void*>(at), kSize, prot, flags | MAP_FIXED, fd, 0) != MAP_FAILED;
}

// Whether this Linux can move a file's mapping and leave it there (5.13).
bool takes_tables(int fd) {
  void* from = mmap(nullptr, kHostPage, PROT_READ, MAP_PRIVATE, fd, 0);
  void* to = mmap(nullptr, kHostPage, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  const bool can = mremap(from, kHostPage, kHostPage, MREMAP_MAYMOVE | MREMAP_FIXED | MREMAP_DONTUNMAP, to) == to;
  munmap(from, kHostPage);
  munmap(to, kHostPage);
  return can;
}

int wrong_numbers(uint64_t base) {
  int wrong = 0;
  for (uint64_t at = 0; at < kSize; at += kTable)
    wrong += *reinterpret_cast<const volatile uint64_t*>(base + at) != at;
  return wrong;
}

std::atomic<int> g_asked{0};

// Until g_asked is `want`, for two seconds at most.
int asked(int want) {
  for (int i = 0; i < 2000 && g_asked != want; ++i) usleep(1000);
  return g_asked;
}

}  // namespace

extern "C" void* __wrap_mremap(void* at, size_t len, size_t new_len, int flags, void* to) {
  if (g_fail > 0) {
    --g_fail;
    errno = ENOMEM;
    return MAP_FAILED;
  }
  if (g_late.exchange(false)) usleep(50000);
  return __real_mremap(at, len, new_len, flags, to);
}

extern "C" int __wrap_clock_gettime(clockid_t clock, timespec* ts) {
  const int r = __real_clock_gettime(clock, ts);
  if (clock == CLOCK_BOOTTIME && g_slept && gettid() != getpid()) ts->tv_sec += 60;
  return r;
}

int main() {
  start("cachetables");
  ipc::init(proc::self_pid());
  const std::string path = std::string(path::root()) + "/cache";
  const int fd = numbered_file(path);
  if (fd < 0) {
    perror("cache");
    return 1;
  }
  if (!takes_tables(fd)) {
    printf("skipped: this Linux cannot take a file mapping's tables\n");
    return finish();
  }
  // kBetween lies between two ranges of the cache, as the gaps between its files do.
  enum { kClean, kWritten, kWritable, kShared, kBetween, kLast, kMaps };
  // On a table's edge, so that each mapping has its tables to itself.
  const uint64_t base = (guest_pages((kMaps + 1) * kSize) + kTable - 1) & ~(kTable - 1);
  auto at = [&](int i) { return base + static_cast<uint64_t>(i) * kSize; };
  expect("no cache", vm::drop_cache_tables(), 0);
  const vm::Range cache[] = {{at(kClean), at(kBetween)}, {at(kLast), at(kMaps)}};
  vm::set_ro_cache_ranges(cache, 2);
  expect("map clean", map(at(kClean), PROT_READ, MAP_PRIVATE, fd), true);
  expect("map written", map(at(kWritten), PROT_READ | PROT_WRITE, MAP_PRIVATE, fd), true);
  expect("map writable", map(at(kWritable), PROT_READ | PROT_WRITE, MAP_PRIVATE, fd), true);
  expect("map shared", map(at(kShared), PROT_READ, MAP_SHARED, fd), true);
  expect("map between", map(at(kBetween), PROT_READ, MAP_PRIVATE, fd), true);
  // Another protection, or it would be one mapping with kBetween but for its offset.
  expect("map last", map(at(kLast), PROT_READ | PROT_WRITE, MAP_PRIVATE, fd), true);
  auto* rewritten = reinterpret_cast<volatile uint64_t*>(at(kWritten) + 8);
  *rewritten = 42;
  expect("protect written", mprotect(reinterpret_cast<void*>(at(kWritten)), kSize, PROT_READ), 0);

  for (int i = 0; i < kMaps; ++i) expect("numbers before", wrong_numbers(at(i)), 0);
  const long before = table_kb();
  expect("mappings emptied", vm::drop_cache_tables(), 1);
  const long freed = before - table_kb();
  // The tables of the clean mapping, but for what the process used meanwhile.
  const long want = static_cast<long>(kTables * kHostPage / 1024);
  if (freed < want * 3 / 4 || freed > want * 9 / 8) {
    printf("FAIL tables given back: %ld KB, not about %ld\n", freed, want);
    ++g_failures;
  }
  for (int i = 0; i < kMaps; ++i) expect("numbers after", wrong_numbers(at(i)), 0);
  expect("rewritten word", *rewritten, 42);

  // Threads that read the mapping meanwhile see the file's bytes all along, also where Linux
  // refuses: then the mapping stays as it was, and the drop ends there.
  std::atomic<bool> stop{false};
  std::atomic<int> wrong{0};
  std::thread readers[3];
  for (auto& t : readers)
    t = std::thread([&] { while (!stop) wrong += wrong_numbers(at(kClean)); });
  for (int i = 0; i < 200; ++i) {
    const bool refuse = i % 4 == 3;
    if (refuse) g_fail = 1;
    expect("emptied under readers", vm::drop_cache_tables(), refuse ? 0 : 1);
    expect("refusals used", g_fail, 0);
    if (perms(at(kClean)) != "r--p") ++wrong;
  }
  stop = true;
  for (auto& t : readers) t.join();
  expect("wrong reads", wrong, 0);

  // While other threads change the cache, in whatever order, a drop undoes nothing of it.
  stop = false;
  std::thread dropper([&] { while (!stop) vm::drop_cache_tables(); });
  for (int i = 0; i < 300; ++i) {
    const bool none = i % 2 == 0;
    const int prot = none ? PROT_NONE : PROT_READ;
    if (i % 4 < 2) expect("mprotect", result(call(B_mprotect, at(kClean), kSize, prot)), 0);
    else expect("protect", vm::protect(at(kClean), kSize, prot), 0);
    std::this_thread::yield();
    if (perms(at(kClean)) != (none ? "---p" : "r--p")) ++wrong;
  }
  expect("protections undone", wrong, 0);

  // An exec puts its own mappings there with no drop under way or begun.
  for (int i = 0; i < 100; ++i) {
    vm::hold_cache_drops();
    auto* word = reinterpret_cast<volatile uint64_t*>(at(kClean) + 8);
    if (!map(at(kClean), PROT_READ | PROT_WRITE, MAP_PRIVATE, fd)) ++wrong;
    std::this_thread::yield();
    *word = static_cast<uint64_t>(i) + 1;
    std::this_thread::yield();
    if (mprotect(reinterpret_cast<void*>(at(kClean)), kSize, PROT_READ)) ++wrong;
    if (*word != static_cast<uint64_t>(i) + 1) ++wrong;
    if (!map(at(kClean), PROT_READ, MAP_PRIVATE, fd)) ++wrong;
    vm::allow_cache_drops();
    std::this_thread::yield();
  }
  expect("an exec's words lost", wrong, 0);

  // A thread that rewrites code loses no word to a drop.
  for (uint32_t i = 1; i <= 200; ++i) {
    const uint64_t word = at(kClean) + (i % kTables) * kTable + 16;
    if (!vm::write_code(word, &i, sizeof i, true) || *reinterpret_cast<const volatile uint32_t*>(word) != i) ++wrong;
    std::this_thread::yield();
    if (*reinterpret_cast<const volatile uint32_t*>(word) != i) ++wrong;
  }
  stop = true;
  dropper.join();
  expect("lost words", wrong, 0);

  vm::hold_cache_drops();
  expect("held", vm::drop_cache_tables(), -1);
  vm::allow_cache_drops();

  // Nor is a word lost that comes between a drop's last look and its move: it waits for the move.
  auto word_amid_drop = [&](uint64_t value, auto&& make_writable) {
    g_late = true;
    std::thread drop([] { vm::drop_cache_tables(); });
    for (int i = 0; i < 1000 && g_late; ++i) usleep(1000);
    expect("a drop under way", g_late.exchange(false), false);
    make_writable();
    auto* word = reinterpret_cast<volatile uint64_t*>(at(kClean) + 8);
    *word = value;
    drop.join();
    expect("a word amid a drop", *word, value);
  };
  expect("map for an exec", map(at(kClean), PROT_READ, MAP_PRIVATE, fd), true);
  word_amid_drop(43, [&] {
    vm::hold_cache_drops();
    expect("an exec's map", map(at(kClean), PROT_READ | PROT_WRITE, MAP_PRIVATE, fd), true);
  });
  vm::allow_cache_drops();

  // The file's name does not matter: the mapping stays the one it is.
  expect("map again", map(at(kClean), PROT_READ, MAP_PRIVATE, fd), true);
  expect("unlink", unlink(path.c_str()), 0);
  expect("a deleted file", vm::drop_cache_tables(), 1);
  expect("numbers of the deleted file", wrong_numbers(at(kClean)), 0);

  // A program wrote on the cache itself: everything stays. Between its ranges is not on it.
  vm::note_ro_cache_write(at(kBetween), vm::kPage);
  expect("a write between the ranges", vm::drop_cache_tables(), 1);
  word_amid_drop(44, [&] {
    expect("mprotect to write", result(call(B_mprotect, at(kClean), kSize, PROT_READ | PROT_WRITE)), 0);
  });
  expect("a cache written on", vm::drop_cache_tables(), -1);

  // Only a process with a watcher can be asked.
  const int32_t pid = proc::self_pid();
  ipc::on_drop_tables([] { ++g_asked; });
  expect("asked without a watcher", ipc::ask_drop_tables(pid), false);
  expect("a watcher", ipc::watch_fileports() >= 0, true);
  usleep(20000);
  expect("nothing left to do", g_asked, 0);
  expect("asked", ipc::ask_drop_tables(pid), true);
  expect("done once", asked(1), 1);
  g_slept = true;
  expect("asked before the phone slept", ipc::ask_drop_tables(pid), true);
  usleep(50000);
  expect("a request too old", g_asked, 1);
  g_slept = false;
  expect("asked again", ipc::ask_drop_tables(pid), true);
  expect("done again", asked(2), 2);
  expect("no such process", ipc::ask_drop_tables(pid + 1000), false);
  return finish();
}
