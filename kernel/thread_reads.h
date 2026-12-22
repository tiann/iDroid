// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <algorithm>
#include <atomic>
#include <cstdint>
#include <mutex>
#include <span>
#include <string_view>
#if defined(__aarch64__)
#include <arm_neon.h>
#endif

namespace idroid::loader {

constexpr uint32_t kMrsTpidrMask = 0xFFFFFFE0u;
constexpr uint32_t kMrsTpidrEl0 = 0xD53BD040u;       // mrs xN, tpidr_el0
constexpr uint32_t kMovFromX18 = 0xAA1203E0u;        // mov xN, x18
constexpr uint32_t kMovFromXzr = 0xAA1F03E0u;        // mov xN, xzr

inline bool rewrite_thread_read(uint32_t& insn) {
  if ((insn & kMrsTpidrMask) == 0xD53BD060u) {
    insn = kMovFromX18 | (insn & 31);
  } else if ((insn & kMrsTpidrMask) == kMrsTpidrEl0) {
    insn = kMovFromXzr | (insn & 31);
  } else {
    return false;
  }
  return true;
}

// Word offsets are relative to the start of this mapping, never virtual addresses.
// A full scan still rewrites every word if a dense image exceeds the index capacity.
struct ThreadReadSites {
  static constexpr uint32_t kMax = 128;
  struct Item {
    uint32_t offset;
    uint32_t original;
  };
  uint32_t count;
  Item items[kMax];

  bool matches(const uint32_t* words, uint64_t length) const {
    if (!count || count > kMax) return false;
    for (uint32_t i = 0; i < count; ++i) {
      const auto& s = items[i];
      if (s.offset >= length / sizeof(uint32_t) || (i && s.offset <= items[i - 1].offset) ||
          (s.original & 0xFFFFFFC0u) != kMrsTpidrEl0 || words[s.offset] != s.original)
        return false;
    }
    return true;
  }

  void apply(uint32_t* words) const {
    for (uint32_t i = 0; i < count; ++i) {
      auto* word = words + items[i].offset;
      if (rewrite_thread_read(*word))
        __builtin___clear_cache(reinterpret_cast<char*>(word), reinterpret_cast<char*>(word + 1));
    }
  }
};

template <class Found>
inline void find_thread_reads(const uint32_t* w, uint64_t n, Found found) {
  // Both opcodes share the top 26 bits: (w & 0xFFFFFFC0) == 0xD53BD040.
  uint64_t i = 0;
  auto visit = [&](uint64_t j) {
    const uint32_t word = w[j];
    if ((word & 0xFFFFFFC0u) == kMrsTpidrEl0) found(j, word);
  };
#if defined(__aarch64__)
  const uint32x4_t mask = vdupq_n_u32(0xFFFFFFC0u);
  const uint32x4_t target = vdupq_n_u32(0xD53BD040u);
  for (; i + 16 <= n; i += 16) {
    const uint32x4_t m0 = vceqq_u32(vandq_u32(vld1q_u32(w + i + 0), mask), target);
    const uint32x4_t m1 = vceqq_u32(vandq_u32(vld1q_u32(w + i + 4), mask), target);
    const uint32x4_t m2 = vceqq_u32(vandq_u32(vld1q_u32(w + i + 8), mask), target);
    const uint32x4_t m3 = vceqq_u32(vandq_u32(vld1q_u32(w + i + 12), mask), target);
    const uint32x4_t any = vorrq_u32(vorrq_u32(m0, m1), vorrq_u32(m2, m3));
    if (vmaxvq_u32(any) != 0) {
      for (uint64_t j = i; j < i + 16; ++j) visit(j);
    }
  }
#endif
  for (; i < n; ++i) visit(i);
}

inline uint64_t scan_thread_reads(uint64_t addr, uint64_t len, ThreadReadSites* sites = nullptr) {
  // mrs xN, tpidrro_el0 -> mov xN, x18 (guest thread pointer lives in x18);
  // mrs xN, tpidr_el0   -> mov xN, xzr (guest CPU 0; TPIDR_EL0 holds ThreadHost*).
  auto* w = reinterpret_cast<uint32_t*>(addr);
  const uint64_t n = len / 4;
  uint64_t hits = 0;
  find_thread_reads(w, n, [&](uint64_t j, uint32_t original) {
    if (sites && hits < ThreadReadSites::kMax) sites->items[hits] = {static_cast<uint32_t>(j), original};
    rewrite_thread_read(original);
    w[j] = original;
    ++hits;
  });
  if (hits) {
    __builtin___clear_cache(reinterpret_cast<char*>(addr), reinterpret_cast<char*>(addr + len));
  }
  if (sites)
    sites->count = hits <= ThreadReadSites::kMax && n <= UINT32_MAX ? static_cast<uint32_t>(hits) : 0;
  return hits;
}

// A sequential read avoids faulting every page of a large image into the
// executable mapping. Leave it untouched until the entire list is validated.
template <class Read>
bool collect_thread_reads(std::span<uint32_t> buffer, uint64_t length, Read read, ThreadReadSites& sites) {
  const uint64_t n = length / sizeof(uint32_t);
  if (buffer.empty() || n > UINT32_MAX) return false;
  uint32_t count = 0;
  for (uint64_t i = 0; i < n;) {
    const auto words = std::min<uint64_t>(buffer.size(), n - i);
    if (!read(buffer.data(), words * sizeof(uint32_t), i * sizeof(uint32_t))) return false;
    find_thread_reads(buffer.data(), words, [&](uint64_t j, uint32_t original) {
      if (count < ThreadReadSites::kMax) sites.items[count] = {static_cast<uint32_t>(i + j), original};
      ++count;
    });
    if (count > ThreadReadSites::kMax) return false;
    i += words;
  }
  sites.count = count;
  return true;
}

// The only candidates are large read-only code mappings from installed apps.
// Do not trust a bundle-shaped suffix in a writable data container.
inline bool bundle_image_path(std::string_view path) {
  constexpr std::string_view prefix = "/private/var/containers/Bundle/Application/";
  if (!path.starts_with(prefix) || path.ends_with(" (deleted)") || path.find("/../") != path.npos) return false;
  path.remove_prefix(prefix.size());
  const auto dir = path.find('/');
  if (!dir || dir == path.npos) return false;
  path.remove_prefix(dir + 1);
  const auto app = path.find('/');
  return app != path.npos && app > 4 && path.substr(0, app).ends_with(".app") && app + 1 < path.size();
}

struct ThreadReadKey {
  uint64_t device, inode, size, offset, length;
  int64_t modified_sec, modified_nsec, changed_sec, changed_nsec;
  bool operator==(const ThreadReadKey&) const = default;
};

// Use the host inode's original timestamps, before applying the guest's
// owner and mode. A guest app (mobile, uid 501) must not own writable code.
template <class Stat>
inline ThreadReadKey thread_read_key(const Stat& st, uint64_t offset, uint64_t length) {
  return {st.st_dev, st.st_ino, static_cast<uint64_t>(st.st_size), offset, length,
          st.st_mtim.tv_sec, st.st_mtim.tv_nsec, st.st_ctim.tv_sec, st.st_ctim.tv_nsec};
}

// One bounded table for an entire guest boot. A lookup copies the sites out:
// no page faults on the image, filesystem calls or instruction rewrites under
// the process-shared lock. Replacement is FIFO, including after a guest exits.
template <class Lock>
class ThreadReadIndex {
 public:
  static constexpr uint64_t kMinBytes = 32ull << 20;
  static constexpr unsigned kSlots = 16;

