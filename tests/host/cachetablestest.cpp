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

extern "C" void* __real_mmap(void*, size_t, int, int, int, off_t);

namespace {

// The next g_fail file mappings over others fail; a late failure has unmapped the range by then.
std::atomic<int> g_fail{0};
std::atomic<bool> g_fail_late{false};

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

extern "C" void* __wrap_mmap(void* at, size_t len, int prot, int flags, int fd, off_t off) {
  if (fd >= 0 && (flags & MAP_FIXED) && g_fail > 0) {
    --g_fail;
    if (g_fail_late) munmap(at, len);
    errno = ENOMEM;
    return MAP_FAILED;
  }
  return __real_mmap(at, len, prot, flags, fd, off);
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
  expect("mappings replaced", vm::drop_cache_tables(), 1);
  const long freed = before - table_kb();
  // The tables of the clean mapping, but for what the process used meanwhile.
  const long want = static_cast<long>(kTables * kHostPage / 1024);
  if (freed < want * 3 / 4 || freed > want * 9 / 8) {
    printf("FAIL tables given back: %ld KB, not about %ld\n", freed, want);
    ++g_failures;
  }
  for (int i = 0; i < kMaps; ++i) expect("numbers after", wrong_numbers(at(i)), 0);
  expect("rewritten word", *rewritten, 42);

  // Threads that read the mapping meanwhile see the file's bytes all along.
  std::atomic<bool> stop{false};
  std::atomic<int> wrong{0};
  std::thread readers[3];
  for (auto& t : readers)
    t = std::thread([&] { while (!stop) wrong += wrong_numbers(at(kClean)); });
  for (int i = 0; i < 200; ++i) expect("replaced under readers", vm::drop_cache_tables(), 1);
  stop = true;
  for (auto& t : readers) t.join();
  expect("wrong reads", wrong, 0);

  // mmap fails, with the range as it was or unmapped by then: the bytes are there after.
  for (const bool late : {false, true}) {
    g_fail_late = late;
    g_fail = 3;
    expect("replaced after a failure", vm::drop_cache_tables(), late ? 1 : 0);
    expect("failures used", g_fail, late ? 0 : 2);
    g_fail = 0;
    expect("numbers after a failure", wrong_numbers(at(kClean)), 0);
    expect("protection after a failure", perms(at(kClean)) == "r--p", true);
  }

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

  // A renamed file is still the same one. Another file at the path smaps gives is not put in
  // its place: a deleted file's path ends in " (deleted)", and a file can have that name.
  expect("map again", map(at(kClean), PROT_READ, MAP_PRIVATE, fd), true);
  const std::string old = path + ".old";
  expect("rename", rename(path.c_str(), old.c_str()), 0);
  expect("a renamed file", vm::drop_cache_tables(), 1);
  expect("unlink", unlink(old.c_str()), 0);
  expect("a deleted file", vm::drop_cache_tables(), 0);
  const int other = open((old + " (deleted)").c_str(), O_RDWR | O_CREAT | O_CLOEXEC, 0600);
  expect("another file", other >= 0 && ftruncate(other, static_cast<off_t>(kSize)) == 0, true);
  expect("another file at the path", vm::drop_cache_tables(), 0);
  expect("numbers of the deleted file", wrong_numbers(at(kClean)), 0);
  close(other);

  // A program wrote on the cache itself: everything stays.
  vm::note_ro_cache_write(at(kBetween), vm::kPage);
  expect("a write between the ranges", vm::drop_cache_tables(), 0);
  vm::note_ro_cache_write(at(kClean), vm::kPage);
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
  expect("no such process", ipc::ask_drop_tables(pid + 1000), false);
  return finish();
}
