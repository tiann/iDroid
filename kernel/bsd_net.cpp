// SPDX-License-Identifier: GPL-3.0-or-later

// Darwin Internet sockets and Network.framework's network path queries.
#include <arpa/inet.h>
#include <ctype.h>
#include <fcntl.h>
#include <net/if.h>
#include <netinet/tcp.h>
#include <sys/eventfd.h>
#include <sys/ioctl.h>
#include <sys/random.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cstdio>
#include <cstring>
#include <string>
#include <string_view>
#include <vector>

#include "darwin.h"
#include "gen/trap_names.inc"
#include "kevent.h"
#include "log.h"
#include "memobj.h"
#include "path.h"
#include "proc.h"
#include "trap.h"
#include "vm.h"
#include "wifi.h"

namespace idroid { extern char g_exe_path[1024]; }

namespace idroid::trap {
namespace {
using namespace idroid::gen;
namespace d = idroid::darwin;

template <typename T>
T* gp(uint64_t addr) { return reinterpret_cast<T*>(addr); }
Sys host(long r) { return r < 0 ? Sys::fail(d::err(errno)) : Sys::ok(static_cast<uint64_t>(r)); }

constexpr uint32_t kInterfaceIndex = 4;
constexpr int kIpOutIf = 0x25e0;

// Tracks inert PF_SYSTEM control socketpairs so blocking sends cannot hang if their
// unread peer buffer fills.
constexpr int kInertBits = 1024;
std::atomic<uint64_t> g_inert_ctl[kInertBits / 64];

void set_inert_ctl(int fd, bool v) {
  if (fd < 0 || fd >= kInertBits) return;
  uint64_t bit = 1ull << (fd & 63);
  if (v) g_inert_ctl[fd >> 6].fetch_or(bit, std::memory_order_relaxed);
  else g_inert_ctl[fd >> 6].fetch_and(~bit, std::memory_order_relaxed);
}

bool is_inert_ctl(int fd) {
  return fd >= 0 && fd < kInertBits &&
         (g_inert_ctl[fd >> 6].load(std::memory_order_relaxed) & (1ull << (fd & 63))) != 0;
}

enum IpRxBit : uint8_t { kRxPktInfo = 1, kRxRecvIf = 2, kRxRecvDstAddr = 4 };
std::atomic<uint8_t> g_ip_rx[kInertBits];

void clear_ip_rx(int fd) {
  if (fd >= 0 && fd < kInertBits) g_ip_rx[fd].store(0, std::memory_order_relaxed);
}

void set_ip_rx(int fd, uint8_t bit, bool on) {
  if (fd < 0 || fd >= kInertBits) return;
  if (on) g_ip_rx[fd].fetch_or(bit, std::memory_order_relaxed);
  else g_ip_rx[fd].fetch_and(static_cast<uint8_t>(~bit), std::memory_order_relaxed);
}

uint8_t get_ip_rx(int fd) {
  return (fd >= 0 && fd < kInertBits) ? g_ip_rx[fd].load(std::memory_order_relaxed) : 0;
}

// Local datagram sockets. Darwin puts a datagram straight into its receiver's buffer: where
// that is full, the send fails at once with ENOBUFS, blocking socket or not (the datagram is
// dropped); Linux's blocks. launchd logs into the syslog socket it holds for logd before
// logd runs: on Linux it would wait there for ever. Asked of the socket itself, as a
// descriptor can be duplicated, passed or replaced in ways a table here would miss.
bool local_dgram(int fd) {
  int v = 0;
  socklen_t n = sizeof v;
  if (getsockopt(fd, SOL_SOCKET, SO_DOMAIN, &v, &n) != 0 || v != AF_UNIX) return false;
  n = sizeof v;
  return getsockopt(fd, SOL_SOCKET, SO_TYPE, &v, &n) == 0 && v == SOCK_DGRAM;
}

// A send's result: a full local datagram receiver is ENOBUFS (local_dgram()).
Sys sent(bool dgram, long r) {
  if (r < 0 && errno == EAGAIN && dgram) return Sys::fail(d::err(ENOBUFS));
  return host(r);
}

bool fill_random(uint8_t* dst, size_t n) {
  uint8_t tmp[16];
  if (n > sizeof tmp) return false;
  size_t got = 0;
  while (got < n) {
    ssize_t r = getrandom(tmp + got, n - got, 0);
    if (r < 0) {
      if (errno == EINTR) continue;
      return false;
    }
    got += static_cast<size_t>(r);
  }
  memcpy(dst, tmp, n);
  return true;
}

// Darwin's sockaddr_un: length and family bytes, then a path of up to 104 bytes.
constexpr uint32_t kDarwinUnixPath = 104;
constexpr uint32_t kDarwinUnixSize = 2 + kDarwinUnixPath;
// The largest address a guest buffer receives (sockaddr_un; sockaddr_in6 is 28 bytes).
constexpr uint32_t kAddressMax = kDarwinUnixSize;

// IPv4 and IPv6 have the same layout after Darwin's length and family bytes. A local
// (AF_UNIX) address names a guest path, which is the host path under the root.
struct Address {
  sockaddr_storage storage{};
  socklen_t len = sizeof storage;
  int dir = -1;  // a local address's directory, where its host path is too long (read_local)

  Address() = default;
  Address(const Address&) = delete;
  Address& operator=(const Address&) = delete;
  ~Address() {
    if (dir >= 0) close(dir);
  }

  sockaddr* ptr() { return reinterpret_cast<sockaddr*>(&storage); }

  // for_bind: the address a socket is bound to (a last symbolic link is not followed).
  int read(uint64_t addr, uint32_t size, bool for_bind = false) {
    if (size < 2) return d::EINVAL_;
    if (!vm::range_in_guest(addr, size)) return d::EFAULT_;
    auto* src = gp<uint8_t>(addr);
    if (src[1] == 1) return read_local(reinterpret_cast<const char*>(src + 2), size - 2, for_bind);
    int family = src[1] == 2 ? AF_INET : src[1] == 30 ? AF_INET6 : AF_UNSPEC;
    if (!family) return d::EAFNOSUPPORT_;
    len = family == AF_INET ? sizeof(sockaddr_in) : sizeof(sockaddr_in6);
    if (size < len) return d::EINVAL_;
    memcpy(&storage, src, len);
    storage.ss_family = family;
    return 0;
  }

  // The guest path, resolved inside the root (symbolic links included; unlike other paths,
  // never to one of the host's device nodes): connect and send follow a last link to the
  // socket, bind does not, as Darwin's. Where the host path does not fit Linux's sun_path
  // (108 bytes, of which the root takes its share), the address names the socket through
  // its directory, held open while the address lives: /proc/self/fd/N/name.
  int read_local(const char* guest, uint32_t room, bool for_bind) {
    auto& un = reinterpret_cast<sockaddr_un&>(storage);
    un.sun_family = AF_UNIX;
    room = std::min(room, kDarwinUnixPath);
    size_t n = strnlen(guest, room);
    if (n == 0) {  // unnamed
      len = offsetof(sockaddr_un, sun_path);
      return 0;
    }
    char name[kDarwinUnixPath + 1];
    memcpy(name, guest, n);
    name[n] = 0;
    char ignored[path::kMax], resolved[path::kMax];
    if (int e = path::resolve(name, !for_bind, ignored, resolved)) return e;
    std::string host(path::root(), path::root_len());
    host += resolved;
    if (host.size() < sizeof un.sun_path) {
      memcpy(un.sun_path, host.c_str(), host.size() + 1);
      len = static_cast<socklen_t>(offsetof(sockaddr_un, sun_path) + host.size() + 1);
      return 0;
    }
    size_t slash = host.rfind('/');
    std::string parent = host.substr(0, slash ? slash : 1);
    dir = open(parent.c_str(), O_PATH | O_DIRECTORY | O_CLOEXEC);
    if (dir < 0) return d::err(errno);
    int m = snprintf(un.sun_path, sizeof un.sun_path, "/proc/self/fd/%d/%s", dir,
                     host.c_str() + slash + 1);
    if (m < 0 || static_cast<size_t>(m) >= sizeof un.sun_path) return d::ENAMETOOLONG_;
    len = static_cast<socklen_t>(offsetof(sockaddr_un, sun_path) + m + 1);
    return 0;
  }

