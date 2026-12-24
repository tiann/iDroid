// SPDX-License-Identifier: GPL-3.0-or-later

// Host test of Darwin utun packet framing, error handling, ioctl dispatch, and route parsing.
//   scripts/test-host.sh
#include <arpa/inet.h>
#include <linux/rtnetlink.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <unistd.h>

#include <cerrno>
#include <cstdarg>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>

#include "../../kernel/darwin.h"
#include "../../kernel/path.h"
#include "../../kernel/trap.h"
#include "../../kernel/utun.h"
#include "../../kernel/vm.h"

static std::string g_test_shm_dir;

namespace idroid {
uint32_t g_log_mask = 0;
void logf(const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  vfprintf(stderr, fmt, ap);
  va_end(ap);
  fputc(10, stderr);
}
namespace path {
const char* shm_dir() { return g_test_shm_dir.c_str(); }
}  // namespace path
namespace memobj {
bool prepare_write(uint64_t, uint64_t) { return false; }
}  // namespace memobj
namespace threads {
bool fd_may_block(int) { return false; }
void note_blocking(bool) {}
}  // namespace threads
namespace trap {
bool copy_in(void* dst, uint64_t src, size_t n) {
  memcpy(dst, reinterpret_cast<const void*>(src), n);
  return true;
}
bool copy_out(uint64_t dst, const void* src, size_t n) {
  memcpy(reinterpret_cast<void*>(dst), src, n);
  return true;
}
}  // namespace trap
}  // namespace idroid

using namespace idroid;
using namespace idroid::trap;

static int failures;

static void check(bool ok, const char* what) {
  printf("%s %s\n", ok ? "ok" : "FAIL", what);
  if (!ok) ++failures;
}

static uint8_t* map_guest_scratch(size_t size) {
  for (uint64_t off = 0x2000000ull; off < 0x40000000ull; off += 0x1000000ull) {
    uint64_t addr = vm::kGuestLo + off;
    void* p = mmap(reinterpret_cast<void*>(addr), size, PROT_READ | PROT_WRITE,
                   MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE, -1, 0);
    if (p != MAP_FAILED && reinterpret_cast<uint64_t>(p) == addr)
      return static_cast<uint8_t*>(p);
    if (p != MAP_FAILED) munmap(p, size);
  }
  return nullptr;
}