  // Returns true only on reuse. Check every site before writing any of them
  // so a mismatching last word leaves the full scanner its original input.
  template <class Confirm, class Collect>
  bool rewrite(const ThreadReadKey& key, uint32_t* words, Confirm confirm, Collect collect) {
    ThreadReadSites sites{};
    const bool reused = lookup(key, sites);
    if (reused || collect(sites)) {
      // An empty scan needs no writes and is never cached.
      if (((!reused && !sites.count) || sites.matches(words, key.length)) && confirm()) {
        sites.apply(words);
        if (!reused && sites.count) publish(key, sites);
        return reused;
      }
      // An unexpected mismatch invalidates this version even if fstat was
      // unchanged. Never publish a rescan of this potentially unstable map.
      invalidate(key);
      scan_thread_reads(reinterpret_cast<uint64_t>(words), key.length);
      return false;
    }
    // Short reads, unavailable scratch space and dense images take the
    // original in-place path, which has no limit on the number of writes.
    scan_thread_reads(reinterpret_cast<uint64_t>(words), key.length, &sites);
    if (sites.count && confirm()) publish(key, sites);
    return false;
  }

 private:
  struct Slot {
    std::atomic<bool> valid{false};
    ThreadReadKey key;
    ThreadReadSites sites;
  };

  bool lookup(const ThreadReadKey& key, ThreadReadSites& sites) {
    std::lock_guard hold(lock_);
    for (auto& slot : slots_) {
      if (slot.valid.load(std::memory_order_acquire) && slot.key == key) {
        sites = slot.sites;
        return true;
      }
    }
    return false;
  }

  void invalidate(const ThreadReadKey& key) {
    std::lock_guard hold(lock_);
    for (auto& slot : slots_)
      if (slot.valid.load(std::memory_order_acquire) && slot.key == key)
        slot.valid.store(false, std::memory_order_release);
  }

  void publish(const ThreadReadKey& key, const ThreadReadSites& sites) {
    std::lock_guard hold(lock_);
    for (auto& slot : slots_)
      if (slot.valid.load(std::memory_order_acquire) && slot.key == key) return;
    auto& slot = slots_[next_++ % kSlots];
    // shm::Lock can be recovered after its owner dies mid-copy.
    slot.valid.store(false, std::memory_order_relaxed);
    std::atomic_thread_fence(std::memory_order_release);
    slot.key = key;
    slot.sites = sites;
    slot.valid.store(true, std::memory_order_release);
  }

  Lock lock_;
  unsigned next_ = 0;
  Slot slots_[kSlots]{};
};

}  // namespace idroid::loader
