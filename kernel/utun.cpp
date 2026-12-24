// SPDX-License-Identifier: GPL-3.0-or-later

// Darwin utun (com.apple.net.utun_control) backed by Linux /dev/net/tun.
//
// Option numbers, ioctl layouts and routing record offsets are Darwin arm64's:
//   - UTUN_OPT_* and SYSPROTO_CONTROL/sockaddr_ctl: XNU bsd/net/if_utun.h and
//     bsd/sys/kern_control.h
//   - SIOC* interface ioctls and ifaliasreq/in6_aliasreq: XNU bsd/net/{if,if_var}.h,
//     bsd/netinet6/in6_var.h and bsd/sys/sockio.h
//   - PF_ROUTE rt_msghdr, RTM_*, RTA_* and compact netmasks: XNU bsd/net/route.h
//   - Linux tunnel/policy-routing transport: linux/if_tun.h, linux/rtnetlink.h and
//     linux/fib_rules.h
//
// Host isolation model:
//   - Guest utun routes are NEVER installed into RT_TABLE_MAIN (254). Each guest
//     instance derives a deterministic fwmark and dedicated routing table in
//     [kRouteTableMin, kRouteTableMax] (200..250) from its runtime scope
//     (path::shm_dir()), selected exclusively via FRA_FWMARK policy rules.
//   - Guest sockets opt into that table via SO_MARK (cleared for loopback and
//     physical-interface-bound sockets so VPN provider outbound traffic uses
//     RT_TABLE_MAIN). Unrelated host sockets keep mark 0 and are unaffected.
//   - If installing the IPv4 policy rule fails (for example, lacking CAP_NET_ADMIN
//     or CONFIG_IP_MULTIPLE_TABLES), connect_fd returns the host error instead of
//     falling back to RT_TABLE_MAIN.
//   - Only utun interfaces recorded in this guest's shared ownership registry
//     (<shm_dir>/utun-owned) whose live Linux ifindex still matches are visible
//     to queries, ioctls, packet I/O inheritance, or route updates.
#include "utun.h"

#include <arpa/inet.h>
#include <cerrno>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <ifaddrs.h>
#include <linux/fib_rules.h>
#include <linux/if_addr.h>
#include <linux/if_tun.h>
#include <linux/rtnetlink.h>

#ifndef IFA_F_NOPREFIXROUTE
#define IFA_F_NOPREFIXROUTE 0x200u
#endif
#ifndef IFF_TUN_EXCL
#define IFF_TUN_EXCL 0x8000
#endif
#include <net/if.h>
#include <poll.h>
#include <sys/file.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/sysmacros.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <mutex>
#include <string>
#include <vector>

#include "darwin.h"
#include "log.h"
#include "memobj.h"
#include "path.h"
#include "threads.h"
#include "vm.h"