  void write(void* dst, uint32_t* size) {
    if (storage.ss_family == AF_UNIX) return write_local(dst, size);
    if (storage.ss_family != AF_INET && storage.ss_family != AF_INET6) {
      *size = 0;
      return;
    }
    uint8_t family = storage.ss_family == AF_INET ? 2 : 30;
    auto* bytes = reinterpret_cast<uint8_t*>(&storage);
    bytes[0] = len;
    bytes[1] = family;
    memcpy(dst, bytes, std::min(*size, len));
    *size = len;
  }

  // The guest's name for a host path under the root; outside it, unnamed, or named through
  // its directory (read_local), no path.
  void write_local(void* dst, uint32_t* size) {
    const auto& un = reinterpret_cast<const sockaddr_un&>(storage);
    uint8_t out[kDarwinUnixSize] = {};
    uint32_t n = 2;
    size_t have = len > offsetof(sockaddr_un, sun_path) ? len - offsetof(sockaddr_un, sun_path) : 0;
    std::string_view host(un.sun_path, strnlen(un.sun_path, have));
    std::string_view root(path::root(), path::root_len());
    if (!host.empty() && host.starts_with(root) &&
        (host.size() == root.size() || host[root.size()] == '/')) {
      std::string_view guest = host.substr(root.size());
      if (guest.empty()) guest = "/";
      if (guest.size() < kDarwinUnixPath) {
        memcpy(out + 2, guest.data(), guest.size());
        n = static_cast<uint32_t>(2 + guest.size() + 1);
      }
    }
    out[0] = static_cast<uint8_t>(n);
    out[1] = 1;
    memcpy(dst, out, std::min(*size, n));
    *size = n;
  }
};

int message_flags(uint32_t flags) {
  return ((flags & 2) ? MSG_PEEK : 0) | ((flags & 0x40) ? MSG_WAITALL : 0) |
         ((flags & 0x80) ? MSG_DONTWAIT : 0);
}

// Control messages: Darwin's header is 32-bit length, level, type (data at 12, each
// message 4-byte aligned); Linux's has a size_t length (data at 16, 8-byte aligned). Of
// them only descriptors (SOL_SOCKET 0xffff, SCM_RIGHTS 1) pass, as host descriptors are
// the guest's.
constexpr int kDarwinSolSocket = 0xffff;
constexpr uint32_t kDarwinCmsgHeader = 12;
constexpr uint32_t kMaxPassedFds = 253;  // Linux's SCM_MAX_FD
constexpr uint32_t darwin_cmsg_align(uint32_t n) { return (n + 3) & ~3u; }

// The guest's control messages as Linux's, into `out`. Returns 0 or a Darwin errno.
int control_to_host(uint64_t addr, uint32_t len, std::vector<uint8_t>& out) {
  if (!vm::range_in_guest(addr, len)) return d::EFAULT_;
  const uint8_t* p = gp<uint8_t>(addr);
  struct Item {
    int level;
    int type;
    std::vector<uint8_t> data;
  };
  std::vector<Item> items;
  std::vector<int> fds;
  fds.reserve(kMaxPassedFds);

  auto push_item = [&](int level, int type, const void* src, size_t n) {
    Item it{level, type, std::vector<uint8_t>(n)};
    if (n && src) memcpy(it.data.data(), src, n);
    items.push_back(std::move(it));
  };

  for (uint32_t at = 0; at + kDarwinCmsgHeader <= len;) {
    uint32_t clen;
    int32_t level, type;
    memcpy(&clen, p + at, 4);
    memcpy(&level, p + at + 4, 4);
    memcpy(&type, p + at + 8, 4);
    if (clen < kDarwinCmsgHeader || clen > len - at) return d::EINVAL_;
    const uint8_t* payload = p + at + kDarwinCmsgHeader;
    const uint32_t dlen = clen - kDarwinCmsgHeader;

    if (level == kDarwinSolSocket && type == SCM_RIGHTS) {
      uint32_t count = dlen / 4;
      if (count > kMaxPassedFds - fds.size()) return d::EINVAL_;
      for (uint32_t i = 0; i < count; ++i) {
        int fd;
        memcpy(&fd, payload + 4 * i, 4);
        fds.push_back(fd);
      }
    } else if (level == IPPROTO_IP && type == 26 /* IP_PKTINFO */ && dlen >= sizeof(in_pktinfo)) {
      in_pktinfo pi{};
      memcpy(&pi, payload, sizeof pi);
      pi.ipi_ifindex = 0;  // Darwin uses interface 1 (lo0) or 4 (en0); let Linux route cleanly
      push_item(IPPROTO_IP, IP_PKTINFO, &pi, sizeof pi);
    } else if (level == IPPROTO_IP && type == 4 /* IP_TTL */ && dlen >= sizeof(int)) {
      push_item(IPPROTO_IP, IP_TTL, payload, sizeof(int));
    } else if (level == IPPROTO_IPV6 && type == 46 /* IPV6_PKTINFO */ && dlen >= sizeof(in6_pktinfo)) {
      in6_pktinfo pi6{};
      memcpy(&pi6, payload, sizeof pi6);
      pi6.ipi6_ifindex = 0;
      push_item(IPPROTO_IPV6, IPV6_PKTINFO, &pi6, sizeof pi6);
    } else if (level == IPPROTO_IPV6 && type == 47 /* IPV6_HOPLIMIT */ && dlen >= sizeof(int)) {
      push_item(IPPROTO_IPV6, IPV6_HOPLIMIT, payload, sizeof(int));
    } else {
      ILOG(kMissing, "sendmsg control level=%#x type=%d len=%u", level, type, dlen);
    }
    at += darwin_cmsg_align(clen);
  }
  if (!fds.empty()) {
    push_item(SOL_SOCKET, SCM_RIGHTS, fds.data(), fds.size() * sizeof(int));
  }
  if (items.empty()) return 0;

  size_t total = 0;
  for (const auto& it : items) total += CMSG_SPACE(it.data.size());
  out.assign(total, 0);
  msghdr tmp{};
  tmp.msg_control = out.data();
  tmp.msg_controllen = total;
  cmsghdr* c = CMSG_FIRSTHDR(&tmp);
  for (const auto& it : items) {
    if (!c) break;
    c->cmsg_level = it.level;
    c->cmsg_type = it.type;
    c->cmsg_len = CMSG_LEN(it.data.size());
    if (!it.data.empty()) memcpy(CMSG_DATA(c), it.data.data(), it.data.size());
    c = CMSG_NXTHDR(&tmp, c);
  }
  return 0;
}

// Linux's received control messages into the guest's buffer as Darwin's; descriptors
// that do not fit are closed and the message marked truncated. Returns the bytes written.
uint32_t control_to_guest(int fd, msghdr& msg, uint8_t* dst, uint32_t room, bool* truncated) {
  uint32_t at = 0;
  auto emit = [&](int32_t level, int32_t type, const void* src, uint32_t dlen) {
    uint32_t clen = kDarwinCmsgHeader + dlen;
    if (at + clen > room) {
      *truncated = true;
      return;
    }
    memcpy(dst + at, &clen, 4);
    memcpy(dst + at + 4, &level, 4);
    memcpy(dst + at + 8, &type, 4);
    if (dlen && src) memcpy(dst + at + kDarwinCmsgHeader, src, dlen);
    uint32_t aligned = darwin_cmsg_align(clen);
    if (aligned > clen && at + clen < room) {
      uint32_t pad = std::min(at + aligned, room) - (at + clen);
      memset(dst + at + clen, 0, pad);
    }
    at = std::min(room, aligned + at);
  };

  for (cmsghdr* c = CMSG_FIRSTHDR(&msg); c; c = CMSG_NXTHDR(&msg, c)) {
    if (c->cmsg_level == SOL_SOCKET && c->cmsg_type == SCM_RIGHTS) {
      size_t n = (c->cmsg_len - CMSG_LEN(0)) / sizeof(int);
      const int* fds = reinterpret_cast<const int*>(CMSG_DATA(c));
      size_t fit = room >= at + kDarwinCmsgHeader ? (room - at - kDarwinCmsgHeader) / 4 : 0;
      fit = std::min(fit, n);
      for (size_t i = fit; i < n; ++i) close(fds[i]);
      if (fit < n) *truncated = true;
      for (size_t i = 0; i < fit; ++i) {
        set_inert_ctl(fds[i], false);
        clear_ip_rx(fds[i]);
      }
      if (fit) emit(kDarwinSolSocket, SCM_RIGHTS, fds, static_cast<uint32_t>(fit * 4));
      continue;
    }
    if (c->cmsg_level == IPPROTO_IP && c->cmsg_type == IP_PKTINFO &&
        c->cmsg_len >= CMSG_LEN(sizeof(in_pktinfo))) {
      in_pktinfo pi{};
      memcpy(&pi, CMSG_DATA(c), sizeof pi);
      bool is_lo = ((ntohl(pi.ipi_addr.s_addr) >> 24) == 127) ||
                   ((ntohl(pi.ipi_spec_dst.s_addr) >> 24) == 127);
      uint32_t guest_if = is_lo ? 1u : kInterfaceIndex;
      pi.ipi_ifindex = static_cast<int>(guest_if);
      uint8_t flags = get_ip_rx(fd);
      if (flags & kRxPktInfo) emit(IPPROTO_IP, 26 /* IP_PKTINFO */, &pi, sizeof pi);
      if (flags & kRxRecvDstAddr) emit(IPPROTO_IP, 7 /* IP_RECVDSTADDR */, &pi.ipi_addr, 4);
      if (flags & kRxRecvIf) {
        uint8_t sdl[20] = {};
        sdl[0] = sizeof sdl;
        sdl[1] = 18;  // AF_LINK
        uint16_t idx16 = static_cast<uint16_t>(guest_if);
        memcpy(sdl + 2, &idx16, 2);
        sdl[4] = is_lo ? 0x18 : 0x06;  // IFT_LOOP / IFT_ETHER
        sdl[5] = 3;
        memcpy(sdl + 8, is_lo ? "lo0" : "en0", 3);
        emit(IPPROTO_IP, 20 /* IP_RECVIF */, sdl, sizeof sdl);
      }
      continue;
    }
    if (c->cmsg_level == IPPROTO_IP && c->cmsg_type == IP_TTL &&
        c->cmsg_len >= CMSG_LEN(sizeof(int))) {
      int ttl = 0;
      memcpy(&ttl, CMSG_DATA(c), sizeof ttl);
      uint8_t ttl8 = static_cast<uint8_t>(std::clamp(ttl, 0, 255));
      emit(IPPROTO_IP, 24 /* IP_RECVTTL */, &ttl8, 1);
      continue;
    }
    if (c->cmsg_level == IPPROTO_IPV6 && c->cmsg_type == IPV6_PKTINFO &&
        c->cmsg_len >= CMSG_LEN(sizeof(in6_pktinfo))) {
      in6_pktinfo pi6{};
      memcpy(&pi6, CMSG_DATA(c), sizeof pi6);
      pi6.ipi6_ifindex = IN6_IS_ADDR_LOOPBACK(&pi6.ipi6_addr) ? 1u : kInterfaceIndex;
      emit(IPPROTO_IPV6, 46 /* IPV6_PKTINFO */, &pi6, sizeof pi6);
      continue;
    }
    if (c->cmsg_level == IPPROTO_IPV6 && c->cmsg_type == IPV6_HOPLIMIT &&
        c->cmsg_len >= CMSG_LEN(sizeof(int))) {
      int hl = 0;
      memcpy(&hl, CMSG_DATA(c), sizeof hl);
      emit(IPPROTO_IPV6, 47 /* IPV6_HOPLIMIT */, &hl, sizeof hl);
      continue;
    }
  }
  if (msg.msg_flags & MSG_CTRUNC) *truncated = true;
  return at;
}

// Darwin's msghdr has 32-bit vector and control lengths. The iovec array
// itself has the native arm64 layout.
Sys socket_message(int fd, uint64_t addr, int flags, bool receive) {
  struct Header {
    uint64_t name;
    uint32_t name_len;
    iovec* iov;
    int32_t count;
    uint64_t control;
    uint32_t control_len, flags;
  };
  if (!vm::range_in_guest(addr, sizeof(Header))) return Sys::fail(d::EFAULT_);
  auto& h = *gp<Header>(addr);
  if (h.count < 0 || h.count > 1024) return Sys::fail(d::EINVAL_);
  if (h.count > 0) {
    uint64_t iov_addr = reinterpret_cast<uint64_t>(h.iov);
    if (!vm::range_in_guest(iov_addr, static_cast<uint64_t>(h.count) * sizeof(iovec)))
      return Sys::fail(d::EFAULT_);
    for (int32_t i = 0; i < h.count; ++i) {
      uint64_t base = reinterpret_cast<uint64_t>(h.iov[i].iov_base);
      if (h.iov[i].iov_len && !vm::range_in_guest(base, h.iov[i].iov_len))
        return Sys::fail(d::EFAULT_);
    }
  }
  msghdr msg{};
  msg.msg_iov = h.iov;
  msg.msg_iovlen = h.count;
  Address peer;
  if (h.name) {
    if (receive) {
      if (!vm::range_in_guest(h.name, std::min(h.name_len, kAddressMax))) return Sys::fail(d::EFAULT_);
    } else if (int e = peer.read(h.name, h.name_len)) {
      return Sys::fail(e);
    }
    msg.msg_name = peer.ptr();
    msg.msg_namelen = peer.len;
  }
  std::vector<uint8_t> control;
  if (!receive) {
    if (h.control && h.control_len) {
      if (int e = control_to_host(h.control, h.control_len, control)) return Sys::fail(e);
      msg.msg_control = control.empty() ? nullptr : control.data();
      msg.msg_controllen = control.size();
    }
    bool dgram = local_dgram(fd);
    int sflags = flags | MSG_NOSIGNAL | (is_inert_ctl(fd) || dgram ? MSG_DONTWAIT : 0);
    return sent(dgram, sendmsg(fd, &msg, sflags));
  }
  uint32_t control_room = h.control ? h.control_len : 0;
  if (control_room) {
    if (!vm::range_in_guest(h.control, control_room)) return Sys::fail(d::EFAULT_);
    uint32_t fds = std::min(kMaxPassedFds, control_room / 4);
    control.assign(std::max<size_t>(256, CMSG_SPACE(fds * sizeof(int))), 0);
    msg.msg_control = control.data();
    msg.msg_controllen = control.size();
  }
  ssize_t r = recvmsg(fd, &msg, flags);
  if (r < 0 && errno == EFAULT) {
    bool prepared = false;
    for (int32_t i = 0; i < h.count; ++i) {
      if (h.iov[i].iov_len &&
          memobj::prepare_write(reinterpret_cast<uint64_t>(h.iov[i].iov_base), h.iov[i].iov_len))
        prepared = true;
    }
    if (prepared) r = recvmsg(fd, &msg, flags);
  }
  if (r < 0) return host(r);
  if (h.name) {
    peer.len = msg.msg_namelen;
    peer.write(gp<void>(h.name), &h.name_len);
  }
  bool truncated = false;
  h.control_len = control_room ? control_to_guest(fd, msg, gp<uint8_t>(h.control), control_room, &truncated) : 0;
  h.flags = ((msg.msg_flags & MSG_OOB) ? 0x1u : 0u) |
            ((msg.msg_flags & MSG_EOR) ? 0x8u : 0u) |
            ((msg.msg_flags & MSG_TRUNC) ? 0x10u : 0u) |
            (truncated ? 0x20u : 0u);
  return Sys::ok(r);
}

Sys open_socket(int domain, int type, int protocol) {
  if (domain == 2 || domain == 30) {
    if ((type != SOCK_STREAM && type != SOCK_DGRAM) ||
        (protocol && protocol != IPPROTO_TCP && protocol != IPPROTO_UDP))
      return Sys::fail(d::EPROTONOSUPPORT_);
    int fd = socket(domain == 2 ? AF_INET : AF_INET6, type, protocol);
    if (fd >= 0) {
      set_inert_ctl(fd, false);
      clear_ip_rx(fd);
    }
    return host(fd);
  }
  // Local sockets: their addresses are paths under the root (Address).
  if (domain == 1) {
    if (type != SOCK_STREAM && type != SOCK_DGRAM && type != SOCK_SEQPACKET)
      return Sys::fail(d::err(EPROTOTYPE));
    if (protocol) return Sys::fail(d::EPROTONOSUPPORT_);
    int fd = socket(AF_UNIX, type, 0);
    if (fd >= 0) {
      set_inert_ctl(fd, false);
      clear_ip_rx(fd);
    }
    return host(fd);
  }
  // PF_SYSTEM SYSPROTO_EVENT: backed by a datagram socketpair so wifid and configd
  // receive Darwin 802.11 and data-link kernel events via kqueue/recv.
  if (domain == 32 && protocol == 1) {
    int fd = wifi::open_kev_socket();
    if (fd >= 0) {
      set_inert_ctl(fd, false);
      clear_ip_rx(fd);
    }
    return host(fd);
  }
  // PF_ROUTE (AF_ROUTE): loopback-echoing routing socket for configd IPMonitor.
  if (domain == 17) {
    int fd = wifi::open_route_socket();
    if (fd >= 0) {
      set_inert_ctl(fd, false);
      clear_ip_rx(fd);
    }
    return host(fd);
  }
  if (domain == 32 && protocol == 2) {
    // Keep the other end of the inert kernel control socket outside the guest's fd range.
    int pair[2];
    if (socketpair(AF_UNIX, SOCK_DGRAM | SOCK_CLOEXEC, 0, pair)) return Sys::fail(d::err(errno));
    int keep = fcntl(pair[1], F_DUPFD_CLOEXEC, 900);
    close(pair[1]);
    if (keep < 0) { close(pair[0]); return Sys::fail(d::EMFILE_); }
    set_inert_ctl(pair[0], true);
    return Sys::ok(pair[0]);
  }
  ILOG(kMissing, "socket domain %d type %d protocol %d (%s)", domain, type, protocol, g_exe_path);
  return Sys::fail(d::EAFNOSUPPORT_);
}

// Whether a connection's peer is this device itself: 127.0.0.0/8, ::1, or the former mapped
// into IPv6.
bool loopback(const sockaddr_storage& ss) {
  if (ss.ss_family == AF_INET)
    return (ntohl(reinterpret_cast<const sockaddr_in&>(ss).sin_addr.s_addr) >> 24) == 127;
  if (ss.ss_family == AF_INET6) {
    const in6_addr& a6 = reinterpret_cast<const sockaddr_in6&>(ss).sin6_addr;
    return IN6_IS_ADDR_LOOPBACK(&a6) || (IN6_IS_ADDR_V4MAPPED(&a6) && a6.s6_addr[12] == 127);
  }
  return true;  // not an Internet socket: nothing arrives from outside
}

// Listening sockets take connections from inside the device only. The firmware's launchd
// listens for lockdownd (62078) and remote pairing on every interface; on the Android device
// that would put them on its Wi-Fi. Bound to the loopback interface where the host allows it
// (unprivileged since Linux 5.7), so that nothing from outside is even queued; accept_socket
// turns away what arrives where it does not.
bool is_user_app() {
  std::string_view exe(g_exe_path);
  return exe.find("/Containers/Bundle/Application/") != std::string_view::npos;
}

Sys listen_socket(int fd, int backlog) {
  int domain = 0;
  socklen_t len = sizeof domain;
  if (!is_user_app() &&
      !getsockopt(fd, SOL_SOCKET, SO_DOMAIN, &domain, &len) &&
      (domain == AF_INET || domain == AF_INET6) &&
      setsockopt(fd, SOL_SOCKET, SO_BINDTODEVICE, "lo", 3) != 0)
    ILOG(kMissing, "listen fd %d: not bound to the loopback interface (%s)", fd, strerror(errno));
  Sys res = host(listen(fd, backlog));
  if (!res.err) kevent::socket_listening(fd);
  return res;
}

// (fd, sockaddr* peer, socklen_t* len)
Sys accept_socket(int fd, uint64_t dst, uint64_t len) {
  if (dst && (!vm::range_in_guest(len, 4) || !vm::range_in_guest(dst, std::min(*gp<uint32_t>(len), kAddressMax))))
    return Sys::fail(d::EFAULT_);
  Address peer;
  int conn = accept(fd, peer.ptr(), &peer.len);
  if (conn < 0) return Sys::fail(d::err(errno));
  // Through the loopback interface everything is the device's own, whatever address it used.
  char dev[16] = {};
  socklen_t dev_len = sizeof dev;
  bool local = !getsockopt(fd, SOL_SOCKET, SO_BINDTODEVICE, dev, &dev_len) && !strcmp(dev, "lo");
  if (!local && !is_user_app() && !loopback(peer.storage)) {
    close(conn);
    return Sys::fail(d::err(ECONNABORTED));
  }
  set_inert_ctl(conn, false);
  clear_ip_rx(conn);
  // Darwin's new socket has the listener's O_NONBLOCK; Linux's starts without.
  int flags = fcntl(fd, F_GETFL);
  if (flags >= 0 && (flags & O_NONBLOCK)) fcntl(conn, F_SETFL, fcntl(conn, F_GETFL) | O_NONBLOCK);
  if (dst) peer.write(gp<void>(dst), gp<uint32_t>(len));
  return Sys::ok(static_cast<uint64_t>(conn));
}

Sys bind_socket(int fd, Address& addr) {
  if (bind(fd, addr.ptr(), addr.len) == 0) return Sys::ok();
  int err = errno;
  if (err == EADDRINUSE &&
      (addr.storage.ss_family == AF_INET || addr.storage.ss_family == AF_INET6)) {
    uint16_t port = addr.storage.ss_family == AF_INET
                        ? ntohs(reinterpret_cast<const sockaddr_in&>(addr.storage).sin_port)
                        : ntohs(reinterpret_cast<const sockaddr_in6&>(addr.storage).sin6_port);
    int stype = 0;
    socklen_t slen = sizeof stype;
    if (port == 5353 && getsockopt(fd, SOL_SOCKET, SO_TYPE, &stype, &slen) == 0 && stype == SOCK_DGRAM) {
      int zero = 0, one = 1;
      setsockopt(fd, SOL_SOCKET, SO_REUSEPORT, &zero, sizeof zero);
      setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof one);
      if (bind(fd, addr.ptr(), addr.len) == 0) return Sys::ok();
      sockaddr_storage fallback = addr.storage;
      if (fallback.ss_family == AF_INET)
        reinterpret_cast<sockaddr_in&>(fallback).sin_port = 0;
      else
        reinterpret_cast<sockaddr_in6&>(fallback).sin6_port = 0;
      if (bind(fd, reinterpret_cast<const sockaddr*>(&fallback), addr.len) == 0) return Sys::ok();
    }
  }
  return Sys::fail(d::err(err));
}

Sys connect_socket(int fd, Address& dst) {
  Sys result = host(connect(fd, dst.ptr(), dst.len));
  if (!result.err || result.err == d::EINPROGRESS_) kevent::socket_connecting(fd);
  return result;
}

Sys socket_option(int fd, const uint64_t* a, bool get) {
  int level = a[1], opt = a[2];
  int domain;
  socklen_t domain_len = sizeof domain;
  if (getsockopt(fd, SOL_SOCKET, SO_DOMAIN, &domain, &domain_len) < 0) {
    if (errno == EBADF) return Sys::fail(d::EBADF_);
    // Non-socket descriptors (e.g. eventfd for PF_SYSTEM): advisory options.
    if (get && a[3] && a[4]) {
      if (!vm::range_in_guest(a[4], sizeof(uint32_t))) return Sys::fail(d::EFAULT_);
      uint32_t n = std::min(*gp<uint32_t>(a[4]), 4096u);
      if (n && !vm::range_in_guest(a[3], n)) return Sys::fail(d::EFAULT_);
      if (n) memset(gp<void>(a[3]), 0, n);
    }
    return Sys::ok();
  }
  if (domain != AF_INET && domain != AF_INET6) {
    // Darwin SOL_LOCAL (0) peer credentials on AF_UNIX sockets, translated from Linux SO_PEERCRED.
    if (domain == AF_UNIX && get && level == 0 && a[3] && a[4] &&
        (opt == 1 || opt == 2 || opt == 3 || opt == 6)) {
      if (!vm::range_in_guest(a[4], sizeof(socklen_t))) return Sys::fail(d::EFAULT_);
      auto* len = gp<socklen_t>(a[4]);
      uint32_t need = opt == 1 ? 76u : opt == 6 ? 32u : 4u;
      if (*len < need) return Sys::fail(d::EINVAL_);
      if (!vm::range_in_guest(a[3], need)) return Sys::fail(d::EFAULT_);
      ucred uc{};
      socklen_t ulen = sizeof uc;
      if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &uc, &ulen) < 0) return Sys::fail(d::err(errno));
      int32_t gpid = uc.pid > 0 ? proc::pid_of_host_pid(uc.pid) : -1;
      if (gpid < 0) gpid = proc::self_pid();
      proc::Cred cr{};
      if (!proc::cred_of_pid(gpid, &cr)) cr = proc::cred();
      if (opt == 2 || opt == 3) {  // LOCAL_PEERPID / LOCAL_PEEREPID
        memcpy(gp<void>(a[3]), &gpid, 4);
      } else if (opt == 6) {       // LOCAL_PEERTOKEN (audit_token_t)
        int32_t audit[8] = {-1, static_cast<int32_t>(cr.euid), static_cast<int32_t>(cr.egid),
                            static_cast<int32_t>(cr.ruid), static_cast<int32_t>(cr.rgid),
                            gpid, gpid, 1};
        memcpy(gp<void>(a[3]), audit, sizeof audit);
      } else {                     // LOCAL_PEERCRED (struct xucred: version, uid, ngroups, groups[16])
        uint8_t xu[76]{};
        memcpy(xu + 4, &cr.euid, 4);
        int16_t ngroups = 1;
        memcpy(xu + 8, &ngroups, 2);
        memcpy(xu + 12, &cr.egid, 4);
        memcpy(gp<void>(a[3]), xu, sizeof xu);
      }
      *len = need;
      return Sys::ok();
    }
    // Local socket pairs and inert control sockets have advisory options.
    if (get && a[3] && a[4]) {
      if (!vm::range_in_guest(a[4], sizeof(uint32_t))) return Sys::fail(d::EFAULT_);
      uint32_t n = std::min(*gp<uint32_t>(a[4]), 4096u);
      if (n && !vm::range_in_guest(a[3], n)) return Sys::fail(d::EFAULT_);
      if (n) memset(gp<void>(a[3]), 0, n);
    }
    return Sys::ok();
  }
  const bool out_if = get && level == IPPROTO_IP && opt == kIpOutIf;
  bool nosigpipe = false;
  bool policy = false;  // advisory Darwin options: set is accepted, get answers 0
  bool bound_if = false;
  bool is_timeval = false;
  bool ipv6_mreq_fix = false;
  bool ipv6_if_fix = false;
  if (level == 0xffff) {
    level = SOL_SOCKET;
    switch (opt) {
      case 4: opt = SO_REUSEADDR; break;
      case 8: opt = SO_KEEPALIVE; break;
      case 0x20: opt = SO_BROADCAST; break;
      case 0x200: opt = SO_REUSEPORT; break;
      case 0x1001: opt = SO_SNDBUF; break;
      case 0x1002: opt = SO_RCVBUF; break;
      case 0x1005: opt = SO_SNDTIMEO; is_timeval = true; break;
      case 0x1006: opt = SO_RCVTIMEO; is_timeval = true; break;
      case 0x1007: opt = SO_ERROR; break;
      case 0x1008: opt = SO_TYPE; break;
      case 0x1020:  // SO_NREAD (FIONREAD)
        if (!get) return Sys::fail(d::ENOPROTOOPT_);
        policy = true;  // handled below via FIONREAD branch
        break;
      case 0x1022:
        if (!get) return Sys::ok();  // send uses MSG_NOSIGNAL
        nosigpipe = true;
        break;
      // SO_RESTRICTIONS, SO_OPPORTUNISTIC, SO_TRAFFIC_CLASS, SO_DEFUNCTOK, SO_ISDEFUNCT,
      // SO_RECV_ANYIF, SO_NECP_CLIENTUUID, 0x1137, SO_NOWAKEFROMSLEEP, SO_NOAPNFALLBK, SO_RECV_WAKE_PKT:
      // Darwin's network policy options, which have nothing to restrict here.
      case 0x1081: case 0x1086: case 0x1102: case 0x1104: case 0x1108: case 0x1109:
      case 0x1111: case 0x1120: case 0x1137: case 0x10000: case 0x20000: case 0x40000:
        if (!get) return Sys::ok();
        policy = true;
        break;
      default:
        return Sys::fail(d::ENOPROTOOPT_);
    }
  } else if (level == IPPROTO_IP) {
    uint8_t ip_rx_bit = 0;
    switch (opt) {
      case 3: opt = IP_TOS; break;
      case 4: opt = IP_TTL; break;
      case 7: ip_rx_bit = kRxRecvDstAddr; break;
      case 9: opt = IP_MULTICAST_IF; break;
      case 10: opt = IP_MULTICAST_TTL; break;
      case 11: opt = IP_MULTICAST_LOOP; break;
      case 12: opt = IP_ADD_MEMBERSHIP; break;
      case 13: opt = IP_DROP_MEMBERSHIP; break;
      case 20: ip_rx_bit = kRxRecvIf; break;
      case 24: opt = IP_RECVTTL; break;
      case 25:  // IP_BOUND_IF
        if (!get) return Sys::ok();
        bound_if = true;
        break;
      case 26: ip_rx_bit = kRxPktInfo; break;
      default:
        if (!out_if) return Sys::fail(d::ENOPROTOOPT_);
        break;
    }
    if (ip_rx_bit) {
      if (!get) {
        if (a[4] < sizeof(int)) return Sys::fail(d::EINVAL_);
        if (!vm::range_in_guest(a[3], sizeof(int))) return Sys::fail(d::EFAULT_);
        int on = 0;
        memcpy(&on, gp<void>(a[3]), sizeof on);
        set_ip_rx(fd, ip_rx_bit, on != 0);
        int enable = get_ip_rx(fd) ? 1 : 0;
        return host(setsockopt(fd, IPPROTO_IP, IP_PKTINFO, &enable, sizeof enable));
      }
      if (!vm::range_in_guest(a[4], sizeof(socklen_t))) return Sys::fail(d::EFAULT_);
      auto* len = gp<socklen_t>(a[4]);
      if (*len < sizeof(int)) return Sys::fail(d::EINVAL_);
      if (!vm::range_in_guest(a[3], sizeof(int))) return Sys::fail(d::EFAULT_);
      int val = (get_ip_rx(fd) & ip_rx_bit) ? 1 : 0;
      memcpy(gp<void>(a[3]), &val, sizeof val);
      *len = sizeof val;
      return Sys::ok();
    }
  } else if (level == IPPROTO_TCP && opt == 1) {
    opt = TCP_NODELAY;
  } else if (level == IPPROTO_IPV6) {
    switch (opt) {
      case 4: opt = IPV6_UNICAST_HOPS; break;
      case 9: opt = IPV6_MULTICAST_IF; ipv6_if_fix = true; break;
      case 10: opt = IPV6_MULTICAST_HOPS; break;
      case 11: opt = IPV6_MULTICAST_LOOP; break;
      case 12: opt = IPV6_ADD_MEMBERSHIP; ipv6_mreq_fix = true; break;
      case 13: opt = IPV6_DROP_MEMBERSHIP; ipv6_mreq_fix = true; break;
      case 27: opt = IPV6_V6ONLY; break;
      case 37: opt = IPV6_RECVHOPLIMIT; break;
      case 42:  // IPV6_USE_MIN_MTU
        if (!get) return Sys::ok();
        policy = true;
        break;
      case 46: opt = IPV6_PKTINFO; break;
      case 47: opt = IPV6_HOPLIMIT; break;
      case 61: opt = IPV6_RECVPKTINFO; break;
      case 125:  // IPV6_BOUND_IF
        if (!get) return Sys::ok();
        bound_if = true;
        break;
      default:
        return Sys::fail(d::ENOPROTOOPT_);
    }
  } else if (!out_if) {
    return Sys::fail(d::ENOPROTOOPT_);
  }
  // Darwin arm64 struct timeval has 32-bit tv_usec + 4-byte padding; Linux uses 64-bit tv_usec.
  struct DarwinTimeval { int64_t sec; int32_t usec; int32_t pad; };
  static_assert(sizeof(DarwinTimeval) == 16);
  if (is_timeval) {
    if (!get) {
      if (a[4] != sizeof(DarwinTimeval)) return Sys::fail(d::EINVAL_);
      if (!vm::range_in_guest(a[3], sizeof(DarwinTimeval))) return Sys::fail(d::EFAULT_);
      DarwinTimeval dtv;
      memcpy(&dtv, gp<void>(a[3]), sizeof dtv);
      timeval ltv{dtv.sec, dtv.usec};
      return host(setsockopt(fd, level, opt, &ltv, sizeof ltv));
    }
    if (!vm::range_in_guest(a[4], sizeof(socklen_t))) return Sys::fail(d::EFAULT_);
    auto* len = gp<socklen_t>(a[4]);
    if (*len < sizeof(DarwinTimeval)) return Sys::fail(d::EINVAL_);
    if (!vm::range_in_guest(a[3], sizeof(DarwinTimeval))) return Sys::fail(d::EFAULT_);
    timeval ltv{};
    socklen_t llen = sizeof ltv;
    if (getsockopt(fd, level, opt, &ltv, &llen) < 0) return Sys::fail(d::err(errno));
    DarwinTimeval dtv{ltv.tv_sec, static_cast<int32_t>(ltv.tv_usec), 0};
    memcpy(gp<void>(a[3]), &dtv, sizeof dtv);
    *len = sizeof dtv;
    return Sys::ok();
  }
  if (!get) {
    if (a[4] && !vm::range_in_guest(a[3], a[4])) return Sys::fail(d::EFAULT_);
    if (level == IPPROTO_IP && (opt == IP_MULTICAST_TTL || opt == IP_MULTICAST_LOOP) && a[4] == 1) {
      int v = *gp<uint8_t>(a[3]);
      return host(setsockopt(fd, level, opt, &v, sizeof v));
    }
    if (ipv6_mreq_fix && a[4] == sizeof(ipv6_mreq)) {
      ipv6_mreq mreq{};
      memcpy(&mreq, gp<void>(a[3]), sizeof mreq);
      if (mreq.ipv6mr_interface == kInterfaceIndex || mreq.ipv6mr_interface == 1) mreq.ipv6mr_interface = 0;
      return host(setsockopt(fd, level, opt, &mreq, sizeof mreq));
    }
    if (ipv6_if_fix && a[4] == sizeof(int)) {
      int idx = 0;
      memcpy(&idx, gp<void>(a[3]), sizeof idx);
      if (idx == static_cast<int>(kInterfaceIndex) || idx == 1) idx = 0;
      return host(setsockopt(fd, level, opt, &idx, sizeof idx));
    }
    if (level == IPPROTO_IPV6 && opt == IPV6_PKTINFO && a[4] == sizeof(in6_pktinfo)) {
      in6_pktinfo pi6{};
      memcpy(&pi6, gp<void>(a[3]), sizeof pi6);
      if (pi6.ipi6_ifindex == kInterfaceIndex || pi6.ipi6_ifindex == 1) pi6.ipi6_ifindex = 0;
      return host(setsockopt(fd, level, opt, &pi6, sizeof pi6));
    }
    return host(setsockopt(fd, level, opt, gp<void>(a[3]), a[4]));
  }
  if (!vm::range_in_guest(a[4], sizeof(socklen_t))) return Sys::fail(d::EFAULT_);
  auto* len = gp<socklen_t>(a[4]);
  if (level == IPPROTO_IP && (opt == IP_MULTICAST_TTL || opt == IP_MULTICAST_LOOP) && *len == 1) {
    int v = 0;
    socklen_t vl = sizeof v;
    if (getsockopt(fd, level, opt, &v, &vl) < 0) return Sys::fail(d::err(errno));
    if (!vm::range_in_guest(a[3], 1)) return Sys::fail(d::EFAULT_);
    *gp<uint8_t>(a[3]) = static_cast<uint8_t>(v);
    *len = 1;
    return Sys::ok();
  }
  if ((level == SOL_SOCKET && opt == 0x1020) || out_if || nosigpipe || policy || bound_if ||
      (level == SOL_SOCKET && opt == SO_ERROR)) {
    if (!vm::range_in_guest(a[3], sizeof(int))) return Sys::fail(d::EFAULT_);
    if (*len < sizeof(int)) return Sys::fail(d::EINVAL_);
    int value = 0;
    *len = sizeof value;
    if (level == SOL_SOCKET && opt == 0x1020) {
      if (ioctl(fd, FIONREAD, &value) < 0) return Sys::fail(d::err(errno));
    } else if (nosigpipe) {
      value = 1;
    } else if (policy) {
      value = 0;
    } else if (bound_if) {
      value = static_cast<int>(kInterfaceIndex);
    } else if (out_if) {
      // Network.framework associates a connected socket with its NECP path.
      sockaddr_storage peer{};
      socklen_t size = sizeof peer;
      if (!getpeername(fd, reinterpret_cast<sockaddr*>(&peer), &size)) value = kInterfaceIndex;
      else if (errno != ENOTCONN) return Sys::fail(d::err(errno));
    } else {
      if (getsockopt(fd, level, opt, &value, len) < 0) return Sys::fail(d::err(errno));
      if (value) value = d::err(value);
    }
    *gp<int>(a[3]) = value;
    return Sys::ok();
  }
  if (*len && !vm::range_in_guest(a[3], *len)) return Sys::fail(d::EFAULT_);
  return host(getsockopt(fd, level, opt, gp<void>(a[3]), len));
}

