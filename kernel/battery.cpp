// SPDX-License-Identifier: GPL-3.0-or-later

#include "battery.h"

#include <pthread.h>

#include <atomic>
#include <chrono>
#include <cstring>
#include <mutex>
#include <new>
#include <vector>

#include "ipc.h"
#include "log.h"
#include "shm.h"
#include "signals.h"

namespace idroid::battery {
namespace {

// The reading, in the shared arena. `generation` counts readings: a process with clients
// waits on it.
struct Shared {
  shm::Lock lock;
  std::atomic<uint32_t> generation{0};
  Report report{};
};
Shared* g_shared = nullptr;

// IOKit's interest notification (IOKit/OSMessageNotification.h), as XNU's
// IOServiceMessageUserNotification sends it: the service as a port descriptor, an
// OSNotificationHeader64 (the content's size, its type, the client's references) and an
// IOServiceInterestContent64 (the message and its pointer-sized argument; an argument of
// that size adds nothing to the type's top bits).
constexpr uint32_t kOSNotificationMessageID = 53;
constexpr uint32_t kIOServiceMessageNotificationType = 160;
constexpr uint32_t kIOPMMessageBatteryStatusHasChanged = 0xe0024100;  // iokit_family_msg(sub_iokit_pmu, 0x100)

struct __attribute__((packed)) InterestMessage {
  uint32_t bits, size, remote, local, voucher, id;
  uint32_t descriptors;
  uint32_t service, pad1;
  uint16_t pad2;
  uint8_t disposition, type;  // the port descriptor
  uint32_t content_size, notification_type;
  uint64_t refs[8];
  uint32_t message;
  uint64_t argument;
};
static_assert(sizeof(InterestMessage) == 124);

// This process's clients: their ports are names in its space.
struct Client {
  uint32_t port, service;
  uint64_t refs[8];
};
std::mutex g_clients_lock;
std::vector<Client> g_clients;
std::atomic<bool> g_watching{false};

void notify() {
  std::lock_guard<std::mutex> hold(g_clients_lock);
  for (const Client& c : g_clients) {
    InterestMessage m{};
    m.bits = 0x80000000u | 20;  // complex; the remote port: MAKE_SEND (kernel_send's)
    m.size = sizeof m;
    m.remote = c.port;
    m.id = kOSNotificationMessageID;
    m.descriptors = 1;
    m.service = c.service;
    m.disposition = 19;  // MACH_MSG_TYPE_COPY_SEND
    m.type = 0;          // MACH_MSG_PORT_DESCRIPTOR
    m.content_size = sizeof m.message + sizeof m.argument;
    m.notification_type = kIOServiceMessageNotificationType;
    memcpy(m.refs, c.refs, sizeof m.refs);
    m.message = kIOPMMessageBatteryStatusHasChanged;
    if (uint64_t r = ipc::kernel_send(c.port, 20, reinterpret_cast<const uint8_t*>(&m), sizeof m))
      ILOG(kMissing, "battery: notification to port %#x failed: %#llx", c.port, (unsigned long long)r);
  }
}

// Tells this process's clients of every reading after the one they registered at.
void* watch_main(void*) {
  uint32_t seen = g_shared->generation.load(std::memory_order_acquire);
  while (true) {
    shm::wait(&g_shared->generation, seen, -1);
    const uint32_t now = g_shared->generation.load(std::memory_order_acquire);
    if (now == seen) continue;
    seen = now;
    notify();
  }
}

}  // namespace

void init() {
  g_shared = new (shm::alloc(sizeof(Shared))) Shared();
}

bool wait_for_report() {
  using Clock = std::chrono::steady_clock;
  const auto deadline = Clock::now() + std::chrono::seconds(2);
  while (g_shared->generation.load(std::memory_order_acquire) == 0) {
    const auto left = std::chrono::duration_cast<std::chrono::nanoseconds>(deadline - Clock::now()).count();
    if (left <= 0) return false;
    shm::wait(&g_shared->generation, 0, left);
  }
  return true;
}

void report(const Report& r) {
  bool first;
  {
    shm::Hold hold(g_shared->lock);
    first = g_shared->generation.load(std::memory_order_relaxed) == 0;
    g_shared->report = r;
    g_shared->generation.fetch_add(1, std::memory_order_release);
  }
  shm::futex_wake_all(&g_shared->generation);
  if (first)
    logf("ikernel: battery: %d%%, %s, status %d, %d mV, %d mA, %d mAh, %d cycles", r.percent,
         r.plugged ? "external power" : "on battery", r.status, r.voltage, r.current, r.charge, r.cycles);
}

bool current(Report* out) {
  shm::Hold hold(g_shared->lock);
  if (g_shared->generation.load(std::memory_order_relaxed) == 0) return false;
  *out = g_shared->report;
  return true;
}

void add_interest(uint32_t port, const uint64_t refs[8], uint32_t service) {
  {
    std::lock_guard<std::mutex> hold(g_clients_lock);
    Client c{port, service, {}};
    memcpy(c.refs, refs, sizeof c.refs);
    g_clients.push_back(c);
  }
  if (g_watching.exchange(true)) return;
  pthread_t t;
  pthread_attr_t attr;
  pthread_attr_init(&attr);
  pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
  if (int e = create_host_thread(&t, &attr, watch_main, nullptr)) logf("ikernel: no thread for the battery (errno %d)", e);
  pthread_attr_destroy(&attr);
}

}  // namespace idroid::battery