namespace idroid::trap::utun {
namespace {
namespace d = idroid::darwin;

constexpr int kFdBits = 4096;
std::atomic<uint64_t> g_fd_bits[kFdBits / 64]{};

struct UtunFd {
  int fd = -1;
  char name[16] = {};
  uint32_t unit = 0;
  uint32_t host_index = 0;
  uint32_t guest_index = 0;
  uint32_t flags = 0;  // UTUN_OPT_FLAGS (bit 0 = NO_OUTPUT, bit 1 = NO_INPUT)
};

struct OwnedIf {
  char name[16] = {};
  uint32_t unit = 0;
  uint32_t host_index = 0;
  uint32_t guest_index = 0;
};

std::mutex g_mu;
std::vector<UtunFd> g_fds;

void set_bit(int fd, bool v) {
  if (fd < 0 || fd >= kFdBits) return;
  uint64_t bit = 1ull << (fd & 63);
  if (v) g_fd_bits[fd >> 6].fetch_or(bit, std::memory_order_release);
  else g_fd_bits[fd >> 6].fetch_and(~bit, std::memory_order_release);
}

bool parse_utun_unit(const char* name, uint32_t* unit_out) {
  if (!name || strncmp(name, "utun", 4) != 0) return false;
  const char* p = name + 4;
  if (*p < '0' || *p > '9') return false;
  char* end = nullptr;
  unsigned long v = strtoul(p, &end, 10);
  if (!end || *end != '\0' || v > 1000) return false;
  if (unit_out) *unit_out = static_cast<uint32_t>(v);
  return true;
}

std::string registry_path() {
  const char* dir = path::shm_dir();
  if (!dir || !*dir) return {};
  return std::string(dir) + "/utun-owned";
}

std::string policy_path() {
  const char* dir = path::shm_dir();
  if (!dir || !*dir) return {};
  return std::string(dir) + "/utun-policy";
}

// Cross-process lifecycle lock shared across policy allocation, rule installation,
// ownership registration, and last-interface cleanup. Prefers a namespace-wide path
// in /run so separate guests sharing a network namespace serialize table selection.
int open_lifecycle_lock() {
  const char* candidates[2] = {"/run/idroid-utun-policy.lock", nullptr};
  std::string fallback;
  const char* dir = path::shm_dir();
  if (dir && *dir) {
    mkdir(dir, 0777);
    fallback = std::string(dir) + "/utun-policy.lock";
    candidates[1] = fallback.c_str();
  }
  for (const char* p : candidates) {
    if (!p || !*p) continue;
    int fd = open(p, O_RDWR | O_CREAT | O_CLOEXEC, 0666);
    if (fd < 0) continue;
    if (flock(fd, LOCK_EX) == 0) return fd;
    close(fd);
  }
  return -1;
}

bool read_persisted_policy(PolicyConfig* out) {
  std::string pp = policy_path();
  if (pp.empty()) return false;
  FILE* f = fopen(pp.c_str(), "r");
  if (!f) return false;
  unsigned int tbl = 0, mark = 0;
  bool ok = (fscanf(f, "%u %x", &tbl, &mark) == 2) &&
            tbl >= kRouteTableMin && tbl <= kRouteTableMax && mark != 0;
  fclose(f);
  if (ok && out) {
    out->route_table = tbl;
    out->fwmark = mark;
  }
  return ok;
}

bool write_persisted_policy(const PolicyConfig& policy) {
  std::string pp = policy_path();
  if (pp.empty()) return false;
  std::string tmp = pp + ".tmp";
  FILE* f = fopen(tmp.c_str(), "w");
  if (!f) return false;
  fprintf(f, "%u %x\n", policy.route_table, policy.fwmark);
  bool ok = fflush(f) == 0 && fclose(f) == 0;
  if (!ok) {
    unlink(tmp.c_str());
    return false;
  }
  chmod(tmp.c_str(), 0644);
  if (rename(tmp.c_str(), pp.c_str()) != 0) {
    unlink(tmp.c_str());
    return false;
  }
  return true;
}

void remove_persisted_policy() {
  std::string pp = policy_path();
  if (!pp.empty()) unlink(pp.c_str());
}

bool owned_is_live(const OwnedIf& o) {
  if (o.host_index == 0 || !o.name[0]) return false;
  return if_nametoindex(o.name) == o.host_index;
}

// Reads and optionally rewrites the cross-process ownership registry while holding
// flock(LOCK_EX) or flock(LOCK_SH), pruning entries whose live Linux ifindex no
// longer matches.
std::vector<OwnedIf> load_owned_locked(int reg_fd, bool prune_write) {
  std::vector<OwnedIf> live;
  if (reg_fd < 0) return live;
  if (lseek(reg_fd, 0, SEEK_SET) != 0) return live;
  std::string data;
  char buf[1024];
  ssize_t n;
  while ((n = read(reg_fd, buf, sizeof buf)) > 0) data.append(buf, static_cast<size_t>(n));

  bool dirty = false;
  size_t pos = 0;
  while (pos < data.size()) {
    size_t nl = data.find('\n', pos);
    std::string line = data.substr(pos, nl == std::string::npos ? data.size() - pos : nl - pos);
    pos = (nl == std::string::npos) ? data.size() : nl + 1;
    if (line.empty()) continue;
    OwnedIf o{};
    unsigned int unit = 0, hidx = 0, gidx = 0;
    if (sscanf(line.c_str(), "%15s %u %u %u", o.name, &unit, &hidx, &gidx) == 4 &&
        parse_utun_unit(o.name, nullptr)) {
      o.unit = unit;
      o.host_index = hidx;
      o.guest_index = gidx;
      if (owned_is_live(o)) {
        live.push_back(o);
      } else {
        dirty = true;
      }
    } else {
      dirty = true;
    }
  }

  if (prune_write && dirty) {
    if (ftruncate(reg_fd, 0) == 0 && lseek(reg_fd, 0, SEEK_SET) == 0) {
      std::string out;
      for (const auto& o : live) {
        char line[96];
        int len = snprintf(line, sizeof line, "%s %u %u %u\n",
                           o.name, o.unit, o.host_index, o.guest_index);
        if (len > 0) out.append(line, static_cast<size_t>(len));
      }
      if (!out.empty()) {
        ssize_t wr = write(reg_fd, out.data(), out.size());
        (void)wr;
      }
    }
  }
  return live;
}

void write_owned_locked(int reg_fd, const std::vector<OwnedIf>& list) {
  if (reg_fd < 0) return;
  if (ftruncate(reg_fd, 0) != 0 || lseek(reg_fd, 0, SEEK_SET) != 0) return;
  std::string out;
  for (const auto& o : list) {
    char line[96];
    int len = snprintf(line, sizeof line, "%s %u %u %u\n",
                       o.name, o.unit, o.host_index, o.guest_index);
    if (len > 0) out.append(line, static_cast<size_t>(len));
  }
  if (!out.empty()) {
    ssize_t wr = write(reg_fd, out.data(), out.size());
    (void)wr;
  }
}

int open_registry(bool writable) {
  std::string rp = registry_path();
  if (rp.empty()) return -1;
  int flags = (writable ? (O_RDWR | O_CREAT) : O_RDONLY) | O_CLOEXEC;
  int fd = open(rp.c_str(), flags, 0600);
  if (fd < 0) return -1;
  if (flock(fd, writable ? LOCK_EX : LOCK_SH) != 0) {
    close(fd);
    return -1;
  }
  return fd;
}

std::vector<OwnedIf> load_owned_interfaces() {
  int fd = open_registry(false);
  if (fd < 0) return {};
  auto live = load_owned_locked(fd, false);
  close(fd);
  return live;
}

bool is_owned_match(const char* name, uint32_t host_index, OwnedIf* out = nullptr) {
  if (!name || !host_index) return false;
  for (const auto& o : load_owned_interfaces()) {
    if (o.host_index == host_index && strcmp(o.name, name) == 0) {
      if (out) *out = o;
      return true;
    }
  }
  return false;
}

bool register_owned_interface(const UtunFd& u) {
  const char* dir = path::shm_dir();
  if (dir && *dir) mkdir(dir, 0777);
  int fd = open_registry(true);
  if (fd < 0) return false;
  auto list = load_owned_locked(fd, false);
  bool found = false;
  for (auto& o : list) {
    if (o.host_index == u.host_index && strcmp(o.name, u.name) == 0) {
      o.unit = u.unit;
      o.guest_index = u.guest_index;
      found = true;
      break;
    }
  }
  if (!found) {
    OwnedIf o{};
    snprintf(o.name, sizeof o.name, "%s", u.name);
    o.unit = u.unit;
    o.host_index = u.host_index;
    o.guest_index = u.guest_index;
    list.push_back(o);
  }
  write_owned_locked(fd, list);
  close(fd);
  return true;
}

uint32_t linux_flags_to_darwin(unsigned int lf) {
  uint32_t df = 0;
  if (lf & IFF_UP) df |= 0x1u;             // IFF_UP
  if (lf & IFF_BROADCAST) df |= 0x2u;      // IFF_BROADCAST
  if (lf & IFF_LOOPBACK) df |= 0x8u;       // IFF_LOOPBACK
  if (lf & IFF_POINTOPOINT) df |= 0x10u;   // IFF_POINTOPOINT
  if (lf & IFF_RUNNING) df |= 0x40u;       // IFF_RUNNING
  if (lf & IFF_NOARP) df |= 0x80u;         // IFF_NOARP
  if (lf & IFF_PROMISC) df |= 0x100u;      // IFF_PROMISC
  if (lf & IFF_MULTICAST) df |= 0x8000u;   // IFF_MULTICAST
  return df;
}

void put_sin(uint8_t* dst, uint32_t ip_be) {
  memset(dst, 0, 16);
  dst[0] = 16;
  dst[1] = 2;  // AF_INET
  memcpy(dst + 4, &ip_be, 4);
}

int mask_to_prefix4(uint32_t mask_be) {
  uint32_t m = ntohl(mask_be);
  int bits = 0;
  while (m & 0x80000000u) {
    ++bits;
    m <<= 1;
  }
  return bits;
}

int mask_to_prefix6(const uint8_t mask[16]) {
  int bits = 0;
  for (int i = 0; i < 16; ++i) {
    uint8_t b = mask[i];
    if (b == 0xff) {
      bits += 8;
    } else {
      while (b & 0x80) {
        ++bits;
        b <<= 1;
      }
      break;
    }
  }
  return bits;
}

bool is_reserved_table(uint32_t table) {
  return table == 0 || table == RT_TABLE_DEFAULT || table == RT_TABLE_MAIN ||
         table == RT_TABLE_LOCAL;
}

int netlink_do(void* msg, size_t len) {
  int nl = socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, NETLINK_ROUTE);
  if (nl < 0) return errno;
  sockaddr_nl dst{};
  dst.nl_family = AF_NETLINK;
  auto* hdr = reinterpret_cast<nlmsghdr*>(msg);
  hdr->nlmsg_seq = 1;
  hdr->nlmsg_flags |= NLM_F_ACK;
  timeval tv{1, 0};
  setsockopt(nl, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof tv);
  if (sendto(nl, msg, len, 0, reinterpret_cast<sockaddr*>(&dst), sizeof dst) < 0) {
    int e = errno;
    close(nl);
    return e;
  }
  alignas(nlmsghdr) uint8_t resp[4096];
  ssize_t n = recv(nl, resp, sizeof resp, 0);
  close(nl);
  if (n < static_cast<ssize_t>(sizeof(nlmsghdr))) return 0;
  auto* rh = reinterpret_cast<nlmsghdr*>(resp);
  if (rh->nlmsg_type == NLMSG_ERROR && n >= static_cast<ssize_t>(NLMSG_LENGTH(sizeof(nlmsgerr)))) {
    auto* err = reinterpret_cast<nlmsgerr*>(NLMSG_DATA(rh));
    return err->error < 0 ? -err->error : 0;
  }
  return 0;
}

void rtattr_add(nlmsghdr* hdr, size_t max_len, uint16_t type, const void* data, size_t dlen) {
  size_t rta_len = RTA_LENGTH(dlen);
  if (NLMSG_ALIGN(hdr->nlmsg_len) + RTA_ALIGN(rta_len) > max_len) return;
  auto* rta = reinterpret_cast<rtattr*>(reinterpret_cast<uint8_t*>(hdr) + NLMSG_ALIGN(hdr->nlmsg_len));
  rta->rta_type = type;
  rta->rta_len = static_cast<uint16_t>(rta_len);
  if (dlen && data) memcpy(RTA_DATA(rta), data, dlen);
  hdr->nlmsg_len = static_cast<uint32_t>(NLMSG_ALIGN(hdr->nlmsg_len) + RTA_ALIGN(rta_len));
}

int linux_rule_op(int family, const PolicyConfig& policy, bool add) {
  if (!policy.fwmark || is_reserved_table(policy.route_table)) return EINVAL;
  alignas(nlmsghdr) uint8_t buf[256] = {};
  auto* hdr = reinterpret_cast<nlmsghdr*>(buf);
  hdr->nlmsg_len = NLMSG_LENGTH(sizeof(fib_rule_hdr));
  hdr->nlmsg_type = add ? RTM_NEWRULE : RTM_DELRULE;
  hdr->nlmsg_flags = NLM_F_REQUEST | (add ? (NLM_F_CREATE | NLM_F_EXCL) : 0);
  auto* frh = reinterpret_cast<fib_rule_hdr*>(NLMSG_DATA(hdr));
  frh->family = static_cast<uint8_t>(family);
  frh->table = policy.route_table <= 255 ? static_cast<uint8_t>(policy.route_table)
                                         : static_cast<uint8_t>(RT_TABLE_UNSPEC);
  frh->action = FR_ACT_TO_TBL;
  uint32_t mark = policy.fwmark;
  uint32_t mask = 0xffffffffu;
  uint32_t table = policy.route_table;
  uint32_t prio = kRulePriority;
  rtattr_add(hdr, sizeof buf, FRA_PRIORITY, &prio, 4);
  rtattr_add(hdr, sizeof buf, FRA_FWMARK, &mark, 4);
  rtattr_add(hdr, sizeof buf, FRA_FWMASK, &mask, 4);
  rtattr_add(hdr, sizeof buf, FRA_TABLE, &table, 4);
  int e = netlink_do(buf, hdr->nlmsg_len);
  if (add && e == EEXIST) return 0;
  if (!add && (e == ENOENT || e == ESRCH)) return 0;
  return e;
}

int ensure_policy_rules(const PolicyConfig& policy, bool install) {
  int e4 = linux_rule_op(AF_INET, policy, install);
  if (install && e4 != 0) return e4;
  int e6 = linux_rule_op(AF_INET6, policy, install);
  if (install && e6 != 0 && e6 != EAFNOSUPPORT && e6 != EPROTONOSUPPORT) {
    (void)linux_rule_op(AF_INET, policy, false);
    return e6;
  }
  return 0;
}

// Scans live Linux policy rules and routes in this network namespace to identify
// table IDs and fwmarks already in use (by other guests or host services).
void collect_used_policy_ids(bool used_tables[256], std::vector<uint32_t>* used_marks) {
  auto scan_rules = [&](int family) {
    int nl = socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, NETLINK_ROUTE);
    if (nl < 0) return;
    timeval tv{1, 0};
    setsockopt(nl, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof tv);
    alignas(nlmsghdr) uint8_t req[64] = {};
    auto* rh = reinterpret_cast<nlmsghdr*>(req);
    rh->nlmsg_len = NLMSG_LENGTH(sizeof(fib_rule_hdr));
    rh->nlmsg_type = RTM_GETRULE;
    rh->nlmsg_flags = NLM_F_REQUEST | NLM_F_DUMP;
    rh->nlmsg_seq = 1;
    reinterpret_cast<fib_rule_hdr*>(NLMSG_DATA(rh))->family = static_cast<uint8_t>(family);
    sockaddr_nl dst{};
    dst.nl_family = AF_NETLINK;
    if (sendto(nl, req, rh->nlmsg_len, 0, reinterpret_cast<sockaddr*>(&dst), sizeof dst) < 0) {
      close(nl);
      return;
    }
    alignas(nlmsghdr) uint8_t resp[16384];
    bool done = false;
    while (!done) {
      ssize_t n = recv(nl, resp, sizeof resp, 0);
      if (n <= 0) break;
      for (auto* h = reinterpret_cast<nlmsghdr*>(resp); NLMSG_OK(h, static_cast<size_t>(n));
           h = NLMSG_NEXT(h, n)) {
        if (h->nlmsg_type == NLMSG_DONE || h->nlmsg_type == NLMSG_ERROR) { done = true; break; }
        if (h->nlmsg_type != RTM_NEWRULE) continue;
        auto* frh = reinterpret_cast<fib_rule_hdr*>(NLMSG_DATA(h));
        uint32_t rtable = frh->table;
        uint32_t mark = 0;
        int alen = static_cast<int>(h->nlmsg_len) - static_cast<int>(NLMSG_LENGTH(sizeof(fib_rule_hdr)));
        auto* a = reinterpret_cast<rtattr*>(
            reinterpret_cast<uint8_t*>(frh) + NLMSG_ALIGN(sizeof(fib_rule_hdr)));
        for (; RTA_OK(a, alen); a = RTA_NEXT(a, alen)) {
          if (a->rta_type == FRA_TABLE && RTA_PAYLOAD(a) >= 4) memcpy(&rtable, RTA_DATA(a), 4);
          else if (a->rta_type == FRA_FWMARK && RTA_PAYLOAD(a) >= 4) memcpy(&mark, RTA_DATA(a), 4);
        }
        if (rtable < 256) used_tables[rtable] = true;
        if (mark && used_marks) used_marks->push_back(mark);
      }
    }
    close(nl);
  };
  scan_rules(AF_INET);
  scan_rules(AF_INET6);