// A UDP connect selects a route without sending any packets.
bool ipv4_route() {
  int fd = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
  if (fd < 0) return false;
  sockaddr_in dst{};
  dst.sin_family = AF_INET;
  dst.sin_port = htons(80);
  dst.sin_addr.s_addr = htonl(0xc0000201);
  bool ok = connect(fd, reinterpret_cast<sockaddr*>(&dst), sizeof dst) == 0;
  close(fd);
  return ok;
}

Sys necp_action(const uint64_t* a) {
  if (fcntl(static_cast<int>(a[0]), F_GETFD) < 0) return Sys::fail(d::EBADF_);
  auto* id = gp<uint8_t>(a[2]);
  auto* buf = gp<uint8_t>(a[4]);
  size_t size = a[5];
  if (a[3] && !vm::range_in_guest(a[2], a[3])) return Sys::fail(d::EFAULT_);
  if (size && !vm::range_in_guest(a[4], size)) return Sys::fail(d::EFAULT_);
  if (a[1] == 9) {  // COPY_INTERFACE
    struct Interface {
      char name[16];
      uint32_t index, generation, type, delegate, flags, mtu;
    };
    if (a[3] != 4 || size < sizeof(Interface)) return Sys::fail(d::EINVAL_);
    uint32_t req_index = 0;
    memcpy(&req_index, id, sizeof req_index);
    Interface iface{};
    if (req_index == kInterfaceIndex) {
      wifi::Report wr{};
      wifi::current(&wr);
      bool up = (wr.powered != 0 && wr.associated != 0) || ipv4_route();
      iface = {"en0", kInterfaceIndex, 1, 3, 0, up ? 0x1400u : 0u, 1500};
    } else if (req_index == 1) iface = {"lo0", 1, 1, 1, 0, 0, 16384};
    else return Sys::fail(d::ENOENT_);
    memset(buf, 0, size);
    memcpy(buf, &iface, sizeof iface);
    return Sys::ok();
  }
  if (a[3] != 16) return Sys::fail(d::EINVAL_);
  switch (a[1]) {
    case 1:  // ADD
      if (!fill_random(id, 16)) return Sys::fail(d::EIO_);
      id[9] &= ~1;
      return Sys::ok();
    case 2: case 18: return Sys::ok();
    case 4: case 16: case 26: {
      static constexpr uint8_t empty[16]{};
      if (!memcmp(id, empty, 16)) return Sys::fail(d::ENOENT_);
      // NECP results use packed TLVs with a one-byte type and a native 32-bit length.
      struct __attribute__((packed)) Field { uint8_t type; uint32_t length, value; };
      wifi::Report wr{};
      wifi::current(&wr);
      bool up = (wr.powered != 0 && wr.associated != 0) || ipv4_route();
      Field result[] = {{7, 4, up ? 0x24u : 0u}, {2, 4, 1}, {5, 4, kInterfaceIndex}, {10, 4, 1500}};
      if (size < sizeof result) return Sys::fail(d::ERANGE_);
      memcpy(buf, result, sizeof result);
      return Sys::ok(sizeof result);
    }
    case 17:  // ADD_FLOW
      if (size < 36) return Sys::fail(d::EINVAL_);
      if (!fill_random(buf + 16, 16)) return Sys::fail(d::EIO_);
      buf[25] |= 1;
      return Sys::ok();
    default:
      return Sys::fail(d::ENOTSUP_);
  }
}

