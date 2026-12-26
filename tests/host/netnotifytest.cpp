// SPDX-License-Identifier: GPL-3.0-or-later

// A guest that keeps a PF_ROUTE socket open must be told when the interface
// state or the default route changes. configd, SCNetworkReachability and
// nw_path_monitor subscribe once and then wait for RTM_IFINFO; if no message
// ever arrives they keep the answer they got at subscription time, and an app
// that started before the route was published stays "not connected" until it
// is relaunched (#210).
//
// This exercises the notification path itself: a route socket is opened the
// way the guest opens one, a route change is reported, and the message the
// guest reads back must be one RTM_IFINFO for en0 carrying the interface flags.
#include <arpa/inet.h>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <poll.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>

#include "../../kernel/network_route.h"
#include "../../kernel/proc.h"
#include "../../kernel/trap.h"
#include "../../kernel/wifi.h"

namespace idroid::wifi {
CarPlayLink active;
CarPlayLink carplay_link() { return active; }
bool enabled() { return false; }
bool powered() { return false; }
bool associated() { return false; }
bool control_plane() { return false; }
}  // namespace idroid::wifi
namespace idroid::proc {
int32_t self_pid() { return 1; }
Transfers& transfers() {
  static Transfers value{};
  return value;
}
}  // namespace idroid::proc
namespace idroid::path {
const char* root() { return "/"; }
size_t root_len() { return 1; }
}  // namespace idroid::path
namespace idroid::trap {
// The kernel identifies a socket by the metadata every alias shares; in this harness the
// socket's inode stands in for it.
int64_t net_route_socket_id(int fd) {
  struct stat st {};
  if (fstat(fd, &st)) return 0;
  return static_cast<int64_t>(st.st_ino);
}
static NetworkRoute fixture;
NetworkRoute network_route() { return fixture; }
uint32_t net_guest_ifindex_to_host(uint32_t) { return 0; }
uint32_t net_host_ifindex_to_guest(uint32_t) { return 0; }
bool net_loopback(const sockaddr_storage&) { return false; }
bool copy_in(void* dst, uint64_t src, size_t n) {
  memcpy(dst, reinterpret_cast<void*>(src), n);
  return true;
}
bool copy_out(uint64_t dst, const void* src, size_t n) {
  memcpy(reinterpret_cast<void*>(dst), src, n);
  return true;
}
Sys net_mib(const int*, unsigned, uint64_t, uint64_t);
void route_socket_opened(int fd);
void route_socket_duplicated(int from, int to);
void route_socket_closed(int64_t id);
int64_t net_route_socket_id(int fd);
bool net_route_fd(int) { return true; }  // the test socket is the one registered
void net_route_changed(const NetworkRoute& route);
}  // namespace idroid::trap

namespace {
// The descriptor the kernel holds for a socket of its own: the only other one in this
// process that refers to the same socket.
int kernel_duplicate(int socket_fd) {
  struct stat mine {};
  if (fstat(socket_fd, &mine)) return -1;
  for (int fd = 900; fd < 1024; ++fd) {
    if (fd == socket_fd) continue;
    struct stat st {};
    if (fstat(fd, &st)) continue;
    if (st.st_dev == mine.st_dev && st.st_ino == mine.st_ino) return fd;
  }
  return -1;
}

// Read one message from the guest's route socket, waiting a little for it.
ssize_t receive(int fd, unsigned char* out, size_t cap) {
  pollfd p{fd, POLLIN, 0};
  if (poll(&p, 1, 200) <= 0) return -1;
  return recv(fd, out, cap, MSG_DONTWAIT);
}
}  // namespace