  auto scan_routes = [&](int family) {
    int nl = socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, NETLINK_ROUTE);
    if (nl < 0) return;
    timeval tv{1, 0};
    setsockopt(nl, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof tv);
    alignas(nlmsghdr) uint8_t req[64] = {};
    auto* rh = reinterpret_cast<nlmsghdr*>(req);
    rh->nlmsg_len = NLMSG_LENGTH(sizeof(rtmsg));
    rh->nlmsg_type = RTM_GETROUTE;
    rh->nlmsg_flags = NLM_F_REQUEST | NLM_F_DUMP;
    rh->nlmsg_seq = 1;
    auto* rt = reinterpret_cast<rtmsg*>(NLMSG_DATA(rh));
    rt->rtm_family = static_cast<uint8_t>(family);
    rt->rtm_table = static_cast<uint8_t>(RT_TABLE_UNSPEC);
    sockaddr_nl dst{};
    dst.nl_family = AF_NETLINK;
    if (sendto(nl, req, rh->nlmsg_len, 0, reinterpret_cast<sockaddr*>(&dst), sizeof dst) < 0) {
      close(nl);
      return;
    }
    alignas(nlmsghdr) uint8_t resp[16384];
    bool done = false;
    while (!done) {
      ssize_t n = recv(nl, resp, sizeof resp, 0);
      if (n <= 0) break;
      for (auto* h = reinterpret_cast<nlmsghdr*>(resp); NLMSG_OK(h, static_cast<size_t>(n));
           h = NLMSG_NEXT(h, n)) {
        if (h->nlmsg_type == NLMSG_DONE || h->nlmsg_type == NLMSG_ERROR) { done = true; break; }
        if (h->nlmsg_type != RTM_NEWROUTE) continue;
        auto* r = reinterpret_cast<rtmsg*>(NLMSG_DATA(h));
        uint32_t rtable = r->rtm_table;
        int alen = RTM_PAYLOAD(h);
        for (auto* a = RTM_RTA(r); RTA_OK(a, alen); a = RTA_NEXT(a, alen)) {
          if (a->rta_type == RTA_TABLE && RTA_PAYLOAD(a) >= 4) memcpy(&rtable, RTA_DATA(a), 4);
        }
        if (rtable < 256) used_tables[rtable] = true;
      }
    }
    close(nl);
  };
  scan_routes(AF_INET);
  scan_routes(AF_INET6);
}

// Must be called while holding open_lifecycle_lock().
int allocate_exclusive_policy_locked(PolicyConfig* out) {
  PolicyConfig existing{};
  if (read_persisted_policy(&existing)) {
    *out = existing;
    return 0;
  }
  bool used_tables[256] = {};
  std::vector<uint32_t> used_marks;
  collect_used_policy_ids(used_tables, &used_marks);

  PolicyConfig base = derive_policy(path::shm_dir());
  constexpr uint32_t kSpan = kRouteTableMax - kRouteTableMin + 1;
  uint32_t start = base.route_table - kRouteTableMin;
  uint32_t chosen_table = 0;
  for (uint32_t i = 0; i < kSpan; ++i) {
    uint32_t cand = kRouteTableMin + ((start + i) % kSpan);
    if (!used_tables[cand]) {
      chosen_table = cand;
      break;
    }
  }
  if (!chosen_table) return ENOSPC;

  uint32_t mark = base.fwmark;
  auto mark_used = [&](uint32_t m) {
    return std::find(used_marks.begin(), used_marks.end(), m) != used_marks.end();
  };
  for (uint32_t i = 0; i < 1024 && mark_used(mark); ++i) {
    mark = 0x49440000u | (((mark & 0x0000fffeu) + 2u) & 0x0000fffeu) | 1u;
  }
  if (mark_used(mark)) return ENOSPC;

  PolicyConfig chosen{mark, chosen_table};
  if (!write_persisted_policy(chosen)) return EIO;
  *out = chosen;
  return 0;
}

void flush_guest_table_family(int family, uint32_t table) {
  if (is_reserved_table(table)) return;
  int nl = socket(AF_NETLINK, SOCK_RAW | SOCK_CLOEXEC, NETLINK_ROUTE);
  if (nl < 0) return;
  timeval tv{1, 0};
  setsockopt(nl, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof tv);

  alignas(nlmsghdr) uint8_t req[128] = {};
  auto* rh = reinterpret_cast<nlmsghdr*>(req);
  rh->nlmsg_len = NLMSG_LENGTH(sizeof(rtmsg));
  rh->nlmsg_type = RTM_GETROUTE;
  rh->nlmsg_flags = NLM_F_REQUEST | NLM_F_DUMP;
  rh->nlmsg_seq = 1;
  auto* rt = reinterpret_cast<rtmsg*>(NLMSG_DATA(rh));
  rt->rtm_family = static_cast<uint8_t>(family);
  rt->rtm_table = table <= 255 ? static_cast<uint8_t>(table) : static_cast<uint8_t>(RT_TABLE_UNSPEC);

  sockaddr_nl dst{};
  dst.nl_family = AF_NETLINK;
  if (sendto(nl, req, rh->nlmsg_len, 0, reinterpret_cast<sockaddr*>(&dst), sizeof dst) < 0) {
    close(nl);
    return;
  }

  struct RouteEntry {
    uint32_t oif = 0;
    uint32_t metric = 0;
    uint8_t dst_len = 0;
    uint8_t dst[16] = {};
  };
  std::vector<RouteEntry> to_del;

  alignas(nlmsghdr) uint8_t resp[16384];
  bool done = false;
  while (!done) {
    ssize_t n = recv(nl, resp, sizeof resp, 0);
    if (n <= 0) break;
    for (auto* h = reinterpret_cast<nlmsghdr*>(resp); NLMSG_OK(h, static_cast<size_t>(n));
         h = NLMSG_NEXT(h, n)) {
      if (h->nlmsg_type == NLMSG_DONE) { done = true; break; }
      if (h->nlmsg_type == NLMSG_ERROR) { done = true; break; }
      if (h->nlmsg_type != RTM_NEWROUTE) continue;
      auto* r = reinterpret_cast<rtmsg*>(NLMSG_DATA(h));
      // Only remove routes tagged with this module's dedicated rtm_protocol.
      if (r->rtm_family != family || r->rtm_protocol != kGuestRouteProto) continue;
      uint32_t rtable = r->rtm_table;
      RouteEntry e{};
      e.dst_len = r->rtm_dst_len;
      int alen = RTM_PAYLOAD(h);
      for (auto* a = RTM_RTA(r); RTA_OK(a, alen); a = RTA_NEXT(a, alen)) {
        if (a->rta_type == RTA_TABLE && RTA_PAYLOAD(a) >= 4) {
          memcpy(&rtable, RTA_DATA(a), 4);
        } else if (a->rta_type == RTA_OIF && RTA_PAYLOAD(a) >= 4) {
          memcpy(&e.oif, RTA_DATA(a), 4);
        } else if (a->rta_type == RTA_PRIORITY && RTA_PAYLOAD(a) >= 4) {
          memcpy(&e.metric, RTA_DATA(a), 4);
        } else if (a->rta_type == RTA_DST) {
          size_t copy_n = std::min<size_t>(RTA_PAYLOAD(a), sizeof e.dst);
          memcpy(e.dst, RTA_DATA(a), copy_n);
        }
      }
      if (rtable == table && e.oif != 0) to_del.push_back(e);
    }
  }
  close(nl);

  for (const auto& e : to_del) {
    alignas(nlmsghdr) uint8_t msg[256] = {};
    size_t mlen = 0;
    if (family == AF_INET) {
      uint32_t d4 = 0;
      memcpy(&d4, e.dst, 4);
      mlen = build_route_netlink4(msg, sizeof msg, e.oif, table, false, d4, e.dst_len, e.metric);
    } else if (family == AF_INET6) {
      mlen = build_route_netlink6(msg, sizeof msg, e.oif, table, false, e.dst, e.dst_len, e.metric);
    }
    if (mlen) (void)netlink_do(msg, mlen);
  }
}

