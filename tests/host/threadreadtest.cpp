// SPDX-License-Identifier: GPL-3.0-or-later

// Synthetic AArch64 words only. Never execute the test image.
#include <algorithm>
#include <array>
#ifdef NDEBUG
#undef NDEBUG
#endif
#include <cassert>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <thread>
#include <vector>

#include "../../kernel/thread_reads.h"
#if defined(__linux__) && defined(__aarch64__)
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>
#include "../../kernel/log.h"
#include "../../kernel/shm.h"
void idroid::logf(const char*, ...) {}
void idroid::fatal(const char*, ...) { std::abort(); }
#endif

using namespace idroid::loader;
using Index = ThreadReadIndex<std::mutex>;
using Image = std::array<uint32_t, 259>;
constexpr uint32_t kNop = 0xD503201Fu;

static Image image() {
  Image words;
  words.fill(kNop);
  for (unsigned i = 0; i < 64; ++i) words[i * 3] = 0xD53BD040u + i;
  words[258] = 0xD53BD07Fu;
  return words;
}

// Independent scalar reference includes all destination registers and tails.
static void verify(const Image& before, const Image& after, uint64_t bytes) {
  for (unsigned i = 0; i < before.size(); ++i) {
    uint32_t expect = before[i];
    if (i < bytes / 4) {
      if (expect >= 0xD53BD040u && expect <= 0xD53BD05Fu) expect = 0xAA1F03E0u | (expect & 31);
      if (expect >= 0xD53BD060u && expect <= 0xD53BD07Fu) expect = 0xAA1203E0u | (expect & 31);
    }
    assert(after[i] == expect);
  }
}

static bool run(Index& index, const ThreadReadKey& key, const Image& before, bool stable = true) {
  Image after = before;
  bool read = false;
  bool hit = index.rewrite(key, after.data(), [&] { return stable; }, [&](ThreadReadSites& sites) {
    read = true;
    std::array<uint32_t, 17> buf;  // SIMD and scalar tails in the same block.
    auto block = [&](uint32_t* dst, size_t size, uint64_t offset) {
      assert(offset + size <= key.length && size <= sizeof(buf));
      std::memcpy(dst, before.data() + offset / 4, size);
      return true;
    };
    return collect_thread_reads(buf, key.length, block, sites);
  });
  assert(!hit || !read);
  verify(before, after, key.length);
  return hit;
}

static void test_buffered_scan() {
  const Image src = image();
  constexpr ThreadReadKey key{1, 2, sizeof(Image), 0, sizeof(Image), 3, 4, 5, 6};
  enum Scenario { ShortRead, Mismatch, Changed, Stable };
  for (auto mode : {ShortRead, Mismatch, Changed, Stable}) {
    Index index;
    Image mapped = src;
    unsigned reads = 0;
    bool reused = index.rewrite(key, mapped.data(), [&] {
      if (mode != ShortRead) assert(mapped == src);
      return mode != Changed;
    }, [&](ThreadReadSites& sites) {
      std::array<uint32_t, 32> buf;
      auto block = [&](uint32_t* dst, size_t size, uint64_t off) {
        assert(mapped == src && off == reads * sizeof(buf) && off + size <= key.length);
        ++reads;
        std::memcpy(dst, src.data() + off / 4, size);
        if (mode == ShortRead && reads == 2) return false;
        if (mode == Mismatch && off + size == key.length) dst[size / 4 - 1] = 0xd53bd040u;
        return true;
      };
      return collect_thread_reads(buf, key.length, block, sites);
    });
    assert(!reused && reads == (mode == ShortRead ? 2u : 9u));
    verify(src, mapped, sizeof(src));
    // A failed read can still publish a stable in-place scan. Neither a
    // mismatched last word nor a failed version check may publish anything.
    assert(run(index, key, src) == (mode == ShortRead || mode == Stable));
    assert(run(index, key, src));
  }
}

#if defined(__linux__) && defined(__aarch64__)
// Two independently forked processes map the same file privately. The second
// must see the index published by the first, never its private instruction writes.
static void test_shared_index() {
  using Shared = ThreadReadIndex<idroid::shm::Lock>;
  idroid::shm::init();
  auto* index = new (idroid::shm::alloc(sizeof(Shared))) Shared();
  const int fd = static_cast<int>(syscall(SYS_memfd_create, "threadreadtest", 1));
  assert(fd >= 0);
  const Image src = image();
  const off_t base = sysconf(_SC_PAGESIZE);
  assert(base > 0 && pwrite(fd, src.data(), sizeof(src), base) == sizeof(src));
  assert(lseek(fd, 73, SEEK_SET) == 73);
  for (int attempt = 0; attempt < 2; ++attempt) {
    pid_t pid = fork();
    assert(pid >= 0);
    if (!pid) {
      idroid::shm::reset_after_fork();
      struct stat st;
      assert(!fstat(fd, &st));
      auto key = thread_read_key(st, base, sizeof(src));
      void* mapping = mmap(nullptr, sizeof(src), PROT_READ | PROT_WRITE, MAP_PRIVATE, fd, base);
      assert(mapping != MAP_FAILED && !std::memcmp(mapping, src.data(), sizeof(src)));
      bool hit = index->rewrite(key, static_cast<uint32_t*>(mapping), [&] {
        return !fstat(fd, &st) && key == thread_read_key(st, base, sizeof(src));
      }, [&](ThreadReadSites& sites) {
        assert(!attempt);
        std::array<uint32_t, 64> buf;
        auto block = [&](uint32_t* dst, size_t size, uint64_t offset) {
          return pread(fd, dst, size, key.offset + offset) == static_cast<ssize_t>(size);
        };
        return collect_thread_reads(buf, key.length, block, sites);
      });
      assert(hit == (attempt == 1));
      Image after;
      std::memcpy(after.data(), mapping, sizeof(after));
      verify(src, after, sizeof(src));
      assert(!munmap(mapping, sizeof(src)));
      _exit(0);
    }
    int status = 0;
    assert(waitpid(pid, &status, 0) == pid && WIFEXITED(status) && WEXITSTATUS(status) == 0);
  }
  Image disk;
  assert(lseek(fd, 0, SEEK_CUR) == 73);
  assert(pread(fd, disk.data(), sizeof(disk), base) == sizeof(disk) && disk == src);
  close(fd);
}
#endif

