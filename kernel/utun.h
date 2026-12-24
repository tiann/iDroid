// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <cstddef>
#include <cstdint>
#include <string>
#include <sys/uio.h>
#include <vector>

#include "trap.h"

namespace idroid::trap::utun {

// Darwin kernel control ID for com.apple.net.utun_control (CTLIOCGINFO).
constexpr uint32_t kCtlId = 3;
// Guest interface index range for utun0, utun1, ... (lo0=1, en0=4).
constexpr uint32_t kIfIndexBase = 10;
// Dedicated Linux policy-routing table range for guest utun routes (never RT_TABLE_MAIN=254).
constexpr uint32_t kRouteTableMin = 200;
constexpr uint32_t kRouteTableMax = 250;
// Dedicated Linux rtm_protocol tag marking routes created by this module so cleanup
// never removes routes installed by administrators or other services.
constexpr uint8_t kGuestRouteProto = 199;
// Priority for the guest FRA_FWMARK -> guest table rule (after local=0, before main=32766).
constexpr uint32_t kRulePriority = 10000;

struct PolicyConfig {
  uint32_t fwmark = 0;       // Non-zero Linux SO_MARK isolating this guest's sockets.
  uint32_t route_table = 0;  // Dedicated Linux routing table in [kRouteTableMin, kRouteTableMax].
};

struct In6Addr {
  uint8_t addr[16] = {};
  uint8_t mask[16] = {};
};

struct IfInfo {
  std::string name;
  uint32_t unit = 0;
  uint32_t guest_index = 0;
  uint32_t host_index = 0;
  uint32_t flags = 0;  // Darwin IFF_* flags
  uint32_t mtu = 1500;
  uint32_t ipv4 = 0;   // network byte order
  uint32_t mask = 0;   // network byte order
  uint32_t dst = 0;    // network byte order
  bool has_ipv4 = false;
  std::vector<In6Addr> ipv6;
};

// Fast O(1) per-process check whether fd is an active utun (/dev/net/tun) descriptor.
bool is_utun_fd(int fd);

// Probe a newly inherited/received fd (dup, fileport_makefd, SCM_RIGHTS) and register
// it as a utun fd only if it refers to a Linux /dev/net/tun device owned by this guest.
bool probe_inherited_fd(int fd);

void on_fd_duplicated(int from, int to);
void on_fd_closed(int fd);
void reap_closed();
void before_fork();
void after_fork(bool child);

// Open Linux /dev/net/tun, install guest-isolated policy routing (fwmark -> dedicated table),
// attach utun<unit>, record guest ownership, and replace the placeholder fd via dup3.
// Darwin sockaddr_ctl.sc_unit: 0 = auto-assign, >0 = request utun(sc_unit - 1).
Sys connect_fd(int fd, uint32_t sc_unit);

// Packet I/O translating 4-byte Darwin big-endian AF_INET/AF_INET6 header <-> Linux IFF_NO_PI.
Sys read_packet(int fd, uint64_t user_buf, size_t len, int flags = 0);
Sys readv_packet(int fd, const iovec* iov, int cnt, int flags = 0);
Sys write_packet(int fd, uint64_t user_buf, size_t len, int flags = 0);
Sys writev_packet(int fd, const iovec* iov, int cnt, int flags = 0);

// SYSPROTO_CONTROL (UTUN_OPT_*) and SOL_SOCKET options on a utun fd.
bool handle_sockopt(int fd, int level, int opt, uint64_t optval, uint64_t optlen,
                    bool get, Sys* out);

// Cross-process queries restricted strictly to utun* interfaces owned by this guest.
bool has_active_interface();
std::vector<IfInfo> list_interfaces();
bool lookup_by_name(const char* name, IfInfo* out);
bool lookup_by_guest_index(uint32_t gidx, IfInfo* out);
bool lookup_by_host_index(uint32_t hidx, IfInfo* out);

// Guest policy-routing isolation helpers:
// Returns the active guest SO_MARK when this guest owns at least one live utun interface,
// or 0 when no guest tunnel is active. Always checks the shared registry so processes that
// started networking before a VPN connected immediately pick up the mark.
uint32_t active_socket_mark();
// Returns the currently reserved (fwmark, route_table) for this guest if persisted, or zeroed.
PolicyConfig current_policy();
// Computes the Linux SO_MARK to apply to a guest socket: returns active_mark for unbound or
// utun-bound non-loopback sockets, and 0 for loopback or physical-interface-bound sockets
// (so VPN outbound sockets bound to en0 bypass the guest table and use RT_TABLE_MAIN).
uint32_t desired_socket_mark(uint32_t active_mark, uint32_t bound_gidx, bool is_loopback);
// Deterministic per-guest policy config derived from a guest scope path (e.g. path::shm_dir()).
PolicyConfig derive_policy(const char* scope);
// Builds an AF_INET / AF_INET6 RTM_NEWROUTE or RTM_DELROUTE netlink message targeting `table`
// (never RT_TABLE_MAIN). Returns message length in bytes, or 0 on invalid arguments.
size_t build_route_netlink4(uint8_t* buf, size_t cap, uint32_t host_ifindex, uint32_t table,
                            bool add, uint32_t dst_be, int prefix, uint32_t metric);
size_t build_route_netlink6(uint8_t* buf, size_t cap, uint32_t host_ifindex, uint32_t table,
                            bool add, const uint8_t dst[16], int prefix, uint32_t metric);

// Darwin SIOC* ioctl handler restricted to utun* interfaces owned by this guest.
bool handle_ioctl(uint32_t cmd, uint64_t arg, Sys* out);

// Apply Darwin PF_ROUTE RTM_ADD/RTM_DELETE/RTM_CHANGE targeting a guest-owned utun* interface
// into the guest's dedicated Linux routing table (leaving RT_TABLE_MAIN untouched).
// Returns 0 for success or non-utun routes, or a positive Linux errno (e.g. EPERM for an
// unowned utun interface or netlink failure).
int apply_route_message(const uint8_t* packet, size_t len);

}  // namespace idroid::trap::utun