// Must be called while holding open_lifecycle_lock().
void cleanup_guest_policy_if_empty_locked() {
  int fd = open_registry(true);
  if (fd >= 0) {
    auto live = load_owned_locked(fd, true);
    close(fd);
    if (!live.empty()) return;
  }
  PolicyConfig policy{};
  if (!read_persisted_policy(&policy)) return;
  flush_guest_table_family(AF_INET, policy.route_table);
  flush_guest_table_family(AF_INET6, policy.route_table);
  (void)ensure_policy_rules(policy, false);
  remove_persisted_policy();
}

void cleanup_guest_policy_if_empty() {
  int lfd = open_lifecycle_lock();
  if (lfd < 0) return;
  cleanup_guest_policy_if_empty_locked();
  close(lfd);
}

int set_linux_link_up(const char* name, bool up) {
  int s = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
  if (s < 0) return errno;
  ifreq ifr{};
  snprintf(ifr.ifr_name, IFNAMSIZ, "%.*s", IFNAMSIZ - 1, name);
  if (ioctl(s, SIOCGIFFLAGS, &ifr) < 0) {
    int e = errno;
    close(s);
    return e;
  }
  if (up) ifr.ifr_flags |= (IFF_UP | IFF_RUNNING);
  else ifr.ifr_flags &= ~IFF_UP;
  int rc = ioctl(s, SIOCSIFFLAGS, &ifr) < 0 ? errno : 0;
  close(s);
  return rc;
}

int linux_addr_op4(uint32_t host_ifindex, bool add, uint32_t local_be, uint32_t peer_be, int prefix) {
  alignas(nlmsghdr) uint8_t buf[256] = {};
  auto* hdr = reinterpret_cast<nlmsghdr*>(buf);
  hdr->nlmsg_len = NLMSG_LENGTH(sizeof(ifaddrmsg));
  hdr->nlmsg_type = add ? RTM_NEWADDR : RTM_DELADDR;
  hdr->nlmsg_flags = NLM_F_REQUEST | (add ? (NLM_F_CREATE | NLM_F_REPLACE) : 0);
  auto* ifa = reinterpret_cast<ifaddrmsg*>(NLMSG_DATA(hdr));
  ifa->ifa_family = AF_INET;
  ifa->ifa_prefixlen = static_cast<uint8_t>(prefix > 0 && prefix <= 32 ? prefix : 32);
  ifa->ifa_index = host_ifindex;
  ifa->ifa_scope = RT_SCOPE_UNIVERSE;
  // Suppress kernel-generated connected prefix routes in RT_TABLE_MAIN so unmarked
  // host traffic inside the VPN subnet is never pulled into utun.
  uint32_t ifa_flags = IFA_F_NOPREFIXROUTE;
  rtattr_add(hdr, sizeof buf, IFA_FLAGS, &ifa_flags, 4);
  rtattr_add(hdr, sizeof buf, IFA_LOCAL, &local_be, 4);
  if (peer_be && peer_be != local_be) {
    rtattr_add(hdr, sizeof buf, IFA_ADDRESS, &peer_be, 4);
  } else {
    rtattr_add(hdr, sizeof buf, IFA_ADDRESS, &local_be, 4);
  }
  return netlink_do(buf, hdr->nlmsg_len);
}

int linux_addr_op6(uint32_t host_ifindex, bool add, const uint8_t addr[16], int prefix) {
  alignas(nlmsghdr) uint8_t buf[256] = {};
  auto* hdr = reinterpret_cast<nlmsghdr*>(buf);
  hdr->nlmsg_len = NLMSG_LENGTH(sizeof(ifaddrmsg));
  hdr->nlmsg_type = add ? RTM_NEWADDR : RTM_DELADDR;
  hdr->nlmsg_flags = NLM_F_REQUEST | (add ? (NLM_F_CREATE | NLM_F_REPLACE) : 0);
  auto* ifa = reinterpret_cast<ifaddrmsg*>(NLMSG_DATA(hdr));
  ifa->ifa_family = AF_INET6;
  ifa->ifa_prefixlen = static_cast<uint8_t>(prefix > 0 && prefix <= 128 ? prefix : 128);
  ifa->ifa_index = host_ifindex;
  ifa->ifa_scope = RT_SCOPE_UNIVERSE;
  uint32_t ifa_flags = IFA_F_NOPREFIXROUTE;
  rtattr_add(hdr, sizeof buf, IFA_FLAGS, &ifa_flags, 4);
  rtattr_add(hdr, sizeof buf, IFA_LOCAL, addr, 16);
  return netlink_do(buf, hdr->nlmsg_len);
}

int linux_route_op4(uint32_t host_ifindex, uint32_t table, bool add, uint32_t dst_be,
                    int prefix, uint32_t metric) {
  alignas(nlmsghdr) uint8_t buf[256] = {};
  size_t len = build_route_netlink4(buf, sizeof buf, host_ifindex, table, add, dst_be, prefix, metric);
  if (!len) return EINVAL;
  int e = netlink_do(buf, len);
  if (!add && (e == ENOENT || e == ESRCH)) return 0;
  return e;
}

int linux_route_op6(uint32_t host_ifindex, uint32_t table, bool add, const uint8_t dst[16],
                    int prefix, uint32_t metric) {
  alignas(nlmsghdr) uint8_t buf[256] = {};
  size_t len = build_route_netlink6(buf, sizeof buf, host_ifindex, table, add, dst, prefix, metric);
  if (!len) return EINVAL;
  int e = netlink_do(buf, len);
  if (!add && (e == ENOENT || e == ESRCH)) return 0;
  return e;
}

bool get_fd_entry(int fd, UtunFd* out) {
  std::lock_guard<std::mutex> lk(g_mu);
  for (const auto& u : g_fds) {
    if (u.fd == fd) {
      if (out) *out = u;
      return true;
    }
  }
  return false;
}

void upsert_fd_entry(const UtunFd& u) {
  std::lock_guard<std::mutex> lk(g_mu);
  for (auto& e : g_fds) {
    if (e.fd == u.fd) {
      e = u;
      set_bit(u.fd, true);
      return;
    }
  }
  g_fds.push_back(u);
  set_bit(u.fd, true);
}

uint32_t query_linux_mtu(const char* name) {
  int s = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
  if (s < 0) return 1500;
  ifreq ifr{};
  snprintf(ifr.ifr_name, IFNAMSIZ, "%.*s", IFNAMSIZ - 1, name);
  uint32_t mtu = (ioctl(s, SIOCGIFMTU, &ifr) == 0 && ifr.ifr_mtu > 0)
                     ? static_cast<uint32_t>(ifr.ifr_mtu)
                     : 1500u;
  close(s);
  return mtu;
}

}  // namespace

PolicyConfig derive_policy(const char* scope) {
  const char* s = (scope && *scope) ? scope : "default";
  uint32_t h = 2166136261u;  // FNV-1a 32-bit
  for (const auto* p = reinterpret_cast<const unsigned char*>(s); *p; ++p) {
    h ^= *p;
    h *= 16777619u;
  }
  constexpr uint32_t kSpan = kRouteTableMax - kRouteTableMin + 1;
  PolicyConfig cfg{};
  cfg.route_table = kRouteTableMin + (h % kSpan);
  // Prefix "ID" (0x4944) keeps the mark non-zero and clearly scoped to iDroid guests.
  cfg.fwmark = 0x49440000u | (h & 0x0000fffeu) | 1u;
  return cfg;
}

PolicyConfig current_policy() {
  PolicyConfig cfg{};
  if (read_persisted_policy(&cfg)) return cfg;
  return derive_policy(path::shm_dir());
}

uint32_t active_socket_mark() {
  std::string rp = registry_path();
  if (rp.empty()) return 0;
  struct stat st{};
  // Never latch a permanent negative cache: another guest process may register a
  // tunnel at any time after this process started networking.
  if (stat(rp.c_str(), &st) != 0 || st.st_size == 0) return 0;
  if (load_owned_interfaces().empty()) return 0;
  PolicyConfig cfg{};
  if (read_persisted_policy(&cfg)) return cfg.fwmark;
  return derive_policy(path::shm_dir()).fwmark;
}