int main() {
  using namespace idroid::trap;

  // The guest's socket: a PF_ROUTE raw socket, opened through the kernel's own
  // path so the notification registry is populated the way production does it.
  const int fd = socket(AF_UNIX, SOCK_DGRAM, 0);
  if (fd < 0) {
    fprintf(stderr, "cannot open the test socket\n");
    return 1;
  }
  sockaddr_un name{};
  name.sun_family = AF_UNIX;
  sockaddr* addr = reinterpret_cast<sockaddr*>(&name);
  socklen_t len = sizeof name;
  if (bind(fd, addr, offsetof(sockaddr_un, sun_path)) || getsockname(fd, addr, &len) ||
      connect(fd, addr, len)) {
    fprintf(stderr, "cannot bind the test socket\n");
    return 1;
  }
  route_socket_opened(fd);

  unsigned char message[512];
  if (receive(fd, message, sizeof message) >= 0) {
    fprintf(stderr, "a message arrived before any route change\n");
    return 2;
  }

  // The route comes up: the guest must hear about it.
  fixture.addr = htonl(0xc0a80132);
  fixture.mask = htonl(0xffffff00);
  fixture.gateway = htonl(0xc0a80101);
  fixture.flags = 1;
  fixture.published = true;  // NetworkLink published this route, as on a device
  net_route_changed(fixture);

  const ssize_t n = receive(fd, message, sizeof message);
  if (n < 136) {
    fprintf(stderr, "no RTM_IFINFO after the route came up (read %zd)\n", n);
    return 3;
  }
  if (message[2] != 5 || message[3] != 0x0e) {
    fprintf(stderr, "not an RTM_IFINFO: version %u type %u\n", message[2], message[3]);
    return 4;
  }
  uint16_t index = 0;
  memcpy(&index, message + 12, 2);
  if (index != 4) {
    fprintf(stderr, "RTM_IFINFO names interface %u, expected en0 (4)\n", index);
    return 5;
  }
  int32_t flags = 0;
  memcpy(&flags, message + 8, 4);
  if (!(flags & 0x1) || !(flags & 0x40)) {  // IFF_UP, IFF_RUNNING
    fprintf(stderr, "interface flags %#x do not say up and running\n", flags);
    return 6;
  }

  // The same route again is not a change: no message.
  net_route_changed(fixture);
  if (receive(fd, message, sizeof message) >= 0) {
    fprintf(stderr, "a second message arrived for an unchanged route\n");
    return 7;
  }

  // The route goes away: the guest must hear that too, with the interface down.
  fixture.addr = 0;
  fixture.mask = 0;
  fixture.gateway = 0;
  fixture.flags = 0;
  net_route_changed(fixture);
  const ssize_t down = receive(fd, message, sizeof message);
  if (down < 136) {
    fprintf(stderr, "no RTM_IFINFO after the route went away\n");
    return 8;
  }
  memcpy(&flags, message + 8, 4);
  if (flags & 0x1) {
    fprintf(stderr, "interface still says up (%#x) after the route went away\n", flags);
    return 9;
  }

  // The subscription belongs to the socket, not to the number that opened it: a
  // guest that duplicates the socket and closes the original keeps receiving.
  const int dup_fd = dup(fd);
  if (dup_fd < 0) {
    fprintf(stderr, "cannot duplicate the test socket\n");
    return 10;
  }
  route_socket_duplicated(fd, dup_fd);
  route_socket_closed(net_route_socket_id(fd));
  close(fd);
  fixture.addr = htonl(0xc0a80132);
  fixture.mask = htonl(0xffffff00);
  fixture.gateway = htonl(0xc0a80101);
  fixture.flags = 1;
  net_route_changed(fixture);
  if (receive(dup_fd, message, sizeof message) < 136) {
    fprintf(stderr, "the duplicate lost the subscription when the original closed\n");
    return 11;
  }

  // The kernel's own duplicate can be taken by a guest dup2. The notification must not
  // reach the file that took the number, and the entry must go.
  const int second = socket(AF_UNIX, SOCK_DGRAM, 0);
  if (second < 0) return 12;
  sockaddr_un name2{};
  name2.sun_family = AF_UNIX;
  sockaddr* addr2 = reinterpret_cast<sockaddr*>(&name2);
  socklen_t len2 = sizeof name2;
  if (bind(second, addr2, offsetof(sockaddr_un, sun_path)) || getsockname(second, addr2, &len2) ||
      connect(second, addr2, len2)) {
    fprintf(stderr, "cannot bind the second test socket\n");
    return 13;
  }
  route_socket_opened(second);
  const int held = kernel_duplicate(second);
  if (held < 0) {
    fprintf(stderr, "the kernel holds no duplicate of the route socket\n");
    return 14;
  }
  // A datagram socket pair, so a message wrongly sent to the number is observable on the
  // other end rather than swallowed the way /dev/null would.
  int pair[2] = {-1, -1};
  if (socketpair(AF_UNIX, SOCK_DGRAM, 0, pair)) {
    fprintf(stderr, "cannot make the replacement socket\n");
    return 15;
  }
  const int replacement = pair[0];
  if (dup2(replacement, held) != held) {
    fprintf(stderr, "cannot replace the kernel's duplicate\n");
    return 15;
  }
  fixture.addr = htonl(0xc0a80133);
  fixture.mask = htonl(0xffffff00);
  fixture.gateway = htonl(0xc0a80101);
  fixture.flags = 1;
  net_route_changed(fixture);
  if (receive(second, message, sizeof message) >= 0) {
    fprintf(stderr, "the replacement file received a route notification\n");
    return 16;
  }
  // The replacement is the guest's file: it must still be open and hold no message.
  unsigned char replacement_data[64];
  // The number the kernel held, now the guest's socket: it must still be that socket.
  struct stat held_st {}, replacement_st {};
  if (fstat(held, &held_st) || fstat(replacement, &replacement_st) ||
      held_st.st_dev != replacement_st.st_dev || held_st.st_ino != replacement_st.st_ino) {
    fprintf(stderr, "the kernel closed or replaced the file that took its number\n");
    return 20;
  }
  pollfd arrived{pair[1], POLLIN, 0};
  if (poll(&arrived, 1, 0) > 0 &&
      recv(pair[1], replacement_data, sizeof replacement_data, MSG_DONTWAIT) > 0) {
    fprintf(stderr, "the socket that took the kernel's number received the message\n");
    return 22;
  }
  // And the entry is gone: another change sends nothing either.
  fixture.addr = htonl(0xc0a80134);
  net_route_changed(fixture);
  if (receive(second, message, sizeof message) >= 0) {
    fprintf(stderr, "a dropped subscription still receives notifications\n");
    return 21;
  }

  // The last subscriber takes the baseline with it: a later first subscriber takes the
  // state it finds, not the one the first one left.
  route_socket_closed(net_route_socket_id(dup_fd));
  close(dup_fd);
  route_socket_closed(net_route_socket_id(second));
  close(second);
  fixture.addr = 0;
  fixture.mask = 0;
  fixture.gateway = 0;
  fixture.flags = 0;
  net_route_changed(fixture);  // nobody subscribed: nothing is recorded
  const int third = socket(AF_UNIX, SOCK_DGRAM, 0);
  if (third < 0) return 17;
  sockaddr_un name3{};
  name3.sun_family = AF_UNIX;
  sockaddr* addr3 = reinterpret_cast<sockaddr*>(&name3);
  socklen_t len3 = sizeof name3;
  if (bind(third, addr3, offsetof(sockaddr_un, sun_path)) || getsockname(third, addr3, &len3) ||
      connect(third, addr3, len3)) {
    fprintf(stderr, "cannot bind the third test socket\n");
    return 18;
  }
  route_socket_opened(third);
  net_route_changed(fixture);
  if (receive(third, message, sizeof message) >= 0) {
    fprintf(stderr, "a new first subscriber was told about a change it never saw\n");
    return 19;
  }

  // A route coming up and going away both reach the subscriber, with the interface's flags
  // as the route leaves them.
  fixture.addr = htonl(0xc0a80132);
  fixture.mask = htonl(0xffffff00);
  fixture.gateway = htonl(0xc0a80101);
  fixture.flags = 1;
  fixture.published = true;
  net_route_changed(fixture);
  if (receive(third, message, sizeof message) < 136) {
    fprintf(stderr, "no notification for the route coming up\n");
    return 23;
  }
  int32_t up_flags = 0;
  memcpy(&up_flags, message + 8, 4);
  if (!(up_flags & 0x1)) {
    fprintf(stderr, "a route that is up was reported down\n");
    return 24;
  }
  fixture = NetworkRoute{};
  net_route_changed(fixture);
  if (receive(third, message, sizeof message) < 136) {
    fprintf(stderr, "no notification for the route going away\n");
    return 25;
  }
  int32_t down_flags = 0;
  memcpy(&down_flags, message + 8, 4);
  if (down_flags & 0x1) {
    fprintf(stderr, "a route that is gone was reported up\n");
    return 26;
  }

  printf("route notifications: up and down reach the guest's PF_ROUTE socket\n");
  return 0;
}
