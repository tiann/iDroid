// SPDX-License-Identifier: GPL-3.0-or-later

// Host test of the guest's MSG_OOB through kernel/bsd_net.cpp (built for Android, run on
// the device, or on arm64 Linux): Darwin's MSG_OOB is 0x1, as Linux's is, but the guest's
// send/receive flags are translated one by one and it was not among them, so a recv that
// asked for the urgent byte got ordinary stream data instead. Over a loopback TCP
// connection an urgent byte and a normal one are sent, and the guest's recv(MSG_OOB) must
// return the urgent one, as XNU's does.
//   scripts/test-host.sh
#include <arpa/inet.h>
#include <netinet/in.h>
#include <poll.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/uio.h>
#include <unistd.h>

#include <cerrno>
#include <cstdarg>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <initializer_list>

#include "../../kernel/darwin.h"
#include "../../kernel/gen/trap_names.inc"
#include "../../kernel/path.h"
#include "../../kernel/proc.h"
#include "../../kernel/trap.h"
#include "../../kernel/vm.h"
#include "../../kernel/wifi.h"

namespace idroid {
char g_exe_path[1024] = "/data/local/tmp/idroid/socktest";
uint32_t g_log_mask = 0;
void logf(const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  vfprintf(stderr, fmt, ap);
  va_end(ap);
  fputc(10, stderr);
}
[[noreturn]] void fatal(const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  vfprintf(stderr, fmt, ap);
  va_end(ap);
  abort();
}
namespace path {
const char* root() { return "/"; }
const char* shm_dir() { return "/unused"; }
size_t root_len() { return 1; }
int resolve(const char* guest, bool, char* host_out, char*, const char*) {
  snprintf(host_out, kMax, "%s", guest);
  return 0;
}
}  // namespace path
namespace memobj {
bool prepare_write(uint64_t, uint64_t) { return false; }
}  // namespace memobj
namespace kevent {
void socket_connecting(int) {}
void socket_listening(int) {}
void fd_replaced(int) {}
}  // namespace kevent
namespace proc {
static Cred g_cred{};
int32_t self_pid() { return 100; }
int32_t guest_pid_of(int32_t) { return -1; }
Cred& cred() { return g_cred; }
bool cred_of_pid(int32_t, Cred* out) { if (out) *out = g_cred; return true; }
}  // namespace proc
namespace wifi {
void current(Report* out) { if (out) *out = {}; }
void on_fd_closed(int) {}
int open_kev_socket() { return -1; }
}  // namespace wifi
// bsd_net.cpp asks torch whether a socket fd is a writable /dev/idroid-torch descriptor, to
// refuse SCM_RIGHTS of its opener-scoped write access (kernel/torch.cpp). This test is not of
// torch, and no /dev/idroid-torch is opened here, so neither answer ever matches.
namespace torch {
bool is_inherited_writable(int) { return false; }
bool is_writable_fd(int) { return false; }
}  // namespace torch
}  // namespace idroid

namespace idroid::trap {
bool net_call(int n, const uint64_t* a, Sys* out);
}

using namespace idroid;
using namespace idroid::gen;

// The guest's memory is the host's here, at an address in the guest range.
static uint8_t* gmem;
static uint64_t G(size_t off) { return reinterpret_cast<uint64_t>(gmem + off); }
template <typename T>
static T* P(size_t off) { return reinterpret_cast<T*>(gmem + off); }

constexpr size_t kLen = 256, kAddr = 512, kPeer = 1024, kData = 1536;
static int failures;

static void check(const char* what, bool ok) {
  printf("%s: %s\n", what, ok ? "ok" : "FAILED");
  if (!ok) ++failures;
}

static bool guest_map() {
#ifndef MAP_FIXED_NOREPLACE
#define MAP_FIXED_NOREPLACE 0x100000
#endif
  const uint64_t hints[] = {vm::kGuestLo, vm::kGuestLo + (1ull << 32), vm::kGuestLo + (1ull << 33)};
  for (uint64_t hint : hints) {
    void* p = mmap(reinterpret_cast<void*>(hint), 1 << 20, PROT_READ | PROT_WRITE,
                   MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE, -1, 0);
    if (p != MAP_FAILED) {
      gmem = static_cast<uint8_t*>(p);
      return true;
    }
  }
  perror("mmap guest memory");
  return false;
}

static trap::Sys call(int n, std::initializer_list<uint64_t> args) {
  uint64_t a[8] = {};
  size_t i = 0;
  for (uint64_t v : args) a[i++] = v;
  trap::Sys r;
  if (!trap::net_call(n, a, &r)) return trap::Sys::fail(-1);
  return r;
}