uint32_t desired_socket_mark(uint32_t active_mark, uint32_t bound_gidx, bool is_loopback) {
  if (!active_mark || is_loopback) return 0;
  if (bound_gidx == 0) return active_mark;
  if (bound_gidx >= kIfIndexBase) return active_mark;  // explicitly bound to a guest utun
  return 0;  // bound to physical/loopback interface (e.g. en0): use RT_TABLE_MAIN
}

size_t build_route_netlink4(uint8_t* buf, size_t cap, uint32_t host_ifindex, uint32_t table,
                            bool add, uint32_t dst_be, int prefix, uint32_t metric) {
  if (!buf || cap < 128 || host_ifindex == 0 || is_reserved_table(table) ||
      prefix < 0 || prefix > 32) {
    return 0;
  }
  memset(buf, 0, cap);
  auto* hdr = reinterpret_cast<nlmsghdr*>(buf);
  hdr->nlmsg_len = NLMSG_LENGTH(sizeof(rtmsg));
  hdr->nlmsg_type = add ? RTM_NEWROUTE : RTM_DELROUTE;
  hdr->nlmsg_flags = NLM_F_REQUEST | (add ? (NLM_F_CREATE | NLM_F_REPLACE) : 0);
  auto* rt = reinterpret_cast<rtmsg*>(NLMSG_DATA(hdr));
  rt->rtm_family = AF_INET;
  rt->rtm_dst_len = static_cast<uint8_t>(prefix);
  rt->rtm_table = table <= 255 ? static_cast<uint8_t>(table) : static_cast<uint8_t>(RT_TABLE_UNSPEC);
  rt->rtm_protocol = kGuestRouteProto;
  rt->rtm_scope = RT_SCOPE_LINK;
  rt->rtm_type = RTN_UNICAST;
  rtattr_add(hdr, cap, RTA_TABLE, &table, 4);
  if (prefix > 0) {
    uint32_t mask = prefix == 32 ? 0xffffffffu : htonl(~((1u << (32 - prefix)) - 1u));
    uint32_t masked = dst_be & mask;
    rtattr_add(hdr, cap, RTA_DST, &masked, 4);
  }
  rtattr_add(hdr, cap, RTA_OIF, &host_ifindex, 4);
  if (metric > 0) rtattr_add(hdr, cap, RTA_PRIORITY, &metric, 4);
  return hdr->nlmsg_len;
}

size_t build_route_netlink6(uint8_t* buf, size_t cap, uint32_t host_ifindex, uint32_t table,
                            bool add, const uint8_t dst[16], int prefix, uint32_t metric) {
  if (!buf || cap < 160 || host_ifindex == 0 || is_reserved_table(table) ||
      !dst || prefix < 0 || prefix > 128) {
    return 0;
  }
  memset(buf, 0, cap);
  auto* hdr = reinterpret_cast<nlmsghdr*>(buf);
  hdr->nlmsg_len = NLMSG_LENGTH(sizeof(rtmsg));
  hdr->nlmsg_type = add ? RTM_NEWROUTE : RTM_DELROUTE;
  hdr->nlmsg_flags = NLM_F_REQUEST | (add ? (NLM_F_CREATE | NLM_F_REPLACE) : 0);
  auto* rt = reinterpret_cast<rtmsg*>(NLMSG_DATA(hdr));
  rt->rtm_family = AF_INET6;
  rt->rtm_dst_len = static_cast<uint8_t>(prefix);
  rt->rtm_table = table <= 255 ? static_cast<uint8_t>(table) : static_cast<uint8_t>(RT_TABLE_UNSPEC);
  rt->rtm_protocol = kGuestRouteProto;
  rt->rtm_scope = RT_SCOPE_UNIVERSE;
  rt->rtm_type = RTN_UNICAST;
  rtattr_add(hdr, cap, RTA_TABLE, &table, 4);
  if (prefix > 0) {
    uint8_t masked[16];
    memcpy(masked, dst, 16);
    int full = prefix / 8, rem = prefix % 8;
    if (full < 16) {
      if (rem) masked[full] &= static_cast<uint8_t>(0xffu << (8 - rem));
      else masked[full] = 0;
      for (int i = full + 1; i < 16; ++i) masked[i] = 0;
    }
    rtattr_add(hdr, cap, RTA_DST, masked, 16);
  }
  rtattr_add(hdr, cap, RTA_OIF, &host_ifindex, 4);
  if (metric > 0) rtattr_add(hdr, cap, RTA_PRIORITY, &metric, 4);
  return hdr->nlmsg_len;
}

bool is_utun_fd(int fd) {
  return fd >= 0 && fd < kFdBits &&
         (g_fd_bits[fd >> 6].load(std::memory_order_acquire) & (1ull << (fd & 63))) != 0;
}

bool probe_inherited_fd(int fd) {
  if (fd < 0 || fd >= kFdBits) return false;
  if (is_utun_fd(fd)) return true;
  struct stat st{};
  if (fstat(fd, &st) != 0) return false;
  // Linux /dev/net/tun is misc char device 10:200.
  if (!S_ISCHR(st.st_mode) || major(st.st_rdev) != 10 || minor(st.st_rdev) != 200) return false;
  ifreq ifr{};
  if (ioctl(fd, TUNGETIFF, &ifr) != 0) return false;
  uint32_t unit = 0;
  if (!parse_utun_unit(ifr.ifr_name, &unit)) return false;
  uint32_t hidx = if_nametoindex(ifr.ifr_name);
  OwnedIf owned{};
  if (!is_owned_match(ifr.ifr_name, hidx, &owned)) return false;
  UtunFd u{};
  u.fd = fd;
  snprintf(u.name, sizeof(u.name), "%s", owned.name);
  u.unit = owned.unit;
  u.host_index = owned.host_index;
  u.guest_index = owned.guest_index;
  upsert_fd_entry(u);
  return true;
}

void on_fd_duplicated(int from, int to) {
  if (to < 0 || to >= kFdBits) return;
  UtunFd u{};
  if (is_utun_fd(from) && get_fd_entry(from, &u)) {
    u.fd = to;
    upsert_fd_entry(u);
  } else {
    probe_inherited_fd(to);
  }
}

void on_fd_closed(int fd) {
  if (!is_utun_fd(fd)) return;
  set_bit(fd, false);
  std::lock_guard<std::mutex> lk(g_mu);
  for (size_t i = 0; i < g_fds.size(); ++i) {
    if (g_fds[i].fd == fd) {
      g_fds.erase(g_fds.begin() + i);
      break;
    }
  }
}

void reap_closed() { cleanup_guest_policy_if_empty(); }

void before_fork() { g_mu.lock(); }
void after_fork(bool /*child*/) { g_mu.unlock(); }

Sys connect_fd(int fd, uint32_t sc_unit) {
  if (fd < 0 || fd >= kFdBits) return Sys::fail(d::EBADF_);
  if (registry_path().empty()) {
    ILOG(kMissing, "utun: no guest scope directory (shm_dir) for ownership registry");
    return Sys::fail(d::EPERM_);
  }

  // Serialize exclusive table/mark allocation, rule installation, tunnel creation,
  // ownership registration, and failure rollback under one cross-process lock.
  int lfd = open_lifecycle_lock();
  if (lfd < 0) {
    int e = errno;
    ILOG(kMissing, "utun: open lifecycle lock failed: %s", strerror(e));
    return Sys::fail(d::err(e));
  }

  PolicyConfig policy{};
  if (int ae = allocate_exclusive_policy_locked(&policy)) {
    close(lfd);
    ILOG(kMissing, "utun: failed to allocate exclusive policy table: %s", strerror(ae));
    return Sys::fail(d::err(ae));
  }
  if (int re = ensure_policy_rules(policy, true)) {
    cleanup_guest_policy_if_empty_locked();
    close(lfd);
    ILOG(kMissing, "utun: failed to install guest policy rule (mark=0x%x table=%u): %s",
         policy.fwmark, policy.route_table, strerror(re));
    return Sys::fail(d::err(re));
  }

  int tun = open("/dev/net/tun", O_RDWR | O_CLOEXEC);
  if (tun < 0 && errno == ENOENT) tun = open("/dev/tun", O_RDWR | O_CLOEXEC);
  if (tun < 0) {
    int e = errno;
    cleanup_guest_policy_if_empty_locked();
    close(lfd);
    ILOG(kMissing, "utun: open(/dev/net/tun) failed: %s", strerror(e));
    return Sys::fail(d::err(e));
  }

  ifreq ifr{};
  // IFF_TUN_EXCL prevents an explicit sc_unit from attaching to a pre-existing
  // persistent host TUN interface.
  ifr.ifr_flags = IFF_TUN | IFF_NO_PI | IFF_TUN_EXCL;
  if (sc_unit == 0) {
    strncpy(ifr.ifr_name, "utun%d", IFNAMSIZ - 1);
  } else {
    snprintf(ifr.ifr_name, IFNAMSIZ, "utun%u", sc_unit - 1);
  }
  if (ioctl(tun, TUNSETIFF, &ifr) < 0) {
    int e = errno;
    close(tun);
    cleanup_guest_policy_if_empty_locked();
    close(lfd);
    ILOG(kMissing, "utun: TUNSETIFF(%s) failed: %s", ifr.ifr_name, strerror(e));
    return Sys::fail(d::err(e));
  }

  uint32_t unit = 0;
  if (!parse_utun_unit(ifr.ifr_name, &unit)) {
    close(tun);
    cleanup_guest_policy_if_empty_locked();
    close(lfd);
    return Sys::fail(d::EINVAL_);
  }

  // Preserve O_NONBLOCK from the placeholder socketpair fd.
  int old_fl = fcntl(fd, F_GETFL);
  if (old_fl >= 0 && (old_fl & O_NONBLOCK)) {
    fcntl(tun, F_SETFL, O_RDWR | O_NONBLOCK);
  }

  UtunFd u{};
  u.fd = fd;
  snprintf(u.name, sizeof(u.name), "%.*s", IFNAMSIZ - 1, ifr.ifr_name);
  u.unit = unit;
  u.host_index = if_nametoindex(u.name);
  u.guest_index = kIfIndexBase + unit;
  if (u.host_index == 0 || !register_owned_interface(u)) {
    close(tun);
    cleanup_guest_policy_if_empty_locked();
    close(lfd);
    return Sys::fail(d::EIO_);
  }

  if (dup3(tun, fd, O_CLOEXEC) < 0) {
    int e = errno;
    close(tun);
    cleanup_guest_policy_if_empty_locked();
    close(lfd);
    return Sys::fail(d::err(e));
  }
  close(tun);
  close(lfd);

  upsert_fd_entry(u);
  ILOG(kTrap, "utun: created %s (fd=%d host_if=%u guest_if=%u table=%u mark=0x%x)",
       u.name, fd, u.host_index, u.guest_index, policy.route_table, policy.fwmark);
  return Sys::ok();
}