Sys necp_match_policy(const uint64_t* a) {
  if (!a[2] || !vm::range_in_guest(a[2], 32)) return Sys::fail(d::EFAULT_);
  struct NecpAggregateResult {
    uint32_t routing_result;
    uint32_t routing_result_parameter;
    uint32_t filter_control_unit;
    uint32_t flow_divert_aggregate_unit;
    uint32_t service_action;
    uint32_t service_uuid[2];
    uint32_t service_flags;
    uint32_t service_data;
    uint32_t routed_interface_index;
    uint32_t direct_interface_index;
  };
  // XNU necp_aggregate_result is 32 bytes: use exact field layout to avoid ambiguity.
  uint32_t res[8]{};
  res[0] = 1;                // NECP_KERNEL_POLICY_RESULT_PASS
  res[1] = kInterfaceIndex;  // en0
  memcpy(gp<void>(a[2]), res, sizeof res);
  return Sys::ok();
}

Sys necp_session_action(const uint64_t* a) {
  if (fcntl(static_cast<int>(a[0]), F_GETFD) < 0) return Sys::fail(d::EBADF_);
  if (a[3] && (!a[2] || !vm::range_in_guest(a[2], a[3]))) return Sys::fail(d::EFAULT_);
  if (a[5] && (!a[4] || !vm::range_in_guest(a[4], a[5]))) return Sys::fail(d::EFAULT_);
  if (a[4] && a[5]) {
    memset(gp<void>(a[4]), 0, a[5]);
    if (a[1] == 1 && a[5] >= 4) {  // NECP_SESSION_ACTION_POLICY_ADD
      static std::atomic<uint32_t> next_policy{1};
      uint32_t pid = next_policy.fetch_add(1, std::memory_order_relaxed);
      if (!pid) pid = next_policy.fetch_add(1, std::memory_order_relaxed);
      memcpy(gp<void>(a[4]), &pid, sizeof pid);
    }
  }
  return Sys::ok();
}
// Minimal RFC 1035 IPv4 A-record resolver against /etc/resolv.conf for plain Linux hosts
// (where Android's /dev/socket/dnsproxyd does not exist and static glibc NSS is unavailable).
void resolve4_linux_dns(const char* name, size_t name_len, uint8_t* out, size_t cap, size_t* len) {
  if (cap < 4 || name_len == 0 || name_len > 253) return;
  char host[256];
  memcpy(host, name, name_len);
  host[name_len] = 0;
  in_addr literal{};
  if (inet_pton(AF_INET, host, &literal) == 1) {
    memcpy(out, &literal, 4);
    *len = 4;
    return;
  }

  struct Nameserver {
    sockaddr_storage addr{};
    socklen_t len = 0;
    int family = AF_UNSPEC;
  };
  Nameserver servers[4];
  int nservers = 0;
  if (FILE* f = fopen("/etc/resolv.conf", "r")) {
    char line[256];
    while (nservers < 4 && fgets(line, sizeof line, f)) {
      char ip[96];
      if (sscanf(line, " nameserver %95s", ip) != 1) continue;
      in_addr v4{};
      if (inet_pton(AF_INET, ip, &v4) == 1) {
        auto* sa = reinterpret_cast<sockaddr_in*>(&servers[nservers].addr);
        sa->sin_family = AF_INET;
        sa->sin_port = htons(53);
        sa->sin_addr = v4;
        servers[nservers].len = sizeof(sockaddr_in);
        servers[nservers].family = AF_INET;
        ++nservers;
        continue;
      }
      uint32_t scope = 0;
      if (char* pct = strchr(ip, '%')) {
        *pct = 0;
        scope = if_nametoindex(pct + 1);
        if (!scope) continue;
      }
      in6_addr v6{};
      if (inet_pton(AF_INET6, ip, &v6) == 1) {
        auto* sa6 = reinterpret_cast<sockaddr_in6*>(&servers[nservers].addr);
        sa6->sin6_family = AF_INET6;
        sa6->sin6_port = htons(53);
        sa6->sin6_addr = v6;
        sa6->sin6_scope_id = scope;
        servers[nservers].len = sizeof(sockaddr_in6);
        servers[nservers].family = AF_INET6;
        ++nservers;
      }
    }
    fclose(f);
  }
  if (nservers == 0) return;

  uint8_t pkt[512];
  uint16_t txid = 0;
  if (!fill_random(reinterpret_cast<uint8_t*>(&txid), sizeof txid)) return;
  memset(pkt, 0, 12);
  pkt[0] = static_cast<uint8_t>(txid >> 8);
  pkt[1] = static_cast<uint8_t>(txid & 0xff);
  pkt[2] = 0x01;  // RD = 1
  pkt[5] = 0x01;  // QDCOUNT = 1
  size_t qlen = 12;
  const char* p = host;
  while (*p) {
    const char* dot = strchr(p, '.');
    size_t l = dot ? static_cast<size_t>(dot - p) : strlen(p);
    if (l == 0) { if (!dot) break; p = dot + 1; continue; }
    if (l > 63 || qlen + 1 + l + 5 > sizeof pkt) return;
    pkt[qlen++] = static_cast<uint8_t>(l);
    memcpy(pkt + qlen, p, l);
    qlen += l;
    if (!dot) break;
    p = dot + 1;
  }
  pkt[qlen++] = 0;
  pkt[qlen++] = 0; pkt[qlen++] = 1;  // QTYPE = A
  pkt[qlen++] = 0; pkt[qlen++] = 1;  // QCLASS = IN

  auto skip_name = [](const uint8_t* buf, size_t blen, size_t off) -> size_t {
    for (int hops = 0; hops < 64 && off < blen; ++hops) {
      uint8_t b = buf[off];
      if (b == 0) return off + 1;
      if ((b & 0xc0) == 0xc0) return (off + 2 <= blen) ? off + 2 : blen + 1;
      off += 1 + b;
    }
    return blen + 1;
  };

  auto question_matches = [&](const uint8_t* resp, size_t rlen) -> bool {
    if (rlen < qlen) return false;
    // Compare QNAME labels case-insensitively and QTYPE/QCLASS exactly.
    size_t off = 12;
    while (off < qlen - 4) {
      uint8_t lbl = pkt[off];
      if (resp[off] != lbl) return false;
      ++off;
      if (lbl == 0) break;
      if (off + lbl > qlen - 4) return false;
      for (uint8_t k = 0; k < lbl; ++k) {
        if (tolower(static_cast<unsigned char>(resp[off + k])) !=
            tolower(static_cast<unsigned char>(pkt[off + k])))
          return false;
      }
      off += lbl;
    }
    return off == qlen - 4 && memcmp(resp + off, pkt + off, 4) == 0;
  };

  for (int s = 0; s < nservers && *len == 0; ++s) {
    int fd = socket(servers[s].family, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    if (fd < 0) continue;
    timeval tv{3, 0};
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof tv);
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof tv);
    uint8_t resp[512];
    ssize_t r = -1;
    if (connect(fd, reinterpret_cast<const sockaddr*>(&servers[s].addr), servers[s].len) == 0 &&
        send(fd, pkt, qlen, MSG_NOSIGNAL) == static_cast<ssize_t>(qlen)) {
      r = recv(fd, resp, sizeof resp, 0);
    }
    close(fd);
    if (r < 12) continue;
    size_t rlen = static_cast<size_t>(r);
    if (resp[0] != pkt[0] || resp[1] != pkt[1]) continue;
    if ((resp[2] & 0x80) == 0) continue;  // QR must be response (1)
    if ((resp[2] & 0x78) != 0) continue;  // OPCODE must be QUERY (0)
    if ((resp[2] & 0x02) != 0) continue;  // TC truncated
    if ((resp[3] & 0x0f) != 0) continue;  // RCODE != NOERROR
    uint16_t qd = static_cast<uint16_t>((resp[4] << 8) | resp[5]);
    uint16_t an = static_cast<uint16_t>((resp[6] << 8) | resp[7]);
    if (qd != 1 || !question_matches(resp, rlen)) continue;
    size_t off = qlen;
    for (uint16_t i = 0; i < an && off < rlen && *len + 4 <= cap; ++i) {
      off = skip_name(resp, rlen, off);
      if (off + 10 > rlen) break;
      uint16_t rtype = static_cast<uint16_t>((resp[off] << 8) | resp[off + 1]);
      uint16_t rclass = static_cast<uint16_t>((resp[off + 2] << 8) | resp[off + 3]);
      uint16_t rdlen = static_cast<uint16_t>((resp[off + 8] << 8) | resp[off + 9]);
      off += 10;
      if (off + rdlen > rlen) break;
      if (rtype == 1 && rclass == 1 && rdlen == 4) {
        memcpy(out + *len, resp + off, 4);
        *len += 4;
      }
      off += rdlen;
    }
  }
}
}  // namespace