// Darwin's sockaddr_in: a length byte, a family byte, then the port and address, the
// same as the host's after those two.
static void darwin_in(size_t off, uint16_t port, uint32_t addr) {
  uint8_t* p = gmem + off;
  memset(p, 0, 16);
  p[0] = 16;
  p[1] = 2;
  memcpy(p + 2, &port, 2);
  memcpy(p + 4, &addr, 4);
}

int main() {
  setvbuf(stdout, nullptr, _IONBF, 0);
  if (!guest_map()) return 1;

  // A listener on the loopback and one connection to it.
  trap::Sys r = call(B_socket, {2, SOCK_STREAM, 0});
  int listener = static_cast<int>(r.v0);
  check("socket(AF_INET, SOCK_STREAM)", r.err == 0 && listener >= 0);
  darwin_in(kAddr, 0, htonl(INADDR_LOOPBACK));
  r = call(B_bind, {static_cast<uint64_t>(listener), G(kAddr), 16});
  check("bind(127.0.0.1:0)", r.err == 0);
  *P<uint32_t>(kLen) = 16;
  r = call(B_getsockname, {static_cast<uint64_t>(listener), G(kAddr), G(kLen)});
  uint16_t port = 0;
  memcpy(&port, gmem + kAddr + 2, sizeof port);
  check("getsockname", r.err == 0 && port != 0);
  r = call(B_listen, {static_cast<uint64_t>(listener), 8});
  check("listen", r.err == 0);

  int client = static_cast<int>(call(B_socket, {2, SOCK_STREAM, 0}).v0);
  darwin_in(kAddr, port, htonl(INADDR_LOOPBACK));
  r = call(B_connect, {static_cast<uint64_t>(client), G(kAddr), 16});
  check("connect to the listener", r.err == 0);
  *P<uint32_t>(kLen) = 16;
  r = call(B_accept, {static_cast<uint64_t>(listener), G(kPeer), G(kLen)});
  int server = static_cast<int>(r.v0);
  check("accept", r.err == 0 && server >= 0);

  // The urgent byte arrives first, then a normal one. A recv that asks for the urgent
  // byte must get it, not the normal byte that follows it in the stream.
  const char urgent = 'A', normal = 'B';
  check("send an urgent byte", send(client, &urgent, 1, MSG_OOB) == 1);
  check("send a normal byte", send(client, &normal, 1, 0) == 1);
  memset(gmem + kData, 0, 16);
  r = call(B_recvfrom, {static_cast<uint64_t>(server), G(kData), 4, 0x1 /* Darwin MSG_OOB */, 0, 0});
  check("recv(MSG_OOB) returns the urgent byte",
        r.err == 0 && r.v0 == 1 && *P<char>(kData) == urgent);

  close(server);
  close(client);
  close(listener);

  // TCP listeners remain confined to loopback regardless of executable path (no user-app bypass).
  auto probe_bind_dev = [&](const char* exe, char* out_dev, size_t cap) -> bool {
    snprintf(idroid::g_exe_path, sizeof idroid::g_exe_path, "%s", exe);
    int fd = static_cast<int>(call(B_socket, {2, SOCK_STREAM, 0}).v0);
    if (fd < 0) return false;
    darwin_in(kAddr, 0, htonl(INADDR_LOOPBACK));
    if (call(B_bind, {static_cast<uint64_t>(fd), G(kAddr), 16}).err != 0) {
      close(fd);
      return false;
    }
    *P<uint32_t>(kLen) = 16;
    if (call(B_getsockname, {static_cast<uint64_t>(fd), G(kAddr), G(kLen)}).err != 0) {
      close(fd);
      return false;
    }
    uint16_t p = 0;
    memcpy(&p, gmem + kAddr + 2, sizeof p);
    if (call(B_listen, {static_cast<uint64_t>(fd), 4}).err != 0) {
      close(fd);
      return false;
    }
    socklen_t dlen = static_cast<socklen_t>(cap);
    if (getsockopt(fd, SOL_SOCKET, SO_BINDTODEVICE, out_dev, &dlen) != 0) out_dev[0] = 0;
    int c = static_cast<int>(call(B_socket, {2, SOCK_STREAM, 0}).v0);
    darwin_in(kAddr, p, htonl(INADDR_LOOPBACK));
    bool ok = c >= 0 && call(B_connect, {static_cast<uint64_t>(c), G(kAddr), 16}).err == 0;
    *P<uint32_t>(kLen) = 16;
    trap::Sys ar = ok ? call(B_accept, {static_cast<uint64_t>(fd), G(kPeer), G(kLen)}) : trap::Sys::fail(-1);
    ok = ok && ar.err == 0;
    if (ar.err == 0) close(static_cast<int>(ar.v0));
    if (c >= 0) close(c);
    close(fd);
    return ok;
  };
  char sys_dev[16] = {}, cap_dev[16] = {}, lower_dev[16] = {};
  check("system listener bind/accept", probe_bind_dev("/usr/libexec/lockdownd", sys_dev, sizeof sys_dev));
  check("app listener (Containers) loopback isolation matches system",
        probe_bind_dev("/private/var/Containers/Bundle/Application/TEST/App.app/App", cap_dev, sizeof cap_dev) &&
            strcmp(sys_dev, cap_dev) == 0);
  check("app listener (lowercase) loopback isolation matches system",
        probe_bind_dev("/var/containers/Bundle/Application/TEST/App.app/App", lower_dev, sizeof lower_dev) &&
            strcmp(sys_dev, lower_dev) == 0);

  // connectx sends non-empty iov data and reports the exact byte count.
  {
    int udp_srv = socket(AF_INET, SOCK_DGRAM, 0);
    sockaddr_in saddr{};
    saddr.sin_family = AF_INET;
    saddr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    socklen_t slen = sizeof saddr;
    bool srv_ok = udp_srv >= 0 && bind(udp_srv, reinterpret_cast<sockaddr*>(&saddr), sizeof saddr) == 0 &&
                  getsockname(udp_srv, reinterpret_cast<sockaddr*>(&saddr), &slen) == 0;
    check("udp server for connectx", srv_ok);
    if (srv_ok) {
      int ucli = static_cast<int>(call(B_socket, {2, SOCK_DGRAM, 0}).v0);
      darwin_in(kAddr, saddr.sin_port, htonl(INADDR_LOOPBACK));
      struct Endpoints {
        uint32_t srcif;
        uint64_t src;
        uint32_t src_len;
        uint64_t dst;
        uint32_t dst_len;
      };
      *P<Endpoints>(kPeer) = {0, 0, 0, G(kAddr), 16};
      memcpy(gmem + kData, "hello", 5);
      *P<iovec>(kData + 64) = {gmem + kData, 5};
      *P<size_t>(kLen) = 0;
      trap::Sys cr = call(B_connectx, {static_cast<uint64_t>(ucli), G(kPeer), 0, 0,
                                       G(kData + 64), 1, G(kLen), 0});
      bool ok = cr.err == 0 && *P<size_t>(kLen) == 5;
      char rx[16] = {};
      ssize_t rn = -1;
      if (ok) {
        pollfd pfd{udp_srv, POLLIN, 0};
        if (poll(&pfd, 1, 1000) == 1) rn = recv(udp_srv, rx, sizeof rx, 0);
      }
      check("connectx delivers non-empty iov payload",
            ok && rn == 5 && memcmp(rx, "hello", 5) == 0);
      if (ucli >= 0) close(ucli);
    }
    if (udp_srv >= 0) close(udp_srv);
  }

  // Conflicting UDP port 5353 bind fails with EADDRINUSE instead of falling back to port 0.
  {
    int holder = socket(AF_INET, SOCK_DGRAM, 0);
    sockaddr_in haddr{};
    haddr.sin_family = AF_INET;
    haddr.sin_port = htons(5353);
    haddr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    errno = 0;
    bool exclusive = holder >= 0 && bind(holder, reinterpret_cast<sockaddr*>(&haddr), sizeof haddr) == 0;
    bool external = !exclusive && holder >= 0 && errno == EADDRINUSE;
    if (exclusive || external) {
      int guest_mdns = static_cast<int>(call(B_socket, {2, SOCK_DGRAM, 0}).v0);
      darwin_in(kAddr, htons(5353), htonl(INADDR_LOOPBACK));
      trap::Sys br = call(B_bind, {static_cast<uint64_t>(guest_mdns), G(kAddr), 16});
      if (exclusive) {
        check("conflicting port 5353 bind returns EADDRINUSE", br.err == darwin::err(EADDRINUSE));
      } else {
        bool shared_on_5353 = false;
        if (br.err == 0) {
          sockaddr_in bound{};
          socklen_t blen = sizeof bound;
          shared_on_5353 = getsockname(guest_mdns, reinterpret_cast<sockaddr*>(&bound), &blen) == 0 &&
                           bound.sin_port == htons(5353);
        }
        check("external port 5353 keeps port 5353 or returns EADDRINUSE",
              br.err == darwin::err(EADDRINUSE) || shared_on_5353);
      }
      if (guest_mdns >= 0) close(guest_mdns);
    }
    if (holder >= 0) close(holder);
  }

  if (failures) {
    fprintf(stderr, "socktest: %d failed\n", failures);
    return 1;
  }
  printf("socktest: all ok\n");
  return 0;
}