Sys readv_packet(int fd, const iovec* iov, int cnt, int flags) {
  if (cnt <= 0 || cnt > 1024) return Sys::fail(d::EINVAL_);
  constexpr size_t kMaxPkt = 65536;
  size_t total_cap = 0;
  for (int i = 0; i < cnt; ++i) {
    if (iov[i].iov_len) {
      uint64_t base = reinterpret_cast<uint64_t>(iov[i].iov_base);
      if (!vm::range_in_guest(base, iov[i].iov_len)) return Sys::fail(d::EFAULT_);
      size_t remain = (kMaxPkt + 4) - total_cap;
      total_cap += std::min(iov[i].iov_len, remain);
    }
  }
  if (total_cap < 4) return Sys::fail(d::EINVAL_);

  if (flags & MSG_DONTWAIT) {
    pollfd pfd{fd, POLLIN, 0};
    int pr = poll(&pfd, 1, 0);
    if (pr == 0) return Sys::fail(d::EAGAIN_);
  }

  size_t raw_cap = std::min(total_cap - 4, kMaxPkt);
  std::vector<uint8_t> raw(raw_cap);
  ssize_t r;
  {
    threads::BlockingGuard bg(!(flags & MSG_DONTWAIT) && threads::fd_may_block(fd));
    r = read(fd, raw.data(), raw.size());
  }
  if (r < 0) return Sys::fail(d::err(errno));
  if (r == 0) return Sys::ok(0);

  uint32_t af = htonl(2u);  // AF_INET
  uint8_t ver = raw[0] >> 4;
  if (ver == 6) af = htonl(30u);  // Darwin AF_INET6

  uint8_t hdr[4];
  memcpy(hdr, &af, 4);

  size_t total = static_cast<size_t>(r) + 4;
  size_t off = 0;
  for (int i = 0; i < cnt && off < total; ++i) {
    size_t len = iov[i].iov_len;
    if (!len) continue;
    uint64_t dst = reinterpret_cast<uint64_t>(iov[i].iov_base);
    memobj::prepare_write(dst, len);
    size_t take = std::min(len, total - off);
    size_t done = 0;
    if (off < 4) {
      size_t htake = std::min(take, 4 - off);
      if (!copy_out(dst, hdr + off, htake)) return Sys::fail(d::EFAULT_);
      done += htake;
      off += htake;
    }
    if (done < take) {
      size_t ptake = take - done;
      if (!copy_out(dst + done, raw.data() + (off - 4), ptake)) return Sys::fail(d::EFAULT_);
      off += ptake;
    }
  }
  return Sys::ok(static_cast<uint64_t>(off));
}

Sys read_packet(int fd, uint64_t user_buf, size_t len, int flags) {
  if (!len) return Sys::ok(0);
  if (!vm::range_in_guest(user_buf, len)) return Sys::fail(d::EFAULT_);
  iovec iov{reinterpret_cast<void*>(user_buf), len};
  return readv_packet(fd, &iov, 1, flags);
}

Sys writev_packet(int fd, const iovec* iov, int cnt, int /*flags*/) {
  if (cnt <= 0 || cnt > 1024) return Sys::fail(d::EINVAL_);
  constexpr size_t kMaxPkt = 65540;
  std::vector<uint8_t> flat;
  for (int i = 0; i < cnt; ++i) {
    if (iov[i].iov_len > kMaxPkt - flat.size()) return Sys::fail(d::err(EMSGSIZE));
    if (iov[i].iov_len) {
      uint64_t base = reinterpret_cast<uint64_t>(iov[i].iov_base);
      if (!vm::range_in_guest(base, iov[i].iov_len)) return Sys::fail(d::EFAULT_);
      size_t prev = flat.size();
      flat.resize(prev + iov[i].iov_len);
      if (!copy_in(flat.data() + prev, base, iov[i].iov_len)) return Sys::fail(d::EFAULT_);
    }
  }
  if (flat.size() <= 4) return Sys::fail(d::EINVAL_);
  ssize_t w = write(fd, flat.data() + 4, flat.size() - 4);
  if (w < 0) return Sys::fail(d::err(errno));
  return Sys::ok(static_cast<uint64_t>(w + 4));
}

Sys write_packet(int fd, uint64_t user_buf, size_t len, int flags) {
  if (len <= 4) return Sys::fail(d::EINVAL_);
  if (!vm::range_in_guest(user_buf, len)) return Sys::fail(d::EFAULT_);
  iovec iov{reinterpret_cast<void*>(user_buf), len};
  return writev_packet(fd, &iov, 1, flags);
}

bool handle_sockopt(int fd, int level, int opt, uint64_t optval, uint64_t optlen,
                    bool get, Sys* out) {
  if (!is_utun_fd(fd) && !probe_inherited_fd(fd)) return false;
  UtunFd u{};
  if (!get_fd_entry(fd, &u)) return false;

  auto reply = [&](const void* data, uint32_t len) -> bool {
    if (!optlen || !vm::range_in_guest(optlen, 4)) {
      *out = Sys::fail(d::EFAULT_);
      return true;
    }
    uint32_t cap = 0;
    if (!copy_in(&cap, optlen, 4)) {
      *out = Sys::fail(d::EFAULT_);
      return true;
    }
    uint32_t n = std::min(cap, len);
    if (optval && n && !copy_out(optval, data, n)) {
      *out = Sys::fail(d::EFAULT_);
      return true;
    }
    if (!copy_out(optlen, &n, 4)) {
      *out = Sys::fail(d::EFAULT_);
      return true;
    }
    *out = Sys::ok();
    return true;
  };

  if (level == 2) {  // SYSPROTO_CONTROL
    switch (opt) {
      case 1: {  // UTUN_OPT_FLAGS
        if (get) return reply(&u.flags, 4);
        if (optval && optlen >= 4) {
          if (!vm::range_in_guest(optval, 4)) { *out = Sys::fail(d::EFAULT_); return true; }
          uint32_t f = 0;
          if (!copy_in(&f, optval, 4)) { *out = Sys::fail(d::EFAULT_); return true; }
          u.flags = f;
          upsert_fd_entry(u);
        }
        *out = Sys::ok();
        return true;
      }
      case 2: {  // UTUN_OPT_IFNAME
        if (!get) { *out = Sys::fail(d::ENOPROTOOPT_); return true; }
        uint32_t nlen = static_cast<uint32_t>(strlen(u.name)) + 1;
        return reply(u.name, nlen);
      }
      case 3:   // UTUN_OPT_EXT_IFDATA_STATS
      case 4:   // UTUN_OPT_INC_IFDATA_STATS_IN
      case 5:   // UTUN_OPT_INC_IFDATA_STATS_OUT
      case 25:  // UTUN_OPT_MAX_PENDING_PACKETS
      {
        if (get) {
          uint32_t v = (opt == 25) ? 512u : 0u;
          return reply(&v, 4);
        }
        *out = Sys::ok();
        return true;
      }
      case 15: case 16: case 17: case 18: case 19:
      case 20: case 21: case 22: case 23:
        // Skywalk/nexus channel options: report ENOTSUP so NetworkExtension uses standard BSD utun fd I/O.
        *out = Sys::fail(d::ENOTSUP_);
        return true;
      default:
        if (get) { uint32_t z = 0; return reply(&z, 4); }
        *out = Sys::ok();
        return true;
    }
  }

  if (level == 0xffff) {  // SOL_SOCKET
    if (get) {
      switch (opt) {
        case 0x1008: { int32_t v = 2; return reply(&v, 4); }                    // SO_TYPE = SOCK_DGRAM
        case 0x1007: { int32_t v = 0; return reply(&v, 4); }                    // SO_ERROR = 0
        case 0x1001: case 0x1002: { int32_t v = 262144; return reply(&v, 4); }  // SO_SNDBUF / SO_RCVBUF
        default: { int32_t v = 0; return reply(&v, 4); }
      }
    }
    *out = Sys::ok();
    return true;
  }

  *out = Sys::ok();
  return true;
}

