// SPDX-License-Identifier: GPL-3.0-or-later

// Synthetic route records; exercise the real production NET_RT_DUMP serializer.
#include <arpa/inet.h>
#include <cstddef>
#include <initializer_list>
#include <cstdio>
#include <cstring>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>
#include <vector>
#include "../../kernel/network_route.h"
#include "../../kernel/wifi.h"
#include "../../kernel/proc.h"
#include "../../kernel/trap.h"
namespace idroid::wifi {
CarPlayLink active;
CarPlayLink carplay_link() { return active; }
bool enabled() { return false; }
bool powered() { return false; }
bool associated() { return false; }
bool control_plane() { return false; }
}
namespace idroid::proc { int32_t self_pid() { return 1; } Transfers& transfers() { static Transfers value{}; return value; } }
namespace idroid::path { const char* root() { return "/"; } size_t root_len() { return 1; } }
namespace idroid::trap {
static NetworkRoute fixture;
NetworkRoute network_route() { return fixture; }
uint32_t net_guest_ifindex_to_host(uint32_t) { return 0; }
uint32_t net_host_ifindex_to_guest(uint32_t) { return 0; }
bool net_loopback(const sockaddr_storage&) { return false; }
bool copy_in(void* dst, uint64_t src, size_t n) { memcpy(dst, reinterpret_cast<void*>(src), n); return true; }
bool copy_out(uint64_t dst, const void* src, size_t n) { memcpy(reinterpret_cast<void*>(dst), src, n); return true; }
Sys net_mib(const int*, unsigned, uint64_t, uint64_t);
Sys net_route_write(int, uint64_t, size_t);
Sys net_route_write_buf(int, const void*, size_t);
}
int main() {
  using namespace idroid::trap;
  fixture.addr = 1; fixture.mask = 0xffffff; fixture.published = true; fixture.flags = 0x0864;
  const int name[] = {4,17,0,2,1,0};
  unsigned char bytes[512] = {};
  auto dump = [&] {
    uint64_t size = sizeof bytes;
    auto result = net_mib(name, 6, reinterpret_cast<uint64_t>(bytes), reinterpret_cast<uint64_t>(&size));
    return result.err ? UINT64_MAX : size;
  };
  if (!fixture.routed() || dump() != 0) {
    fprintf(stderr, "NET_RT_DUMP published nondefault omitted: FAILED\n"); return 1;
  }
  fixture.flags |= 1;
  if (!fixture.routed() || dump() != 144 || bytes[2] != 5 || bytes[3] != 4) return 2;
  fixture.addr = 0;
  if (fixture.routed() || dump() != 0) return 3;
  // CarPlay is an extra local address for the sender. Both copies of
  // getifaddrs see it, but NET_RT_DUMP and the default address stay intact.
  using idroid::wifi::active;
  active = {htonl(0xc0a80132), htonl(0xffffff00), htonl(0xc0a80116), 1};
  if (dump() != 0) return 4;
  fixture.addr = htonl(0x0a000002);
  if (dump() != 144) return 5;
  uint32_t addr, mask;
  if (!net_en0_ipv4(&addr, &mask) || addr != fixture.addr || mask != fixture.mask) return 6;
  for (int op : {3, 6}) {
    int list[] = {4, 17, 0, 2, op, 4};
    size_t first = (op == 3 ? 112 : 160) + 24;
    auto addresses = [&] {
      uint64_t size = sizeof bytes;
      auto r = net_mib(list, 6, reinterpret_cast<uint64_t>(bytes), reinterpret_cast<uint64_t>(&size));
      return r.err ? UINT64_MAX : size;
    };
    if (addresses() != first + 2 * 68 || memcmp(bytes + first + 40, &active.local, 4) ||
        memcmp(bytes + first + 24, &active.mask, 4) || memcmp(bytes + first + 108, &fixture.addr, 4)) return 7;
    uint32_t old = fixture.addr;
    fixture.addr = active.local;
    if (addresses() != first + 68) return 8;
    fixture.addr = old;
    active.mdns_responder = true;
    if (addresses() != first + 68 || memcmp(bytes + first + 40, &active.local, 4)) return 9;
    active.mdns_responder = false;
  }
  active = {};

  // PF_ROUTE RTM_GET_SILENT / RTM_GET resolution for Simulator Network.framework.
  {
    int rfd = socket(AF_UNIX, SOCK_DGRAM, 0);
    if (rfd < 0) return 9;
    sockaddr_un sun{};
    sun.sun_family = AF_UNIX;
    socklen_t slen = sizeof sun;
    if (bind(rfd, reinterpret_cast<sockaddr*>(&sun), offsetof(sockaddr_un, sun_path)) ||
        getsockname(rfd, reinterpret_cast<sockaddr*>(&sun), &slen) ||
        connect(rfd, reinterpret_cast<sockaddr*>(&sun), slen)) {
      close(rfd);
      return 10;
    }
    auto make_req = [](uint8_t rtm_type, uint16_t idx, int32_t flags, int32_t addrs, int32_t seq,
                       const uint8_t* dst, size_t dst_len) {
      std::vector<uint8_t> req(92 + dst_len + 20, 0);
      uint16_t len16 = static_cast<uint16_t>(req.size());
      memcpy(req.data() + 0, &len16, 2);
      req[2] = 5;
      req[3] = rtm_type;
      memcpy(req.data() + 4, &idx, 2);
      memcpy(req.data() + 8, &flags, 4);
      memcpy(req.data() + 12, &addrs, 4);
      memcpy(req.data() + 20, &seq, 4);
      memcpy(req.data() + 92, dst, dst_len);
      req[92 + dst_len + 0] = 20;
      req[92 + dst_len + 1] = 18;  // AF_LINK
      return req;
    };
    auto parse_ifp_index = [](const uint8_t* buf, ssize_t n, int32_t want_seq) -> int {
      if (n < 92 || buf[2] != 5 || buf[3] != 0x04) return -1;
      int32_t addrs = 0, pid = 0, seq = 0;
      memcpy(&addrs, buf + 12, 4);
      memcpy(&pid, buf + 16, 4);
      memcpy(&seq, buf + 20, 4);
      if (pid != 1 || seq != want_seq || (addrs & 0x10) == 0) return -2;
      size_t off = 92;
      for (int bit = 0; bit < 4; ++bit) {
        if ((addrs & (1 << bit)) == 0) continue;
        if (off >= static_cast<size_t>(n)) return -3;
        uint8_t sl = buf[off];
        off += sl ? ((sl + 3u) & ~3u) : 4u;
      }
      if (off + 4 > static_cast<size_t>(n) || buf[off + 1] != 18) return -4;
      uint16_t idx = 0;
      memcpy(&idx, buf + off + 2, 2);
      return idx;
    };

    fixture.addr = htonl(0x0a000002);
    fixture.mask = htonl(0xffffff00);
    fixture.gateway = htonl(0x0a000001);
    fixture.published = true;
    fixture.flags = 0x0865;

    // 1. Default IPv4 route via RTM_GET_SILENT -> RTM_GET with en0 (4)
    uint8_t dst4[16] = {};
    dst4[0] = 16;
    dst4[1] = 2;
    auto req = make_req(0x11, 0, 0x807, 0x11, 42, dst4, sizeof dst4);
    auto wr = net_route_write(rfd, reinterpret_cast<uint64_t>(req.data()), req.size());
    uint8_t rep[316] = {};
    ssize_t rn = recv(rfd, rep, sizeof rep, MSG_DONTWAIT);
    if (wr.err || wr.v0 != req.size() || parse_ifp_index(rep, rn, 42) != 4) {
      close(rfd);
      return 11;
    }

    // 2. IPv4 loopback 127.0.0.1 -> lo0 (1)
    uint32_t lo4 = htonl(0x7f000001);
    memcpy(dst4 + 4, &lo4, 4);
    req = make_req(0x11, 0, 0x807, 0x11, 43, dst4, sizeof dst4);
    wr = net_route_write(rfd, reinterpret_cast<uint64_t>(req.data()), req.size());
    rn = recv(rfd, rep, sizeof rep, MSG_DONTWAIT);
    if (wr.err || wr.v0 != req.size() || parse_ifp_index(rep, rn, 43) != 1) {
      close(rfd);
      return 12;
    }

    // 3. IPv6 loopback ::1 -> lo0 (1)
    uint8_t dst6[28] = {};
    dst6[0] = 28;
    dst6[1] = 30;
    dst6[23] = 1;
    req = make_req(0x11, 0, 0x807, 0x11, 44, dst6, sizeof dst6);
    wr = net_route_write(rfd, reinterpret_cast<uint64_t>(req.data()), req.size());
    rn = recv(rfd, rep, sizeof rep, MSG_DONTWAIT);
    if (wr.err || wr.v0 != req.size() || parse_ifp_index(rep, rn, 44) != 1) {
      close(rfd);
      return 13;
    }

    // 4. Scoped RTF_IFSCOPE index=1 for 0.0.0.0 -> lo0 (1)
    memset(dst4 + 4, 0, 4);
    req = make_req(0x11, 1, 0x01000807, 0x11, 45, dst4, sizeof dst4);
    wr = net_route_write(rfd, reinterpret_cast<uint64_t>(req.data()), req.size());
    rn = recv(rfd, rep, sizeof rep, MSG_DONTWAIT);
    if (wr.err || wr.v0 != req.size() || parse_ifp_index(rep, rn, 45) != 1) {
      close(rfd);
      return 14;
    }

    // 5. Offline -> ESRCH (3)
    fixture.addr = 0;
    req = make_req(0x11, 0, 0x807, 0x11, 46, dst4, sizeof dst4);
    wr = net_route_write(rfd, reinterpret_cast<uint64_t>(req.data()), req.size());
    if (wr.err != 3) {
      close(rfd);
      return 15;
    }

    // 6. Non-GET (RTM_ADD = 1) keeps RTF_DONE echo behavior
    req = make_req(0x01, 0, 0x1, 0x1, 47, dst4, sizeof dst4);
    wr = net_route_write(rfd, reinterpret_cast<uint64_t>(req.data()), req.size());
    rn = recv(rfd, rep, sizeof rep, MSG_DONTWAIT);
    if (wr.err || wr.v0 != req.size() || rn != static_cast<ssize_t>(req.size()) ||
        rep[3] != 0x01 || (rep[8] & 0x40) == 0) {
      close(rfd);
      return 16;
    }

    // 7. net_route_write_buf (used by writev/sendmsg) resolves RTM_GET_SILENT to en0 (4)
    fixture.addr = htonl(0x0a000002);
    memset(dst4 + 4, 0, 4);
    req = make_req(0x11, 0, 0x807, 0x11, 48, dst4, sizeof dst4);
    wr = net_route_write_buf(rfd, req.data(), req.size());
    rn = recv(rfd, rep, sizeof rep, MSG_DONTWAIT);
    if (wr.err || wr.v0 != req.size() || parse_ifp_index(rep, rn, 48) != 4) {
      close(rfd);
      return 17;
    }

    // 8. Header-only RTM_GET (rtm_addrs == 0, len == 92) keeps RTF_DONE echo behavior
    uint8_t bare[92] = {92, 0, 5, 4};
    wr = net_route_write(rfd, reinterpret_cast<uint64_t>(bare), sizeof bare);
    rn = recv(rfd, rep, sizeof rep, MSG_DONTWAIT);
    if (wr.err || wr.v0 != sizeof bare || rn != static_cast<ssize_t>(sizeof bare) ||
        rep[3] != 0x04 || (rep[8] & 0x40) == 0) {
      close(rfd);
      return 18;
    }

    // 9. On-link IPv4 destination (10.0.0.5 in 10.0.0.0/24) returns a direct connected route
    //    with RTA_DST=10.0.0.0, RTA_NETMASK=255.255.255.0, AF_LINK gateway, and RTF_GATEWAY clear,
    //    both with and without a default route; off-link destination without default returns ESRCH.
    auto check_v4_route = [&](const uint8_t* buf, ssize_t n, int32_t want_seq, bool want_gw,
                              uint32_t want_dst, uint32_t want_gw_ip, uint32_t want_mask) -> bool {
      if (parse_ifp_index(buf, n, want_seq) != 4) return false;
      int32_t flags = 0;
      memcpy(&flags, buf + 8, 4);
      if (static_cast<bool>(flags & 0x2) != want_gw) return false;
      const uint8_t* r_dst = buf + 92;
      if (r_dst[0] != 16 || r_dst[1] != 2) return false;
      uint32_t got_dst = 0;
      memcpy(&got_dst, r_dst + 4, 4);
      if (got_dst != want_dst) return false;
      const uint8_t* r_gw = r_dst + 16;
      size_t gw_len = 0;
      if (want_gw) {
        if (r_gw[0] != 16 || r_gw[1] != 2) return false;
        uint32_t got_gw = 0;
        memcpy(&got_gw, r_gw + 4, 4);
        if (got_gw != want_gw_ip) return false;
        gw_len = 16;
      } else {
        if (r_gw[0] != 20 || r_gw[1] != 18) return false;
        uint16_t sdl_idx = 0;
        memcpy(&sdl_idx, r_gw + 2, 2);
        if (sdl_idx != 4) return false;
        gw_len = 20;
      }
      const uint8_t* r_mask = r_gw + gw_len;
      if (r_mask[0] != 16 || r_mask[1] != 2) return false;
      uint32_t got_mask = 0;
      memcpy(&got_mask, r_mask + 4, 4);
      return got_mask == want_mask;
    };

    fixture.addr = htonl(0x0a000002);
    fixture.mask = htonl(0xffffff00);
    fixture.gateway = htonl(0x0a000001);
    fixture.published = true;
    fixture.flags = 0x0865;  // has_default = true

    uint32_t peer_onlink = htonl(0x0a000005);
    memcpy(dst4 + 4, &peer_onlink, 4);
    req = make_req(0x11, 0, 0x807, 0x11, 49, dst4, sizeof dst4);
    wr = net_route_write(rfd, reinterpret_cast<uint64_t>(req.data()), req.size());
    rn = recv(rfd, rep, sizeof rep, MSG_DONTWAIT);
    if (wr.err || !check_v4_route(rep, rn, 49, false, htonl(0x0a000000), 0, htonl(0xffffff00))) {
      close(rfd);
      return 19;
    }

    uint32_t peer_offlink = htonl(0x08080808);
    memcpy(dst4 + 4, &peer_offlink, 4);
    req = make_req(0x11, 0, 0x807, 0x11, 50, dst4, sizeof dst4);
    wr = net_route_write(rfd, reinterpret_cast<uint64_t>(req.data()), req.size());
    rn = recv(rfd, rep, sizeof rep, MSG_DONTWAIT);
    if (wr.err || !check_v4_route(rep, rn, 50, true, 0u, htonl(0x0a000001), 0u)) {
      close(rfd);
      return 20;
    }

    fixture.flags = 0x0864;  // has_default = false
    memcpy(dst4 + 4, &peer_onlink, 4);
    req = make_req(0x11, 0, 0x807, 0x11, 51, dst4, sizeof dst4);
    wr = net_route_write(rfd, reinterpret_cast<uint64_t>(req.data()), req.size());
    rn = recv(rfd, rep, sizeof rep, MSG_DONTWAIT);
    if (wr.err || !check_v4_route(rep, rn, 51, false, htonl(0x0a000000), 0, htonl(0xffffff00))) {
      close(rfd);
      return 21;
    }
    memcpy(dst4 + 4, &peer_offlink, 4);
    req = make_req(0x11, 0, 0x807, 0x11, 52, dst4, sizeof dst4);
    wr = net_route_write(rfd, reinterpret_cast<uint64_t>(req.data()), req.size());
    if (wr.err != 3) {
      close(rfd);
      return 22;
    }
    close(rfd);
  }
  puts("route interface replay: default and scoped addresses ok");
}