int main() {
  const char* tmp = getenv("TMPDIR");
  if (!tmp || !*tmp) tmp = access("/data/local/tmp", W_OK) == 0 ? "/data/local/tmp" : "/tmp";
  char tmpl[512];
  snprintf(tmpl, sizeof tmpl, "%s/idroid-utuntest-XXXXXX", tmp);
  char* td = mkdtemp(tmpl);
  if (!td) {
    perror("mkdtemp");
    return 1;
  }
  g_test_shm_dir = td;

  uint8_t* gmem = map_guest_scratch(65536);
  if (!gmem) {
    fprintf(stderr, "utuntest: failed to map guest scratch range\n");
    return 1;
  }
  auto G = [&](size_t off) -> uint64_t { return reinterpret_cast<uint64_t>(gmem + off); };

  int sp[2] = {-1, -1};
  if (socketpair(AF_UNIX, SOCK_DGRAM, 0, sp) != 0) {
    perror("socketpair");
    return 1;
  }

  // 1. write_packet strips the 4-byte Darwin AF header; read_packet prepends AF_INET (2).
  {
    uint8_t* guest_tx = gmem + 0;
    uint32_t af4 = htonl(2u);
    memcpy(guest_tx, &af4, 4);
    guest_tx[4] = 0x45;  // IPv4 version=4, IHL=5
    guest_tx[5] = 0x00;
    for (size_t i = 6; i < 24; ++i) guest_tx[i] = static_cast<uint8_t>(i);

    Sys w = utun::write_packet(sp[0], G(0), 24);
    check(!w.err && w.v0 == 24, "write_packet returns total guest byte count");

    uint8_t raw[32] = {};
    ssize_t rn = recv(sp[1], raw, sizeof raw, MSG_DONTWAIT);
    check(rn == 20 && raw[0] == 0x45 && memcmp(raw, guest_tx + 4, 20) == 0,
          "write_packet strips 4-byte Darwin header for IFF_NO_PI tun fd");

    // Feed raw IPv4 packet back and read through read_packet.
    ssize_t sn = send(sp[1], raw, 20, 0);
    check(sn == 20, "peer sends raw IPv4 packet");

    uint8_t* guest_rx = gmem + 256;
    memset(guest_rx, 0, 32);
    Sys r = utun::read_packet(sp[0], G(256), 32);
    uint32_t got_af = 0;
    memcpy(&got_af, guest_rx, 4);
    check(!r.err && r.v0 == 24 && ntohl(got_af) == 2u &&
              memcmp(guest_rx + 4, raw, 20) == 0,
          "read_packet prepends big-endian Darwin AF_INET header");
  }

  // 2. IPv6 packet across split iovecs (header split 2+2 bytes) translates to Darwin AF_INET6 (30).
  {
    uint8_t* raw6 = gmem + 512;
    memset(raw6, 0, 40);
    raw6[0] = 0x60;  // IPv6 version=6
    for (size_t i = 1; i < 40; ++i) raw6[i] = static_cast<uint8_t>(0x80 + i);
    check(send(sp[1], raw6, 40, 0) == 40, "peer sends raw IPv6 packet");

    uint8_t* part1 = gmem + 1024;
    uint8_t* part2 = gmem + 1040;
    memset(part1, 0, 2);
    memset(part2, 0, 64);
    iovec iov[2] = {{part1, 2}, {part2, 64}};
    Sys r = utun::readv_packet(sp[0], iov, 2);
    uint8_t hdr[4] = {part1[0], part1[1], part2[0], part2[1]};
    uint32_t got_af = 0;
    memcpy(&got_af, hdr, 4);
    check(!r.err && r.v0 == 44 && ntohl(got_af) == 30u &&
              memcmp(part2 + 2, raw6, 40) == 0,
          "readv_packet prepends Darwin AF_INET6 (30) across split iovecs");

    // Write back with split iovecs (2 bytes + 2 bytes + payload).
    uint8_t* hdr_hi = gmem + 1280;
    uint8_t* hdr_lo = gmem + 1296;
    hdr_hi[0] = hdr[0];
    hdr_hi[1] = hdr[1];
    hdr_lo[0] = hdr[2];
    hdr_lo[1] = hdr[3];
    iovec wiov[3] = {{hdr_hi, 2}, {hdr_lo, 2}, {raw6, 40}};
    Sys w = utun::writev_packet(sp[0], wiov, 3);
    check(!w.err && w.v0 == 44, "writev_packet accepts split 4-byte header");
    uint8_t check_raw[64] = {};
    ssize_t rn = recv(sp[1], check_raw, sizeof check_raw, MSG_DONTWAIT);
    check(rn == 40 && memcmp(check_raw, raw6, 40) == 0,
          "writev_packet strips split header and delivers raw IPv6 payload");
  }

  // 3. Error handling: short buffers, out-of-guest pointers, MSG_DONTWAIT on empty fd, invalid connect fd.
  {
    Sys w4 = utun::write_packet(sp[0], G(0), 4);
    check(w4.err == darwin::EINVAL_, "write_packet rejects 4-byte header-only buffer");

    uint8_t host_stack_buf[32] = {};
    Sys w_bad = utun::write_packet(sp[0], reinterpret_cast<uint64_t>(host_stack_buf), 16);
    check(w_bad.err == darwin::EFAULT_, "write_packet rejects non-guest address with EFAULT");

    Sys r3 = utun::read_packet(sp[0], G(0), 3);
    check(r3.err == darwin::EINVAL_, "read_packet rejects <4-byte buffer");

    Sys r_nb = utun::read_packet(sp[0], G(2048), 32, MSG_DONTWAIT);
    check(r_nb.err == darwin::EAGAIN_, "read_packet(MSG_DONTWAIT) returns EAGAIN when empty");

    Sys bad_conn = utun::connect_fd(-1, 0);
    check(bad_conn.err == darwin::EBADF_, "connect_fd(-1) returns EBADF");
  }

  // 4. Non-tun fd probing, lifecycle hooks, ioctl passthrough/ENXIO, and route safety.
  {
    check(!utun::is_utun_fd(sp[0]) && !utun::probe_inherited_fd(sp[0]),
          "ordinary socket is not classified as utun fd");
    utun::before_fork();
    utun::after_fork(false);
    utun::on_fd_duplicated(sp[0], sp[1]);
    utun::on_fd_closed(sp[0]);
    check(!utun::is_utun_fd(sp[0]) && !utun::is_utun_fd(sp[1]),
          "fd lifecycle hooks ignore non-utun descriptors");

    char* ifr_en0 = reinterpret_cast<char*>(gmem + 3072);
    memset(ifr_en0, 0, 32);
    strcpy(ifr_en0, "en0");
    Sys io_res{};
    check(!utun::handle_ioctl(0xc0206911u, G(3072), &io_res),
          "handle_ioctl passes through non-utun interface names");

    char* ifr_missing = reinterpret_cast<char*>(gmem + 3136);
    memset(ifr_missing, 0, 32);
    strcpy(ifr_missing, "utun999");
    check(utun::handle_ioctl(0xc0206911u, G(3136), &io_res) &&
              io_res.err == darwin::ENXIO_,
          "handle_ioctl returns ENXIO for absent utun interface");

    // Truncated and non-utun PF_ROUTE packets must be ignored safely.
    uint8_t short_rt[16] = {};
    check(utun::apply_route_message(short_rt, sizeof short_rt) == 0,
          "apply_route_message ignores truncated route packets");
    uint8_t empty_rt[96] = {};
    empty_rt[3] = 1;  // RTM_ADD
    check(utun::apply_route_message(empty_rt, sizeof empty_rt) == 0,
          "apply_route_message ignores non-utun route packets");

    // A PF_ROUTE packet targeting an unowned utun guest index must be refused with EPERM.
    uint8_t unowned_rt[128] = {};
    uint16_t rt_len = sizeof unowned_rt;
    uint16_t unowned_idx = static_cast<uint16_t>(utun::kIfIndexBase);
    int32_t rta_dst = 1;
    memcpy(unowned_rt + 0, &rt_len, 2);
    unowned_rt[2] = 5;  // RTM_VERSION
    unowned_rt[3] = 1;  // RTM_ADD
    memcpy(unowned_rt + 4, &unowned_idx, 2);
    memcpy(unowned_rt + 12, &rta_dst, 4);
    unowned_rt[92] = 16;
    unowned_rt[93] = 2;  // AF_INET
    check(utun::apply_route_message(unowned_rt, sizeof unowned_rt) == EPERM,
          "apply_route_message refuses unowned utun index with EPERM");

    // Policy isolation: deterministic non-zero fwmark and dedicated non-main table.
    auto p1 = utun::derive_policy("/var/run/idroid-a");
    auto p2 = utun::derive_policy("/var/run/idroid-b");
    auto p1_again = utun::derive_policy("/var/run/idroid-a");
    check(p1.fwmark != 0 && p1.fwmark == p1_again.fwmark && p1.route_table == p1_again.route_table,
          "derive_policy is deterministic and non-zero");
    check(p1.route_table >= utun::kRouteTableMin && p1.route_table <= utun::kRouteTableMax &&
              p1.route_table != RT_TABLE_MAIN && p1.route_table != RT_TABLE_LOCAL &&
              p1.route_table != RT_TABLE_DEFAULT,
          "derive_policy selects a dedicated non-main routing table");
    check(p1.fwmark != p2.fwmark, "derive_policy produces distinct fwmarks for distinct scopes");

    // Socket mark selection keeps loopback and physical-interface-bound sockets unmarked.
    check(utun::desired_socket_mark(0, 0, false) == 0, "no mark when no guest utun is active");
    check(utun::desired_socket_mark(p1.fwmark, 0, false) == p1.fwmark,
          "unbound non-loopback socket receives guest fwmark");
    check(utun::desired_socket_mark(p1.fwmark, utun::kIfIndexBase, false) == p1.fwmark,
          "utun-bound socket receives guest fwmark");
    check(utun::desired_socket_mark(p1.fwmark, 4, false) == 0,
          "en0-bound socket clears fwmark to bypass guest table");
    check(utun::desired_socket_mark(p1.fwmark, 0, true) == 0,
          "loopback socket clears fwmark");

    // Route netlink builders must refuse reserved tables (0, default, main, local) and
    // encode the dedicated table in both rtmsg.rtm_table and RTA_TABLE.
    alignas(nlmsghdr) uint8_t nl4[256] = {};
    check(utun::build_route_netlink4(nl4, sizeof nl4, 7, RT_TABLE_MAIN, true, 0, 1, 50) == 0 &&
              utun::build_route_netlink4(nl4, sizeof nl4, 7, RT_TABLE_LOCAL, true, 0, 1, 50) == 0 &&
              utun::build_route_netlink4(nl4, sizeof nl4, 7, RT_TABLE_DEFAULT, true, 0, 1, 50) == 0 &&
              utun::build_route_netlink4(nl4, sizeof nl4, 7, 0, true, 0, 1, 50) == 0,
          "build_route_netlink4 refuses reserved Linux routing tables");
    uint32_t dst4 = htonl(0x80000001u);  // unmasked host bit should be cleared for /1
    size_t nl4_len = utun::build_route_netlink4(nl4, sizeof nl4, 7, p1.route_table, true, dst4, 1, 50);
    bool saw_tbl4 = false, saw_oif4 = false, saw_dst4 = false;
    if (nl4_len >= NLMSG_LENGTH(sizeof(rtmsg))) {
      auto* h4 = reinterpret_cast<nlmsghdr*>(nl4);
      auto* r4 = reinterpret_cast<rtmsg*>(NLMSG_DATA(h4));
      int alen = RTM_PAYLOAD(h4);
      for (auto* a = RTM_RTA(r4); RTA_OK(a, alen); a = RTA_NEXT(a, alen)) {
        if (a->rta_type == RTA_TABLE && RTA_PAYLOAD(a) == 4) {
          uint32_t tv = 0; memcpy(&tv, RTA_DATA(a), 4);
          saw_tbl4 = (tv == p1.route_table && r4->rtm_table == p1.route_table);
        } else if (a->rta_type == RTA_OIF && RTA_PAYLOAD(a) == 4) {
          uint32_t ov = 0; memcpy(&ov, RTA_DATA(a), 4);
          saw_oif4 = (ov == 7);
        } else if (a->rta_type == RTA_DST && RTA_PAYLOAD(a) == 4) {
          uint32_t dv = 0; memcpy(&dv, RTA_DATA(a), 4);
          saw_dst4 = (dv == htonl(0x80000000u));
        }
      }
    }
    check(nl4_len > 0 && saw_tbl4 && saw_oif4 && saw_dst4,
          "build_route_netlink4 targets dedicated table with masked RTA_DST and RTA_OIF");

    alignas(nlmsghdr) uint8_t nl6[256] = {};
    uint8_t dst6[16] = {};
    dst6[0] = 0x80; dst6[1] = 0xff;
    check(utun::build_route_netlink6(nl6, sizeof nl6, 9, RT_TABLE_MAIN, true, dst6, 1, 50) == 0,
          "build_route_netlink6 refuses RT_TABLE_MAIN");
    size_t nl6_len = utun::build_route_netlink6(nl6, sizeof nl6, 9, p1.route_table, true, dst6, 1, 50);
    bool saw_tbl6 = false, saw_dst6 = false;
    if (nl6_len >= NLMSG_LENGTH(sizeof(rtmsg))) {
      auto* h6 = reinterpret_cast<nlmsghdr*>(nl6);
      auto* r6 = reinterpret_cast<rtmsg*>(NLMSG_DATA(h6));
      int alen = RTM_PAYLOAD(h6);
      for (auto* a = RTM_RTA(r6); RTA_OK(a, alen); a = RTA_NEXT(a, alen)) {
        if (a->rta_type == RTA_TABLE && RTA_PAYLOAD(a) == 4) {
          uint32_t tv = 0; memcpy(&tv, RTA_DATA(a), 4);
          saw_tbl6 = (tv == p1.route_table && r6->rtm_table == p1.route_table);
        } else if (a->rta_type == RTA_DST && RTA_PAYLOAD(a) == 16) {
          auto* d6 = static_cast<const uint8_t*>(RTA_DATA(a));
          saw_dst6 = (d6[0] == 0x80 && d6[1] == 0x00);
        }
      }
    }
    check(nl6_len > 0 && saw_tbl6 && saw_dst6,
          "build_route_netlink6 targets dedicated table with masked IPv6 RTA_DST");

    // Stale/foreign registry entry whose host_index doesn't match live Linux must be invisible.
    std::string reg = g_test_shm_dir + "/utun-owned";
    if (FILE* rf = fopen(reg.c_str(), "w")) {
      fprintf(rf, "utun7 7 999999 %u\n", utun::kIfIndexBase + 7);
      fclose(rf);
    }
    utun::IfInfo info{};
    check(!utun::has_active_interface() && !utun::lookup_by_name("utun7", &info) &&
              utun::active_socket_mark() == 0,
          "ownership registry ignores entries whose live Linux ifindex does not match");
    unlink(reg.c_str());
  }

  close(sp[0]);
  close(sp[1]);
  munmap(gmem, 65536);
  rmdir(g_test_shm_dir.c_str());

  if (failures) {
    fprintf(stderr, "utuntest: %d failed\n", failures);
    return 1;
  }
  printf("utuntest: all ok\n");
  return 0;
}