bool has_active_interface() {
  return !load_owned_interfaces().empty();
}

std::vector<IfInfo> list_interfaces() {
  std::vector<IfInfo> out;
  auto owned = load_owned_interfaces();
  if (owned.empty()) return out;

  ifaddrs* list = nullptr;
  if (getifaddrs(&list) != 0 || !list) return out;

  auto find_owned = [&](const char* name) -> const OwnedIf* {
    if (!name) return nullptr;
    for (const auto& o : owned) {
      if (strcmp(o.name, name) == 0) return &o;
    }
    return nullptr;
  };

  auto find_or_add = [&](const OwnedIf& o, unsigned int flags) -> IfInfo* {
    for (auto& it : out) {
      if (it.unit == o.unit && it.host_index == o.host_index) return &it;
    }
    IfInfo info{};
    info.name = o.name;
    info.unit = o.unit;
    info.host_index = o.host_index;
    info.guest_index = o.guest_index;
    info.flags = linux_flags_to_darwin(flags) | 0x10u;  // always IFF_POINTOPOINT
    info.mtu = query_linux_mtu(o.name);
    out.push_back(std::move(info));
    return &out.back();
  };

  for (auto* p = list; p; p = p->ifa_next) {
    const OwnedIf* o = find_owned(p->ifa_name);
    if (!o) continue;
    IfInfo* info = find_or_add(*o, p->ifa_flags);
    if (!info || !p->ifa_addr) continue;
    if (p->ifa_addr->sa_family == AF_INET && !info->has_ipv4) {
      info->has_ipv4 = true;
      info->ipv4 = reinterpret_cast<sockaddr_in*>(p->ifa_addr)->sin_addr.s_addr;
      info->mask = p->ifa_netmask
                       ? reinterpret_cast<sockaddr_in*>(p->ifa_netmask)->sin_addr.s_addr
                       : 0xffffffffu;
      info->dst = (p->ifa_dstaddr && p->ifa_dstaddr->sa_family == AF_INET)
                      ? reinterpret_cast<sockaddr_in*>(p->ifa_dstaddr)->sin_addr.s_addr
                      : info->ipv4;
    } else if (p->ifa_addr->sa_family == AF_INET6) {
      In6Addr v6{};
      memcpy(v6.addr, &reinterpret_cast<sockaddr_in6*>(p->ifa_addr)->sin6_addr, 16);
      if (p->ifa_netmask && p->ifa_netmask->sa_family == AF_INET6) {
        memcpy(v6.mask, &reinterpret_cast<sockaddr_in6*>(p->ifa_netmask)->sin6_addr, 16);
      } else {
        memset(v6.mask, 0xff, 16);
      }
      info->ipv6.push_back(v6);
    }
  }
  freeifaddrs(list);
  std::sort(out.begin(), out.end(), [](const IfInfo& a, const IfInfo& b) { return a.unit < b.unit; });
  return out;
}

bool lookup_by_name(const char* name, IfInfo* out) {
  uint32_t unit = 0;
  if (!parse_utun_unit(name, &unit)) return false;
  for (const auto& it : list_interfaces()) {
    if (it.unit == unit && it.name == name) {
      if (out) *out = it;
      return true;
    }
  }
  return false;
}

bool lookup_by_guest_index(uint32_t gidx, IfInfo* out) {
  if (gidx < kIfIndexBase) return false;
  for (const auto& it : list_interfaces()) {
    if (it.guest_index == gidx) {
      if (out) *out = it;
      return true;
    }
  }
  return false;
}

bool lookup_by_host_index(uint32_t hidx, IfInfo* out) {
  if (hidx == 0) return false;
  for (const auto& it : list_interfaces()) {
    if (it.host_index == hidx) {
      if (out) *out = it;
      return true;
    }
  }
  return false;
}

bool handle_ioctl(uint32_t cmd, uint64_t arg, Sys* out) {
  if ((cmd & 0xff00u) != ('i' << 8)) return false;
  if (!arg) return false;
  char name[16] = {};
  if (!copy_in(name, arg, sizeof name)) {
    *out = Sys::fail(d::EFAULT_);
    return true;
  }
  name[15] = 0;
  uint32_t unit = 0;
  if (!parse_utun_unit(name, &unit)) return false;

  // Strictly restrict ioctls to interfaces owned by this guest.
  IfInfo info{};
  if (!lookup_by_name(name, &info)) {
    *out = Sys::fail(d::ENXIO_);
    return true;
  }

  auto answer = [&](const auto& value) -> bool {
    *out = copy_out(arg + 16, &value, sizeof value) ? Sys::ok() : Sys::fail(d::EFAULT_);
    return true;
  };

  switch (cmd) {
    case 0xc0206911u:  // SIOCGIFFLAGS
      return answer(static_cast<int16_t>(info.flags));
    case 0x80206910u: {  // SIOCSIFFLAGS
      int16_t flags = 0;
      if (!copy_in(&flags, arg + 16, 2)) { *out = Sys::fail(d::EFAULT_); return true; }
      int e = set_linux_link_up(info.name.c_str(), (flags & 0x1) != 0);
      *out = e ? Sys::fail(d::err(e)) : Sys::ok();
      return true;
    }
    case 0xc0206933u:  // SIOCGIFMTU
      return answer(static_cast<int32_t>(info.mtu));
    case 0x80206934u: {  // SIOCSIFMTU
      int32_t mtu = 0;
      if (!copy_in(&mtu, arg + 16, 4)) { *out = Sys::fail(d::EFAULT_); return true; }
      int s = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
      if (s < 0) { *out = Sys::fail(d::err(errno)); return true; }
      ifreq ifr{};
      strncpy(ifr.ifr_name, info.name.c_str(), IFNAMSIZ - 1);
      ifr.ifr_mtu = mtu;
      int e = ioctl(s, SIOCSIFMTU, &ifr) < 0 ? errno : 0;
      close(s);
      *out = e ? Sys::fail(d::err(e)) : Sys::ok();
      return true;
    }
    case 0xc0206944u: {  // SIOCGIFDEVMTU
      int32_t devmtu[] = {static_cast<int32_t>(info.mtu), 68, 16384};
      return answer(devmtu);
    }
    case 0xc0206921u:  // SIOCGIFADDR
    case 0xc0206922u:  // SIOCGIFDSTADDR
    case 0xc0206925u: {  // SIOCGIFNETMASK
      if (!info.has_ipv4) { *out = Sys::fail(d::EADDRNOTAVAIL_); return true; }
      uint8_t sa[16];
      uint32_t v = cmd == 0xc0206925u ? info.mask : (cmd == 0xc0206922u ? info.dst : info.ipv4);
      put_sin(sa, v);
      return answer(sa);
    }
    case 0x8040691au: {  // SIOCAIFADDR (struct ifaliasreq, 64B)
      uint8_t req[64];
      if (!copy_in(req, arg, sizeof req)) { *out = Sys::fail(d::EFAULT_); return true; }
      uint32_t ip = 0, dst = 0, mask = 0;
      if (req[17] == 2) memcpy(&ip, req + 20, 4);
      if (req[33] == 2) memcpy(&dst, req + 36, 4);
      if (req[49] == 2) memcpy(&mask, req + 52, 4);
      if (ip) {
        int prefix = mask ? mask_to_prefix4(mask) : 32;
        int e = linux_addr_op4(info.host_index, true, ip, dst, prefix);
        set_linux_link_up(info.name.c_str(), true);
        // Install connected prefix / peer routes in the guest policy table (not RT_TABLE_MAIN)
        // since linux_addr_op4 sets IFA_F_NOPREFIXROUTE.
        PolicyConfig policy = current_policy();
        if (!is_reserved_table(policy.route_table)) {
          if (prefix > 0 && prefix < 32) {
            (void)linux_route_op4(info.host_index, policy.route_table, true, ip, prefix, 50);
          }
          if (dst && dst != ip) {
            (void)linux_route_op4(info.host_index, policy.route_table, true, dst, 32, 50);
          }
        }
        ILOG(kTrap, "utun: SIOCAIFADDR %s prefix=%d err=%d", info.name.c_str(), prefix, e);
        *out = (e && e != EEXIST) ? Sys::fail(d::err(e)) : Sys::ok();
      } else {
        *out = Sys::ok();
      }
      return true;
    }
    case 0x80206919u: {  // SIOCDIFADDR
      uint8_t req[32];
      if (!copy_in(req, arg, sizeof req)) { *out = Sys::fail(d::EFAULT_); return true; }
      uint32_t ip = 0;
      if (req[17] == 2) memcpy(&ip, req + 20, 4);
      if (ip) {
        int prefix = info.mask ? mask_to_prefix4(info.mask) : 32;
        PolicyConfig policy = current_policy();
        if (!is_reserved_table(policy.route_table)) {
          if (prefix > 0 && prefix < 32) {
            (void)linux_route_op4(info.host_index, policy.route_table, false, ip, prefix, 50);
          }
          if (info.dst && info.dst != ip) {
            (void)linux_route_op4(info.host_index, policy.route_table, false, info.dst, 32, 50);
          }
        }
        linux_addr_op4(info.host_index, false, ip, 0, prefix);
      }
      *out = Sys::ok();
      return true;
    }
    case 0x8080691au: {  // SIOCAIFADDR_IN6 (struct in6_aliasreq, 128B)
      uint8_t req[128];
      if (!copy_in(req, arg, sizeof req)) { *out = Sys::fail(d::EFAULT_); return true; }
      int prefix = req[73] == 30 ? mask_to_prefix6(req + 80) : 128;
      if (req[17] == 30) {
        int e = linux_addr_op6(info.host_index, true, req + 24, prefix);
        set_linux_link_up(info.name.c_str(), true);
        PolicyConfig policy = current_policy();
        if (!is_reserved_table(policy.route_table) && prefix > 0 && prefix < 128) {
          (void)linux_route_op6(info.host_index, policy.route_table, true, req + 24, prefix, 50);
        }
        *out = (e && e != EEXIST) ? Sys::fail(d::err(e)) : Sys::ok();
      } else {
        *out = Sys::ok();
      }
      return true;
    }
    case 0x80806919u: {  // SIOCDIFADDR_IN6
      uint8_t req[128];
      if (!copy_in(req, arg, sizeof req)) { *out = Sys::fail(d::EFAULT_); return true; }
      if (req[17] == 30) {
        PolicyConfig policy = current_policy();
        if (!is_reserved_table(policy.route_table)) {
          for (const auto& v6 : info.ipv6) {
            if (memcmp(v6.addr, req + 24, 16) == 0) {
              int p6 = mask_to_prefix6(v6.mask);
              if (p6 > 0 && p6 < 128) {
                (void)linux_route_op6(info.host_index, policy.route_table, false, v6.addr, p6, 50);
              }
            }
          }
        }
        linux_addr_op6(info.host_index, false, req + 24, 128);
      }
      *out = Sys::ok();
      return true;
    }
    case 0xc030694cu: {  // SIOCGIFINFO_IN6
      struct NdInfo {
        uint32_t linkmtu, maxmtu, basereachable, reachable, retrans, flags;
        int32_t recalc;
        uint8_t hop_limit, received_ra, collisions, pad;
      };
      return answer(NdInfo{info.mtu, info.mtu, 30000, 30000, 1000, 1, 0, 64, 0, 0, 0});
    }
    case 0xc1206949u: return answer(int32_t{0});      // SIOCGIFAFLAG_IN6
    case 0xc020695bu:                                  // SIOCGIFCAP
    case 0xc020698eu: return answer(uint64_t{0});      // SIOCGIFEFLAGS
    case 0xc020698au: return answer(int32_t{100});     // SIOCGIFLINKQUALITYMETRIC
    case 0xc02069d9u: return answer(uint64_t{1});      // SIOCGIFGENERATIONID
    case 0xc02069a0u: return answer(uint32_t{0});      // SIOCGIFEXPENSIVE
    case 0xc020699fu: {                                // SIOCGIFTYPE: IFT_OTHER=1, family=1, sub=0
      uint32_t kind[] = {1u, 1u, 0u};
      return answer(kind);
    }
    case 0xc0206950u:  // SIOCPROTOATTACH
    case 0xc0206926u:  // SIOCAUTOADDR
    case 0xc0206928u:  // SIOCARPIPLL
    case 0xc080696eu:  // SIOCPROTOATTACH_IN6_64
    case 0xc0806982u:  // SIOCLL_START_64
      *out = Sys::ok();
      return true;
    default:
      *out = Sys::fail(d::ENOTTY_);
      return true;
  }
}

