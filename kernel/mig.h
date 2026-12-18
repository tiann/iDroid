// SPDX-License-Identifier: GPL-3.0-or-later

// Kernel-object MIG services: messages sent to the task, host and thread ports are
// requests to the kernel. P1 answers them synchronously inside mach_msg (the reply is
// written into the caller's receive buffer).
#pragma once
#include <cstdint>
#include <cstring>
#include <vector>

#include "trap.h"

namespace idroid::mig {

enum class Kobj : uint8_t { kNone, kTask, kHost, kHostPriv, kThread, kClock, kSemaphore, kIoMain, kMemEntry, kIoObject, kIoIterator, kIoConnect, kFileport, kIoSurface, kVoucher, kWorkInterval, kIoInterest, kEventlink, kTaskIdentityToken, kAuditSession, kTaskInfo, kProcessorSet, kTaskName, kCount };
inline constexpr int kKobjCount = static_cast<int>(Kobj::kCount);

// Identifies a port name as a kernel object of this process (0: not one).
Kobj kobject(uint32_t name);

struct Request {
  uint32_t bits, size, remote, local, voucher, id;
  const uint8_t* body;  // after the 24-byte header
  // Filled by parse(): inline data after the descriptors and the NDR record, and the
  // port names carried by port descriptors (in order).
  uint64_t kobj_data = 0;  // the destination kernel object's data (task index, ...)
  int32_t kobj_pid = -1;   // stable guest pid captured under IPC lock for kTask/kTaskName
  const uint8_t* data = nullptr;
  uint32_t data_size = 0;
  uint32_t nports = 0;
  uint32_t ports[8] = {};
};

// Locates the inline data and the port descriptors of a request.
bool parse(Request& rq);

// Inline small-buffer byte storage to avoid heap allocations on hot MIG/IOKit replies.
struct SmallBytes {
  static constexpr size_t kInline = 256;
  uint8_t small[kInline];
  size_t len = 0;
  std::vector<uint8_t> heap;

  const uint8_t* data() const { return heap.empty() ? small : heap.data(); }
  uint8_t* data() { return heap.empty() ? small : heap.data(); }
  size_t size() const { return heap.empty() ? len : heap.size(); }
  bool empty() const { return size() == 0; }
  const uint8_t* begin() const { return data(); }
  const uint8_t* end() const { return data() + size(); }
  uint8_t* begin() { return data(); }
  uint8_t* end() { return data() + size(); }
  uint8_t& operator[](size_t i) { return data()[i]; }
  const uint8_t& operator[](size_t i) const { return data()[i]; }
  void clear() { len = 0; heap.clear(); }
  void reserve(size_t n) {
    if (n <= kInline && heap.empty()) return;
    if (heap.empty()) {
      heap.reserve(n);
      heap.insert(heap.end(), small, small + len);
      len = 0;
    } else {
      heap.reserve(n);
    }
  }
  void push_back(uint8_t b) {
    if (heap.empty() && len < kInline) {
      small[len++] = b;
      return;
    }
    if (heap.empty()) {
      heap.reserve(kInline * 2);
      heap.insert(heap.end(), small, small + len);
      len = 0;
    }
    heap.push_back(b);
  }
  void append(const void* p, size_t n) {
    if (!n) return;
    auto* b = static_cast<const uint8_t*>(p);
    if (heap.empty() && len + n <= kInline) {
      memcpy(small + len, b, n);
      len += n;
      return;
    }
    if (heap.empty()) {
      const size_t need = len + n;
      if (heap.capacity() < need) heap.reserve(need > kInline * 2 ? need : kInline * 2);
      heap.insert(heap.end(), small, small + len);
      len = 0;
    }
    heap.insert(heap.end(), b, b + n);
  }
  void assign(const uint8_t* first, const uint8_t* last) {
    clear();
    append(first, static_cast<size_t>(last - first));
  }
  void resize(size_t n) {
    if (heap.empty()) {
      if (n <= kInline) {
        if (n > len) memset(small + len, 0, n - len);
        len = n;
        return;
      }
      heap.reserve(n);
      heap.insert(heap.end(), small, small + len);
      len = 0;
    }
    heap.resize(n);
  }
};

struct SmallPorts {
  static constexpr size_t kInline = 4;
  uint32_t small[kInline];
  size_t len = 0;
  std::vector<uint32_t> heap;

  const uint32_t* data() const { return heap.empty() ? small : heap.data(); }
  size_t size() const { return heap.empty() ? len : heap.size(); }
  bool empty() const { return size() == 0; }
  const uint32_t* begin() const { return data(); }
  const uint32_t* end() const { return data() + size(); }
  uint32_t& operator[](size_t i) { return heap.empty() ? small[i] : heap[i]; }
  const uint32_t& operator[](size_t i) const { return heap.empty() ? small[i] : heap[i]; }
  operator std::vector<uint32_t>() const { return std::vector<uint32_t>(begin(), end()); }
  void push_back(uint32_t v) {
    if (heap.empty() && len < kInline) {
      small[len++] = v;
      return;
    }
    if (heap.empty()) {
      heap.reserve(8);
      heap.insert(heap.end(), small, small + len);
      len = 0;
    }
    heap.push_back(v);
  }
};

// A reply other modules describe: simple (ret + payload) when ret != 0 or there are no
// descriptors; otherwise complex (port descriptors, then an OOL descriptor, then NDR +
// payload when the payload is not empty).
struct ReplySpec {
  int32_t ret = 0;
  SmallPorts ports;  // names in the caller's space
  uint32_t port_disposition = 17;  // MOVE_SEND
  uint64_t reply_notifier = 0;  // initial notifier right for the reply's first port descriptor
  const void* ool = nullptr;
  uint32_t ool_len = 0;
  bool has_ool = false;
  SmallBytes payload;
  void u32(uint32_t v) { append(&v, 4); }
  void u64(uint64_t v) { append(&v, 8); }
  void append(const void* p, size_t n) { payload.append(p, n); }
  void pad() { while (payload.size() & 3) payload.push_back(0); }
  // MIG c_string[*:N] / array[*:N] of char outputs.
  void cstr(const char* s, size_t n) { u32(0); u32(static_cast<uint32_t>(n)); append(s, n); pad(); }
  void inband(const void* p, uint32_t n) { u32(n); append(p, n); pad(); }
};

// Builds the reply for a kernel-object request into out (capacity cap). Returns
// the MACH_MSG return code for the receive side (0 on success) and the reply size.
uint64_t serve(trap::Ctx& c, Kobj kind, const Request& rq, uint8_t* out, uint32_t cap,
               uint32_t* out_size, uint64_t* reply_notifier);

// Remaining per-process Jetsam budget in bytes (shared by TASK_VM_INFO.limit_bytes_remaining
// and BSD syscall 534 memorystatus_available_memory / os_proc_available_memory).
uint64_t self_limit_bytes_remaining();

}  // namespace idroid::mig
