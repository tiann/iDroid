// SPDX-License-Identifier: GPL-3.0-or-later

// vm::drop_cache_tables: clean read-only file mappings give their page tables back and keep
// their bytes; rewritten, writable and foreign ones stay as they are.
#include "syscalls.h"

#include <sys/mman.h>

#include <atomic>
#include <string>
#include <thread>

namespace {

constexpr uint64_t kTable = 2ull << 20;  // what one 4 KB table of 4 KB pages maps
constexpr uint64_t kSize = 64 * kTable;

long table_kb() {
  long kb = -1;
  if (FILE* f = fopen("/proc/self/status", "re")) {
    char line[128];
    while (kb < 0 && fgets(line, sizeof line, f)) sscanf(line, "VmPTE: %ld", &kb);
    fclose(f);
  }
  return kb;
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

}  // namespace

int main() {
  start("cachetables");
  const std::string path = std::string(path::root()) + "/cache";
  const int fd = numbered_file(path);
  if (fd < 0) {
    perror("cache");
    return 1;
  }
  enum { kClean, kWritten, kWritable, kShared, kOutside, kMaps };
  // On a table's edge, so that each mapping has its tables to itself.
  const uint64_t base = (guest_pages((kMaps + 1) * kSize) + kTable - 1) & ~(kTable - 1);
  auto at = [&](int i) { return base + static_cast<uint64_t>(i) * kSize; };
  const vm::Range cache{at(kClean), at(kOutside)};
  expect("map clean", map(at(kClean), PROT_READ, MAP_PRIVATE, fd), true);
  expect("map written", map(at(kWritten), PROT_READ | PROT_WRITE, MAP_PRIVATE, fd), true);
  expect("map writable", map(at(kWritable), PROT_READ | PROT_WRITE, MAP_PRIVATE, fd), true);
  expect("map shared", map(at(kShared), PROT_READ, MAP_SHARED, fd), true);
  expect("map outside", map(at(kOutside), PROT_READ, MAP_PRIVATE, fd), true);
  auto* rewritten = reinterpret_cast<volatile uint64_t*>(at(kWritten) + 8);
  *rewritten = 42;
  expect("protect written", mprotect(reinterpret_cast<void*>(at(kWritten)), kSize, PROT_READ), 0);

  for (int i = 0; i < kMaps; ++i) expect("numbers before", wrong_numbers(at(i)), 0);
  // As kswapd does it: the pages go, their tables stay.
  madvise(reinterpret_cast<void*>(at(kClean)), kSize, MADV_DONTNEED);
  const long before = table_kb();
  expect("mappings replaced", vm::drop_cache_tables(cache.lo, cache.hi), 1);
  const long freed = before - table_kb();
  // One table for each kTable of the clean mapping, but for what the process used meanwhile.
  if (freed < 200 || freed > 260) {
    printf("FAIL tables given back: %ld KB, not about 256\n", freed);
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
  for (int i = 0; i < 200; ++i) expect("replaced under readers", vm::drop_cache_tables(cache.lo, cache.hi), 1);
  stop = true;
  for (auto& t : readers) t.join();
  expect("wrong reads", wrong, 0);

  // A thread that rewrites code loses no word to a drop.
  std::thread writer([&] {
    for (uint32_t i = 1; i <= 200; ++i) {
      const uint64_t word = at(kClean) + (i % 64) * kTable + 16;
      if (!vm::write_code(word, &i, sizeof i, true) || *reinterpret_cast<const volatile uint32_t*>(word) != i) ++wrong;
      std::this_thread::yield();
      if (*reinterpret_cast<const volatile uint32_t*>(word) != i) ++wrong;
    }
  });
  for (int i = 0; i < 200; ++i) vm::drop_cache_tables(cache.lo, cache.hi);
  writer.join();
  expect("lost words", wrong, 0);

  // A renamed file is still the same one. Another file at the path smaps gives is not put in
  // its place: a deleted file's path ends in " (deleted)", and a file can have that name.
  expect("map again", map(at(kClean), PROT_READ, MAP_PRIVATE, fd), true);
  const std::string old = path + ".old";
  expect("rename", rename(path.c_str(), old.c_str()), 0);
  expect("a renamed file", vm::drop_cache_tables(cache.lo, cache.hi), 1);
  expect("unlink", unlink(old.c_str()), 0);
  expect("a deleted file", vm::drop_cache_tables(cache.lo, cache.hi), 0);
  const int other = open((old + " (deleted)").c_str(), O_RDWR | O_CREAT | O_CLOEXEC, 0600);
  expect("another file", other >= 0 && ftruncate(other, static_cast<off_t>(kSize)) == 0, true);
  expect("another file at the path", vm::drop_cache_tables(cache.lo, cache.hi), 0);
  expect("numbers of the deleted file", wrong_numbers(at(kClean)), 0);
  close(other);

  // A program wrote on the cache itself: everything stays.
  vm::set_ro_cache_ranges(&cache, 1);
  vm::note_ro_cache_write(at(kClean), vm::kPage);
  expect("a cache written on", vm::drop_cache_tables(cache.lo, cache.hi), -1);
  return finish();
}