int apply_route_message(const uint8_t* packet, size_t len) {
  if (len < 92) return 0;
  uint8_t rtm_type = packet[3];
  if (rtm_type != 1 && rtm_type != 2 && rtm_type != 3) return 0;  // RTM_ADD / RTM_DELETE / RTM_CHANGE
  bool add = (rtm_type == 1 || rtm_type == 3);

  uint16_t rtm_index = 0;
  int32_t addrs = 0;
  memcpy(&rtm_index, packet + 4, 2);
  memcpy(&addrs, packet + 12, 4);

  const uint8_t* sa_dst = nullptr;
  const uint8_t* sa_gw = nullptr;
  const uint8_t* sa_mask = nullptr;
  const uint8_t* sa_ifp = nullptr;

  size_t off = 92;
  for (int bit = 0; bit < 8 && off < len; ++bit) {
    if ((addrs & (1 << bit)) == 0) continue;
    uint8_t slen = packet[off];
    size_t step = slen ? ((static_cast<size_t>(slen) + 3u) & ~3u) : 4u;
    if (off + step > len) break;
    if (bit == 0) sa_dst = packet + off;
    else if (bit == 1) sa_gw = packet + off;
    else if (bit == 2) sa_mask = packet + off;
    else if (bit == 4) sa_ifp = packet + off;
    off += step;
  }

  // Resolve target utun interface from rtm_index, AF_LINK gateway, or RTA_IFP.
  // Distinguish "not a utun route" (ignore, return 0) from "unowned utun" (refuse, EPERM).
  IfInfo target{};
  bool found = false;
  bool mentions_utun = false;
  if (rtm_index >= kIfIndexBase) {
    mentions_utun = true;
    found = lookup_by_guest_index(rtm_index, &target);
  }
  auto check_sdl = [&](const uint8_t* sa) {
    if (found || !sa || sa[0] < 8 || sa[1] != 18) return;  // AF_LINK
    uint16_t idx = 0;
    memcpy(&idx, sa + 2, 2);
    if (idx >= kIfIndexBase) {
      mentions_utun = true;
      if (lookup_by_guest_index(idx, &target)) { found = true; return; }
    }
    uint8_t nlen = sa[5];
    if (nlen > 0 && nlen < 16 && 8 + nlen <= sa[0]) {
      char nm[16] = {};
      memcpy(nm, sa + 8, nlen);
      if (parse_utun_unit(nm, nullptr)) {
        mentions_utun = true;
        if (lookup_by_name(nm, &target)) found = true;
      }
    }
  };
  check_sdl(sa_gw);
  check_sdl(sa_ifp);
  if (!mentions_utun) return 0;
  if (!found || target.host_index == 0) return EPERM;
  if (!sa_dst || sa_dst[0] < 8) return 0;

  PolicyConfig policy = current_policy();
  if (is_reserved_table(policy.route_table)) return EPERM;

  if (sa_dst[1] == 2 && sa_dst[0] >= 8) {  // AF_INET
    uint32_t dst_be = 0;
    memcpy(&dst_be, sa_dst + 4, 4);
    int prefix = 32;
    if (sa_mask) {
      if (sa_mask[0] == 0) prefix = 0;
      else if (sa_mask[0] >= 8) {
        uint32_t mask_be = 0;
        memcpy(&mask_be, sa_mask + 4, 4);
        prefix = mask_to_prefix4(mask_be);
      } else {
        // Compact Darwin netmask sockaddr (trimmed trailing zero bytes).
        uint8_t full[8] = {};
        memcpy(full, sa_mask, std::min<size_t>(sa_mask[0], 8));
        uint32_t mask_be = 0;
        memcpy(&mask_be, full + 4, 4);
        prefix = mask_to_prefix4(mask_be);
      }
    }
    if (prefix == 0 && dst_be == 0) {
      // Split default route into 0.0.0.0/1 + 128.0.0.0/1 inside the guest's dedicated
      // routing table (never RT_TABLE_MAIN) so host traffic is completely unaffected.
      int e1 = linux_route_op4(target.host_index, policy.route_table, add, htonl(0x00000000u), 1, 50);
      int e2 = linux_route_op4(target.host_index, policy.route_table, add, htonl(0x80000000u), 1, 50);
      ILOG(kTrap, "utun: %s split-default IPv4 route via %s in table %u (e=%d,%d)",
           add ? "added" : "deleted", target.name.c_str(), policy.route_table, e1, e2);
      return e1 ? e1 : e2;
    }
    return linux_route_op4(target.host_index, policy.route_table, add, dst_be, prefix, 50);
  } else if (sa_dst[1] == 30 && sa_dst[0] >= 24) {  // Darwin AF_INET6
    uint8_t dst6[16];
    memcpy(dst6, sa_dst + 8, 16);
    int prefix = 128;
    if (sa_mask) {
      if (sa_mask[0] == 0) prefix = 0;
      else {
        uint8_t full[24] = {};
        memcpy(full, sa_mask, std::min<size_t>(sa_mask[0], 24));
        prefix = mask_to_prefix6(full + 8);
      }
    }
    if (prefix == 0) {
      uint8_t lo6[16] = {}, hi6[16] = {};
      hi6[0] = 0x80;
      int e1 = linux_route_op6(target.host_index, policy.route_table, add, lo6, 1, 50);
      int e2 = linux_route_op6(target.host_index, policy.route_table, add, hi6, 1, 50);
      return e1 ? e1 : e2;
    }
    return linux_route_op6(target.host_index, policy.route_table, add, dst6, prefix, 50);
  }
  return 0;
}

}  // namespace idroid::trap::utun