int main() {
  test_buffered_scan();
#if defined(__linux__) && defined(__aarch64__)
  test_shared_index();
#endif
  constexpr ThreadReadKey key{1, 2, sizeof(Image) * 2, 0, sizeof(Image), 3, 4, 5, 6};
  assert(bundle_image_path("/private/var/containers/Bundle/Application/UUID/One.app/Frameworks/A"));
  assert(!bundle_image_path("/tmp/private/var/containers/Bundle/Application/UUID/One.app/A"));
  assert(!bundle_image_path("/private/var/containers/Bundle/Application/UUID/One.app/A (deleted)"));
  assert(!bundle_image_path("/private/var/containers/Bundle/Application/UUID/One.app/../A"));
  assert(!bundle_image_path("/private/var/containers/Bundle/Application/UUID/Data/One.app/A"));
  assert(!bundle_image_path("/private/var/containers/Bundle/Application/UUID/One.app/"));
  const Image src = image();
  Index index;
  assert(!run(index, key, src));
  assert(run(index, key, src));
  for (unsigned i = 0; i < 9; ++i) {
    auto changed = key;
    switch (i) {
      case 0: ++changed.device; break;
      case 1: ++changed.inode; break;
      case 2: ++changed.size; break;
      case 3: changed.offset = sizeof(Image); break;
      case 4: changed.length -= 4; break;
      case 5: ++changed.modified_sec; break;
      case 6: ++changed.modified_nsec; break;
      case 7: ++changed.changed_sec; break;
      case 8: ++changed.changed_nsec; break;
    }
    // A new read at a previously untouched position makes false hits visible.
    Image newer = src;
    newer[1] = 0xD53BD060u;
    assert(!run(index, changed, newer));
    assert(run(index, changed, newer));
  }
  Image mismatch = src;
  mismatch[1] = 0xD53BD040u;
  mismatch.back() = kNop;
  assert(!run(index, key, mismatch));
  assert(!run(index, key, src, false));
  assert(!run(index, key, src));
  assert(!run(index, key, src, false));
  assert(!run(index, key, src));
  assert(run(index, key, src));

  for (unsigned n : {0u, ThreadReadSites::kMax, ThreadReadSites::kMax + 1}) {
    Index capacity;
    Image words;
    words.fill(kNop);
    std::fill_n(words.begin(), n, 0xD53BD060u);
    assert(!run(capacity, key, words));
    assert(run(capacity, key, words) == (n == ThreadReadSites::kMax));
  }
  for (unsigned bytes = 0; bytes <= sizeof(src); ++bytes) {
    Index tail;
    auto range = key;
    range.length = bytes;
    assert(!run(tail, range, src));
    assert(run(tail, range, src) == (bytes >= 4));
  }
  ThreadReadSites corrupt{};
  corrupt.count = 1;
  corrupt.items[0] = {static_cast<uint32_t>(src.size()), src[0]};
  assert(!corrupt.matches(src.data(), sizeof(src)));
  corrupt.items[0] = {1, kNop};
  assert(!corrupt.matches(src.data(), sizeof(src)));
  corrupt.count = 2;
  corrupt.items[0] = corrupt.items[1] = {0, src[0]};
  assert(!corrupt.matches(src.data(), sizeof(src)));

  for (unsigned i = 0; i < Index::kSlots; ++i) {
    auto other = key;
    other.inode += 100 + i;
    assert(!run(index, other, src));
  }
  assert(!run(index, key, src));
  // The workers share versions with each other, but each version must
  // describe exactly one immutable image, including before the first race.
  Index concurrent;
  std::vector<std::thread> threads;
  for (unsigned i = 0; i < 8; ++i) {
    threads.emplace_back([&, i] {
      for (unsigned j = 0; j < 500; ++j) {
        auto other = key;
        other.inode += (i + j) % (2 * Index::kSlots);
        Image words = src;
        words[1 + (other.inode % 32) * 3] = 0xD53BD041u;
        run(concurrent, other, words);
      }
    });
  }
  for (auto& t : threads) t.join();
  std::puts("threadreadtest: ok");
}
