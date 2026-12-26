// SPDX-License-Identifier: GPL-3.0-or-later

// Self-process swapped-page warming for foreground resume: reads /proc/self/smaps to locate
// private VMAs (anonymous heaps and private file-backed CoW segments) with pages pushed to swap
// (e.g. by Android/OEM memory reclaimers such as HyperOS mimd), then uses /proc/self/pagemap
// (bit 62, PM_SWAP) to populate only the exact swapped pages via madvise(MADV_POPULATE_READ),
// without faulting untouched holes in sparse arenas. MAP_SHARED mappings (such as sparse /memfd:*
// surface arenas) are explicitly excluded because Linux clears process PTEs when swapping shmem
// pages, leaving pagemap unable to distinguish swapped shmem pages from unallocated sparse holes.
// Falls back safely to high-density private anonymous VMAs if /proc/self/pagemap is unreadable.
#pragma once

#include <errno.h>
#include <fcntl.h>
#include <sched.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <string>
#include <utility>
#include <vector>

namespace idroid::swap_warm {

// Linux 5.14+ MADV_POPULATE_READ: prefault readable pages synchronously without writing.
// Returns EINVAL on older kernels, and ENOMEM/EACCES (never SIGSEGV) if a VMA changes
// concurrently in another thread.
constexpr int kMadvPopulateRead = 22;

constexpr uint64_t kPmPresent = 1ULL << 63;
constexpr uint64_t kPmSwap = 1ULL << 62;

struct Vma {
  uint64_t lo = 0;
  uint64_t hi = 0;
  uint64_t size_kb = 0;
  uint64_t rss_kb = 0;
  uint64_t swap_kb = 0;
  bool readable = false;
  bool shared = false;
  bool file_backed = false;
  bool device = false;
  bool special = false;
};

struct Config {
  uint64_t min_vma_swap_kb = 64;             // ignore tiny swap residues
  uint64_t max_warm_bytes = 256ULL << 20;    // cap total swap-in per resume pass
  uint64_t max_chunk_bytes = 1ULL << 20;     // 1 MiB chunks: matches Linux bdi->io_pages WILLNEED cap and checks cancel frequently
  uint64_t fallback_max_vma_kb = 32ULL * 1024;  // never blindly populate huge sparse VMAs
  unsigned fallback_min_density_pct = 80;    // require >= 80% committed when pagemap is unavailable
  size_t page_size = 4096;
};

struct Stats {
  uint64_t vmas_scanned = 0;
  uint64_t ranges_advised = 0;
  uint64_t bytes_advised = 0;
  bool used_pagemap = false;
  bool cancelled = false;
  bool unsupported = false;
};

// Parse /proc/self/smaps text into candidate private VMAs sorted by swap_kb descending.
// Excludes unreadable mappings, MAP_SHARED mappings (including sparse /memfd:* arenas whose
// swapped shmem pages clear process PTEs so pagemap cannot distinguish them from sparse holes),
// device mappings (/dev/...), and kernel special mappings ([vvar], [vdso], [vsyscall]), as well
// as VMAs below min_vma_swap_kb.
inline std::vector<Vma> parse_smaps(const char* text, uint64_t min_vma_swap_kb = 64) {
  std::vector<Vma> out;
  if (!text) return out;
  Vma cur{};
  bool have_cur = false;

  auto flush = [&]() {
    if (!have_cur) return;
    if (cur.readable && !cur.shared && !cur.device && !cur.special && cur.hi > cur.lo &&
        cur.swap_kb >= min_vma_swap_kb) {
      out.push_back(cur);
    }
    have_cur = false;
  };

  const char* p = text;
  while (*p) {
    const char* eol = strchr(p, '\n');
    const size_t len = eol ? static_cast<size_t>(eol - p) : strlen(p);
    // VMA header lines start with hex address followed by '-'.
    bool is_header = false;
    if (len > 10 && ((p[0] >= '0' && p[0] <= '9') || (p[0] >= 'a' && p[0] <= 'f'))) {
      const char* dash = static_cast<const char*>(memchr(p, '-', std::min<size_t>(len, 20)));
      if (dash && dash > p) is_header = true;
    }
    if (is_header) {
      flush();
      cur = {};
      char* end = nullptr;
      uint64_t lo = strtoull(p, &end, 16);
      if (end && *end == '-') {
        uint64_t hi = strtoull(end + 1, &end, 16);
        while (end && *end == ' ') ++end;
        if (end && static_cast<size_t>(end - p) + 4 <= len && hi > lo) {
          cur.lo = lo;
          cur.hi = hi;
          cur.readable = (end[0] == 'r');
          cur.shared = (end[3] == 's');
          // Skip perms, offset, dev, inode to locate optional pathname.
          const char* s = end + 4;
          const char* line_end = p + len;
          for (int field = 0; field < 3 && s < line_end; ++field) {
            while (s < line_end && (*s == ' ' || *s == '\t')) ++s;
            while (s < line_end && *s != ' ' && *s != '\t') ++s;
          }
          while (s < line_end && (*s == ' ' || *s == '\t')) ++s;
          const size_t path_len = s < line_end ? static_cast<size_t>(line_end - s) : 0;
          if (path_len > 0) {
            if (path_len >= 5 && memcmp(s, "/dev/", 5) == 0) {
              cur.device = true;
            } else if (path_len >= 7 && memcmp(s, "/memfd:", 7) == 0) {
              cur.file_backed = false;  // shmem-backed; sparse, needs pagemap to avoid zero-alloc
            } else if (s[0] == '/') {
              cur.file_backed = true;
            } else if ((path_len >= 6 && memcmp(s, "[vvar]", 6) == 0) ||
                       (path_len >= 6 && memcmp(s, "[vdso]", 6) == 0) ||
                       (path_len >= 10 && memcmp(s, "[vsyscall]", 10) == 0) ||
                       (path_len >= 10 && memcmp(s, "[uprobes]", 9) == 0)) {
              cur.special = true;
            }
          }
          have_cur = true;
        }
      }
    } else if (have_cur) {
      auto parse_kb = [&](const char* prefix, size_t plen, uint64_t* dst) {
        if (len > plen && memcmp(p, prefix, plen) == 0) {
          const char* q = p + plen;
          while (q < p + len && (*q == ' ' || *q == '\t')) ++q;
          *dst = strtoull(q, nullptr, 10);
        }
      };
      parse_kb("Size:", 5, &cur.size_kb);
      parse_kb("Rss:", 4, &cur.rss_kb);
      parse_kb("Swap:", 5, &cur.swap_kb);
    }
    if (!eol) break;
    p = eol + 1;
  }
  flush();

  std::sort(out.begin(), out.end(), [](const Vma& a, const Vma& b) {
    if (a.swap_kb != b.swap_kb) return a.swap_kb > b.swap_kb;
    return a.lo < b.lo;
  });
  return out;
}

// Coalesce contiguous swapped-out (PM_SWAP && !PM_PRESENT) pages from a chunk of pagemap entries
// starting at `chunk_va` into byte ranges [lo, hi), split so no single range exceeds max_chunk.
inline void collect_swap_runs(uint64_t chunk_va, const uint64_t* entries, size_t count,
                              size_t page_size, uint64_t max_chunk,
                              std::vector<std::pair<uint64_t, uint64_t>>* runs) {
  if (!entries || !count || !page_size || !runs) return;
  const uint64_t cap = max_chunk >= page_size ? max_chunk : page_size;
  uint64_t run_lo = 0;
  uint64_t run_hi = 0;
  for (size_t i = 0; i < count; ++i) {
    const uint64_t e = entries[i];
    const bool swapped = (e & kPmSwap) != 0 && (e & kPmPresent) == 0;
    const uint64_t va = chunk_va + static_cast<uint64_t>(i) * page_size;
    if (swapped) {
      if (run_hi == va && (run_hi - run_lo) + page_size <= cap) {
        run_hi = va + page_size;
      } else {
        if (run_hi > run_lo) runs->emplace_back(run_lo, run_hi);
        run_lo = va;
        run_hi = va + page_size;
      }
    } else if (run_hi > run_lo) {
      runs->emplace_back(run_lo, run_hi);
      run_lo = run_hi = 0;
    }
  }
  if (run_hi > run_lo) runs->emplace_back(run_lo, run_hi);
}

// Whether a VMA is safe to populate in the fallback path (when /proc/self/pagemap is unreadable):
// only dense private anonymous VMAs of bounded size, never sparse memfds or huge arenas.
inline bool fallback_eligible(const Vma& v, const Config& cfg) {
  if (!v.readable || v.device || v.special || v.shared || v.file_backed) return false;
  if (v.size_kb == 0 || v.size_kb > cfg.fallback_max_vma_kb) return false;
  if (v.swap_kb < cfg.min_vma_swap_kb) return false;
  const uint64_t used_kb = v.rss_kb + v.swap_kb;
  return used_kb * 100ULL >= v.size_kb * cfg.fallback_min_density_pct;
}

struct Seams {
  std::string (*read_smaps)() = nullptr;
  // Returns number of pagemap entries read starting at page index `va / page_size`,
  // or -1 if pagemap is unavailable (triggers safe fallback).
  ssize_t (*read_pagemap)(uint64_t va, uint64_t* out, size_t count, size_t page_size, void* ctx) = nullptr;
  int (*advise)(uint64_t lo, uint64_t len, int advice, void* ctx) = nullptr;
  void (*yield_fn)(void* ctx) = nullptr;
  void* ctx = nullptr;
};

inline std::string sys_read_smaps() {
  int fd = open("/proc/self/smaps", O_RDONLY | O_CLOEXEC);
  if (fd < 0) return {};
  std::string out;
  char buf[16384];
  for (;;) {
    ssize_t n = read(fd, buf, sizeof buf);
    if (n < 0) {
      if (errno == EINTR) continue;
      break;
    }
    if (n == 0) break;
    out.append(buf, static_cast<size_t>(n));
    if (out.size() > (16ULL << 20)) break;  // safety bound
  }
  close(fd);
  return out;
}

inline int sys_advise(uint64_t lo, uint64_t len, int advice, void*) {
  return madvise(reinterpret_cast<void*>(lo), static_cast<size_t>(len), advice);
}

inline void sys_yield(void*) { sched_yield(); }

struct SysPagemap {
  int fd = -1;
  ~SysPagemap() {
    if (fd >= 0) close(fd);
  }
};

inline ssize_t sys_read_pagemap(uint64_t va, uint64_t* out, size_t count, size_t page_size,
                                void* raw) {
  auto* pm = static_cast<SysPagemap*>(raw);
  if (!pm || pm->fd < 0 || !page_size) return -1;
  const uint64_t page_idx = va / page_size;
  if (page_idx > (static_cast<uint64_t>(INT64_MAX) / sizeof(uint64_t))) return -1;
  const off_t off = static_cast<off_t>(page_idx * sizeof(uint64_t));
  const size_t want = count * sizeof(uint64_t);
  size_t done = 0;
  auto* dst = reinterpret_cast<uint8_t*>(out);
  while (done < want) {
    ssize_t n = pread(pm->fd, dst + done, want - done, off + static_cast<off_t>(done));
    if (n < 0) {
      if (errno == EINTR) continue;
      return done > 0 ? static_cast<ssize_t>(done / sizeof(uint64_t)) : -1;
    }
    if (n == 0) break;
    done += static_cast<size_t>(n);
  }
  return static_cast<ssize_t>(done / sizeof(uint64_t));
}

// Run one bounded swap-warming pass using provided seams (or system defaults).
inline Stats warm_swapped_pages(const Config& cfg, const std::atomic<bool>* cancel,
                                const Seams& seams) {
  Stats stats{};
  const size_t page_size = cfg.page_size ? cfg.page_size : 4096;
  const uint64_t max_chunk = std::max<uint64_t>(cfg.max_chunk_bytes, page_size);

  if (cancel && cancel->load(std::memory_order_relaxed)) {
    stats.cancelled = true;
    return stats;
  }

  const std::string smaps = seams.read_smaps ? seams.read_smaps() : sys_read_smaps();
  if (smaps.empty()) return stats;
  const std::vector<Vma> vmas = parse_smaps(smaps.c_str(), cfg.min_vma_swap_kb);
  if (vmas.empty()) return stats;

  auto advise_fn = seams.advise ? seams.advise : sys_advise;
  auto yield_fn = seams.yield_fn ? seams.yield_fn : sys_yield;

  SysPagemap sys_pm;
  auto pm_fn = seams.read_pagemap;
  void* pm_ctx = seams.ctx;
  if (!pm_fn) {
    sys_pm.fd = open("/proc/self/pagemap", O_RDONLY | O_CLOEXEC);
    if (sys_pm.fd >= 0) {
      pm_fn = sys_read_pagemap;
      pm_ctx = &sys_pm;
    }
  }

  constexpr size_t kBatchPages = 512;  // 2 MiB per pagemap read at 4 KiB pages
  std::vector<uint64_t> entries(kBatchPages);
  std::vector<std::pair<uint64_t, uint64_t>> runs;
  bool pagemap_ok = (pm_fn != nullptr);

  auto apply_range = [&](uint64_t lo, uint64_t hi, int advice) -> bool {
    if (hi <= lo) return true;
    uint64_t len = hi - lo;
    if (stats.bytes_advised >= cfg.max_warm_bytes) return false;
    if (len > cfg.max_warm_bytes - stats.bytes_advised) {
      len = ((cfg.max_warm_bytes - stats.bytes_advised) / page_size) * page_size;
      if (!len) return false;
    }
    errno = 0;
    const int rc = advise_fn(lo, len, advice, seams.ctx);
    if (rc == 0) {
      stats.bytes_advised += len;
      ++stats.ranges_advised;
    } else if (advice == kMadvPopulateRead && errno == EINVAL) {
      stats.unsupported = true;
      return false;
    }
    if (yield_fn) yield_fn(seams.ctx);
    return stats.bytes_advised < cfg.max_warm_bytes;
  };

  for (const Vma& v : vmas) {
    if (cancel && cancel->load(std::memory_order_relaxed)) {
      stats.cancelled = true;
      break;
    }
    if (stats.bytes_advised >= cfg.max_warm_bytes || stats.unsupported) break;
    if (v.shared) continue;  // shared/shmem PTEs are cleared on swap; pagemap cannot locate them
    ++stats.vmas_scanned;

    // Both private anonymous mappings and MAP_PRIVATE file-backed mappings (shared cache, Mach-O,
    // .so) hold per-process swap PTEs for their swapped anonymous/CoW pages. Inspect pagemap so
    // only the actual swapped pages are populated via MADV_POPULATE_READ (Linux file readahead
    // via MADV_WILLNEED does not restore private CoW swapped pages and would spend the budget on
    // large clean file ranges).
    if (pagemap_ok) {
      bool vma_pagemap_failed = false;
      for (uint64_t at = v.lo; at < v.hi;) {
        if (cancel && cancel->load(std::memory_order_relaxed)) {
          stats.cancelled = true;
          break;
        }
        const uint64_t rem_pages = (v.hi - at) / page_size;
        const size_t want = static_cast<size_t>(std::min<uint64_t>(rem_pages, kBatchPages));
        if (!want) break;
        const ssize_t got = pm_fn(at, entries.data(), want, page_size, pm_ctx);
        if (got < 0) {
          pagemap_ok = false;
          vma_pagemap_failed = true;
          break;
        }
        stats.used_pagemap = true;
        if (got == 0) break;
        runs.clear();
        collect_swap_runs(at, entries.data(), static_cast<size_t>(got), page_size, max_chunk, &runs);
        for (const auto& [rlo, rhi] : runs) {
          if (cancel && cancel->load(std::memory_order_relaxed)) {
            stats.cancelled = true;
            break;
          }
          if (!apply_range(rlo, rhi, kMadvPopulateRead)) break;
        }
        if (stats.cancelled || stats.unsupported || stats.bytes_advised >= cfg.max_warm_bytes) break;
        at += static_cast<uint64_t>(got) * page_size;
      }
      if (!vma_pagemap_failed) continue;
    }

    // Fallback when /proc/self/pagemap is unavailable: only populate small, high-density private
    // anonymous VMAs so sparse regions (e.g. 1 GiB memfds) never get zero-filled.
    if (fallback_eligible(v, cfg)) {
      for (uint64_t at = v.lo; at < v.hi; at += max_chunk) {
        if (cancel && cancel->load(std::memory_order_relaxed)) {
          stats.cancelled = true;
          break;
        }
        const uint64_t end = std::min(v.hi, at + max_chunk);
        if (!apply_range(at, end, kMadvPopulateRead)) break;
      }
    }
  }

  return stats;
}

inline Stats warm_swapped_pages(const Config& cfg = {}, const std::atomic<bool>* cancel = nullptr) {
  Seams defaults{};
  Config c = cfg;
  const long ps = sysconf(_SC_PAGESIZE);
  if (ps > 0) c.page_size = static_cast<size_t>(ps);
  return warm_swapped_pages(c, cancel, defaults);
}

}  // namespace idroid::swap_warm