void net_fd_closed(int fd) {
  set_inert_ctl(fd, false);
  clear_ip_rx(fd);
  wifi::on_fd_closed(fd);
}

// The static NDK resolver cannot query this phone's DNS. Use Android's resolver
// socket for AF_INET / SOCK_STREAM results, with the app's default network,
// falling back to /etc/resolv.conf UDP DNS queries on standard Linux hosts.
Sys resolve4(const uint64_t* a) {
  if (!a[5] || a[5] > 254) return Sys::fail(d::EINVAL_);
  if (!vm::range_in_guest(a[4], a[5]) || !vm::range_in_guest(a[3], sizeof(size_t)))
    return Sys::fail(d::EFAULT_);
  const char* name = gp<char>(a[4]);
  for (size_t i = 0; i < a[5]; ++i)
    if (static_cast<unsigned char>(name[i]) <= ' ') return Sys::fail(d::EINVAL_);
  auto* len = gp<size_t>(a[3]);
  size_t cap = *len;
  *len = 0;
  if (!cap) return Sys::ok();
  if (!vm::range_in_guest(a[2], cap)) return Sys::fail(d::EFAULT_);
  int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
  if (fd < 0) return Sys::fail(d::err(errno));
  timeval tv{5, 0};
  setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof tv);
  setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof tv);
  sockaddr_un server{AF_UNIX, "/dev/socket/dnsproxyd"};
  char query[320];
  int n = snprintf(query, sizeof query, "getaddrinfo %.*s ^ 0 2 1 6 0", int(a[5]), name) + 1;
  char status[4];
  bool used_android_dns = false;
  if (connect(fd, reinterpret_cast<sockaddr*>(&server), sizeof server) == 0) {
    used_android_dns = true;
    if (send(fd, query, n, MSG_NOSIGNAL) == n && recv(fd, status, 4, MSG_WAITALL) == 4 &&
        !memcmp(status, "222", 4)) {
      // Presence, flags, family, type, protocol and address length are big-endian.
      // The sockaddr itself is native. No canonical name was requested.
      uint32_t present;
      struct Result { uint32_t header[5]; sockaddr_in addr; uint32_t canon_len; } result;
      static_assert(sizeof(Result) == 40);
      while (*len + 4 <= cap && recv(fd, &present, sizeof present, MSG_WAITALL) == sizeof present && present &&
             recv(fd, &result, sizeof result, MSG_WAITALL) == sizeof result &&
             ntohl(result.header[4]) == sizeof(sockaddr_in) &&
             result.addr.sin_family == AF_INET && !result.canon_len) {
        memcpy(gp<uint8_t>(a[2]) + *len, &result.addr.sin_addr, 4);
        *len += 4;
      }
    }
  }
  close(fd);
  if (!used_android_dns) {
    resolve4_linux_dns(name, a[5], gp<uint8_t>(a[2]), cap, len);
  }
  return Sys::ok();
}

bool net_call(int n, const uint64_t* a, Sys* out) {
  int fd = a[0];
  switch (n) {
    case B_socket: *out = open_socket(a[0], a[1], a[2]); return true;
    case B_socketpair: {
      if (!vm::range_in_guest(a[3], sizeof(int[2]))) { *out = Sys::fail(d::EFAULT_); return true; }
      int pair[2];
      int domain = a[0] == 1 ? AF_UNIX : int(a[0]);
      *out = host(socketpair(domain, a[1], a[2], pair));
      if (!out->err) {
        set_inert_ctl(pair[0], false);
        set_inert_ctl(pair[1], false);
        clear_ip_rx(pair[0]);
        clear_ip_rx(pair[1]);
        memcpy(gp<void>(a[3]), pair, sizeof pair);
      }
      return true;
    }
    case B_connectx: {
      struct Endpoints {
        uint32_t srcif;
        uint64_t src;
        uint32_t src_len;
        uint64_t dst;
        uint32_t dst_len;
      };
      if (!vm::range_in_guest(a[1], sizeof(Endpoints))) { *out = Sys::fail(d::EFAULT_); return true; }
      if (a[6] && !vm::range_in_guest(a[6], sizeof(size_t))) { *out = Sys::fail(d::EFAULT_); return true; }
      if (a[7] && !vm::range_in_guest(a[7], sizeof(uint32_t))) { *out = Sys::fail(d::EFAULT_); return true; }
      Endpoints ep;
      memcpy(&ep, gp<void>(a[1]), sizeof ep);
      if (ep.srcif && ep.srcif != kInterfaceIndex) { *out = Sys::fail(d::ENOTSUP_); return true; }
      Address dst, src;
      int e = dst.read(ep.dst, ep.dst_len);
      // WebKit retries QUIC path migration indefinitely without NECP flow
      // registrations. Let its TCP candidate win before it starts migrating.
      if (!e && dst.storage.ss_family == AF_INET &&
          reinterpret_cast<sockaddr_in*>(dst.ptr())->sin_port == htons(443) &&
          std::string_view(g_exe_path).ends_with("/com.apple.WebKit.Networking")) {
        int type;
        socklen_t length = sizeof type;
        if (!getsockopt(fd, SOL_SOCKET, SO_TYPE, &type, &length) && type == SOCK_DGRAM)
          e = d::err(ENETUNREACH);
      }
      if (!e && ep.src) {
        e = src.read(ep.src, ep.src_len, true);
        if (!e && bind(fd, src.ptr(), src.len) < 0) e = d::err(errno);
      }
      *out = e ? Sys::fail(e) : connect_socket(fd, dst);
      if (!out->err || out->err == d::EINPROGRESS_) {
        if (a[6]) *gp<size_t>(a[6]) = 0;
        if (a[7]) *gp<uint32_t>(a[7]) = 1;
      }
      return true;
    }
    case B_bind: case B_connect: case B_connect_nocancel: {
      Address addr;
      int e = addr.read(a[1], a[2], n == B_bind);
      if (e == d::EAFNOSUPPORT_ && n != B_bind && gp<uint8_t>(a[1])[1] == 32)
        *out = Sys::ok();  // PF_SYSTEM control socket
      else if (e) *out = Sys::fail(e);
      else *out = n == B_bind ? bind_socket(fd, addr) : connect_socket(fd, addr);
      return true;
    }
    case B_getsockname: case B_getpeername: case B_recvfrom: case B_recvfrom_nocancel: {
      bool recv = n == B_recvfrom || n == B_recvfrom_nocancel;
      uint64_t dst = a[recv ? 4 : 1], len = a[recv ? 5 : 2];
      if ((!recv || dst) && (!vm::range_in_guest(len, 4) ||
          !vm::range_in_guest(dst, std::min(*gp<uint32_t>(len), kAddressMax)))) {
        *out = Sys::fail(d::EFAULT_);
        return true;
      }
      Address addr;
      ssize_t r;
      if (recv) {
        auto receive = [&] {
          return recvfrom(fd, gp<void>(a[1]), a[2], message_flags(a[3]),
                          dst ? addr.ptr() : nullptr, dst ? &addr.len : nullptr);
        };
        r = receive();
        if (r < 0 && errno == EFAULT && memobj::prepare_write(a[1], a[2])) r = receive();
      } else {
        r = n == B_getpeername ? getpeername(fd, addr.ptr(), &addr.len)
                              : getsockname(fd, addr.ptr(), &addr.len);
      }
      if (r >= 0 && dst) addr.write(gp<void>(dst), gp<uint32_t>(len));
      *out = host(r);
      return true;
    }
    case B_sendto: case B_sendto_nocancel: {
      Address addr;
      int e = a[4] ? addr.read(a[4], a[5]) : 0;
      bool dgram = !e && local_dgram(fd);
      int sflags = MSG_NOSIGNAL | message_flags(a[3]) | (is_inert_ctl(fd) || dgram ? MSG_DONTWAIT : 0);
      *out = e ? Sys::fail(e) : sent(dgram, sendto(fd, gp<void>(a[1]), a[2], sflags,
                                                   a[4] ? addr.ptr() : nullptr, a[4] ? addr.len : 0));
      return true;
    }
    case B_sendmsg: case B_sendmsg_nocancel: case B_recvmsg: case B_recvmsg_nocancel:
      *out = socket_message(fd, a[1], message_flags(a[2]), n == B_recvmsg || n == B_recvmsg_nocancel);
      return true;
    case B_listen: *out = listen_socket(fd, static_cast<int>(a[1])); return true;
    case B_accept: case B_accept_nocancel: *out = accept_socket(fd, a[1], a[2]); return true;
    case B_shutdown: *out = host(shutdown(fd, a[1])); return true;
    case B_getsockopt: case B_setsockopt:
      *out = socket_option(fd, a, n == B_getsockopt);
      return true;
    case B_necp_match_policy: *out = necp_match_policy(a); return true;
    case B_necp_open: *out = host(eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK)); return true;
    case B_necp_client_action: *out = necp_action(a); return true;
    case B_necp_session_open: *out = host(eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK)); return true;
    case B_necp_session_action: *out = necp_session_action(a); return true;
    default: return false;
  }
}
}  // namespace idroid::trap
