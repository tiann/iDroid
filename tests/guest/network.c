// SPDX-License-Identifier: GPL-3.0-or-later

// Loopback needs no external network. Pass a port to also fetch a local HTTP test page.
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <ifaddrs.h>
#include <net/if.h>
#include <net/if_dl.h>
#include <netinet/in.h>
#include <poll.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/event.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <unistd.h>

enum { ip_out_if = 0x25e0 };  // Darwin private IP_OUT_IF

static int datagram(struct sockaddr* addr);
static int sockopts_and_close_reuse(void);
static int listener(void);
static int http(int port);
static int net_interfaces_and_multicast(void);

int main(int argc, char** argv) {
  struct sockaddr_in v4 = {.sin_len = sizeof v4, .sin_family = AF_INET, .sin_addr.s_addr = htonl(INADDR_LOOPBACK)};
  struct sockaddr_in6 v6 = {.sin6_len = sizeof v6, .sin6_family = AF_INET6, .sin6_addr = IN6ADDR_LOOPBACK_INIT};
  int bad = datagram((struct sockaddr*)&v4) | datagram((struct sockaddr*)&v6) | sockopts_and_close_reuse() |
            listener() | net_interfaces_and_multicast();
  if (argc == 2) bad |= http(atoi(argv[1]));
  puts(bad ? "FAILED" : "done");
  return bad;
}

static int net_interfaces_and_multicast(void) {
  struct ifaddrs* ifa = NULL;
  if (getifaddrs(&ifa) != 0 || !ifa) { puts("getifaddrs failed"); return 1; }
  int saw_lo0 = 0, saw_en0 = 0;
  for (struct ifaddrs* c = ifa; c; c = c->ifa_next) {
    if (!c->ifa_name) continue;
    if (strcmp(c->ifa_name, "lo0") == 0) saw_lo0 = 1;
    if (strcmp(c->ifa_name, "en0") == 0) saw_en0 = 1;
  }
  freeifaddrs(ifa);
  if (!saw_lo0 || !saw_en0) { printf("missing ifaces lo0=%d en0=%d\n", saw_lo0, saw_en0); return 1; }

  int fd = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP);
  if (fd < 0) return 1;
  struct ifreq ifr = {};
  strlcpy(ifr.ifr_name, "en0", sizeof ifr.ifr_name);
  if (ioctl(fd, SIOCGIFFLAGS, &ifr) != 0) { puts("SIOCGIFFLAGS en0 failed"); close(fd); return 1; }

  int on = 1;
  if (setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &on, sizeof on) != 0) { close(fd); return 1; }
  if (setsockopt(fd, SOL_SOCKET, SO_REUSEPORT, &on, sizeof on) != 0) { close(fd); return 1; }
  unsigned char ttl = 4, loop = 1;
  if (setsockopt(fd, IPPROTO_IP, IP_MULTICAST_TTL, &ttl, sizeof ttl) != 0) { close(fd); return 1; }
  if (setsockopt(fd, IPPROTO_IP, IP_MULTICAST_LOOP, &loop, sizeof loop) != 0) { close(fd); return 1; }

  struct ip_mreq mreq = {};
  mreq.imr_multiaddr.s_addr = inet_addr("239.255.255.250");
  mreq.imr_interface.s_addr = htonl(INADDR_ANY);
  // IP_ADD_MEMBERSHIP requires a non-loopback or multicast-capable host route; accept EADDRNOTAVAIL/ENODEV in sandboxed CI.
  if (setsockopt(fd, IPPROTO_IP, IP_ADD_MEMBERSHIP, &mreq, sizeof mreq) != 0 &&
      errno != EADDRNOTAVAIL && errno != ENODEV && errno != ENETUNREACH) {
    perror("IP_ADD_MEMBERSHIP");
    close(fd);
    return 1;
  }
  close(fd);

  // Verify IP_PKTINFO / IP_RECVIF / IP_RECVTTL round-trip via sendmsg/recvmsg on loopback.
  int rx = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP);
  if (rx < 0) return 1;
  if (setsockopt(rx, IPPROTO_IP, IP_PKTINFO, &on, sizeof on) != 0 ||
      setsockopt(rx, IPPROTO_IP, IP_RECVIF, &on, sizeof on) != 0 ||
      setsockopt(rx, IPPROTO_IP, IP_RECVTTL, &on, sizeof on) != 0) {
    perror("setsockopt pktinfo/recvif/recvttl");
    close(rx);
    return 1;
  }
  struct sockaddr_in lo = {.sin_len = sizeof lo, .sin_family = AF_INET, .sin_addr.s_addr = htonl(INADDR_LOOPBACK)};
  socklen_t lolen = sizeof lo;
  if (bind(rx, (struct sockaddr*)&lo, sizeof lo) != 0 ||
      getsockname(rx, (struct sockaddr*)&lo, &lolen) != 0) {
    perror("bind/getsockname loopback");
    close(rx);
    return 1;
  }

  int tx = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP);
  if (tx < 0) { close(rx); return 1; }
  char payload[4] = {'m', 'd', 'n', 's'};
  struct iovec siov = {payload, sizeof payload};
  char scbuf[CMSG_SPACE(sizeof(struct in_pktinfo))] = {};
  struct msghdr smsg = {.msg_name = &lo, .msg_namelen = sizeof lo, .msg_iov = &siov, .msg_iovlen = 1,
                        .msg_control = scbuf, .msg_controllen = sizeof scbuf};
  struct cmsghdr* sc = CMSG_FIRSTHDR(&smsg);
  sc->cmsg_level = IPPROTO_IP;
  sc->cmsg_type = IP_PKTINFO;
  sc->cmsg_len = CMSG_LEN(sizeof(struct in_pktinfo));
  struct in_pktinfo spi = {.ipi_ifindex = 1, .ipi_spec_dst = {.s_addr = htonl(INADDR_LOOPBACK)}};
  memcpy(CMSG_DATA(sc), &spi, sizeof spi);
  if (sendmsg(tx, &smsg, 0) != sizeof payload) {
    perror("sendmsg IP_PKTINFO");
    close(tx);
    close(rx);
    return 1;
  }

  char rbuf[16] = {};
  char rcbuf[256] = {};
  struct iovec riov = {rbuf, sizeof rbuf};
  struct msghdr rmsg = {.msg_iov = &riov, .msg_iovlen = 1, .msg_control = rcbuf, .msg_controllen = sizeof rcbuf};
  ssize_t rn = recvmsg(rx, &rmsg, 0);
  close(tx);
  close(rx);
  if (rn != sizeof payload || memcmp(rbuf, payload, sizeof payload) != 0) {
    puts("recvmsg payload mismatch");
    return 1;
  }
  int saw_pktinfo = 0, saw_recvif = 0, saw_ttl = 0;
  for (struct cmsghdr* c = CMSG_FIRSTHDR(&rmsg); c; c = CMSG_NXTHDR(&rmsg, c)) {
    if (c->cmsg_level != IPPROTO_IP) continue;
    if (c->cmsg_type == IP_PKTINFO && c->cmsg_len >= CMSG_LEN(sizeof(struct in_pktinfo))) {
      struct in_pktinfo rpi;
      memcpy(&rpi, CMSG_DATA(c), sizeof rpi);
      if (rpi.ipi_ifindex == 1) saw_pktinfo = 1;
    } else if (c->cmsg_type == IP_RECVIF && c->cmsg_len >= CMSG_LEN(sizeof(struct sockaddr_dl))) {
      const struct sockaddr_dl* sdl = (const struct sockaddr_dl*)CMSG_DATA(c);
      if (sdl->sdl_family == AF_LINK && sdl->sdl_index == 1) saw_recvif = 1;
    } else if (c->cmsg_type == IP_RECVTTL && c->cmsg_len >= CMSG_LEN(1)) {
      unsigned char rttl = *(const unsigned char*)CMSG_DATA(c);
      if (rttl > 0) saw_ttl = 1;
    }
  }
  if (!saw_pktinfo || !saw_recvif || !saw_ttl) {
    printf("missing rx cmsgs pktinfo=%d recvif=%d ttl=%d\n", saw_pktinfo, saw_recvif, saw_ttl);
    return 1;
  }
  return 0;
}

static int sockopts_and_close_reuse(void) {
  int fd = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP);
  if (fd < 0) return 1;
  // Dirty padding in Darwin struct timeval must not fail setsockopt(SO_RCVTIMEO) on Linux.
  struct timeval tv;
  memset(&tv, 0xaa, sizeof tv);
  tv.tv_sec = 1;
  tv.tv_usec = 250000;
  if (setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof tv) != 0) return 1;
  struct timeval got = {0, 0};
  socklen_t len = sizeof got;
  // (Linux keeps the timeout in ticks, rounded up: 252 ms at 250 Hz.)
  if (getsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &got, &len) != 0 || len != sizeof got ||
      got.tv_sec != 1 || got.tv_usec < 250000 || got.tv_usec >= 260000) return 1;
  int nosig = 0;
  len = sizeof nosig;
  if (setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &nosig, sizeof nosig) != 0 ||
      getsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &nosig, &len) != 0 || nosig != 1) return 1;
  // Closing an fd with a registered knote must drop it so a reused fd never fires the old knote.
  int kq = kqueue();
  if (kq < 0) return 1;
  struct kevent64_s ev = {.ident = (uint64_t)fd, .filter = EVFILT_WRITE, .flags = EV_ADD, .udata = 0xdeadbeef};
  if (kevent64(kq, &ev, 1, NULL, 0, 0, NULL) != 0) return 1;
  close(fd);
  if (getsockopt(fd, SOL_SOCKET, SO_ERROR, &nosig, &len) == 0 || errno != EBADF) return 1;
  int reused = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP);
  if (reused < 0) return 1;
  struct timespec zero = {0, 50000000};
  int n = kevent64(kq, NULL, 0, &ev, 1, 0, &zero);
  close(reused);
  close(kq);
  if (n != 0) return 1;
  return 0;
}

// A listening socket takes a connection from this device: readable once one waits, and the
// connection has the listener's O_NONBLOCK and the peer's address in Darwin's layout.
static int listener(void) {
  int ls = socket(AF_INET, SOCK_STREAM, 0);
  struct sockaddr_in addr = {.sin_len = sizeof addr, .sin_family = AF_INET, .sin_addr.s_addr = htonl(INADDR_ANY)};
  socklen_t size = sizeof addr;
  if (ls < 0 || fcntl(ls, F_SETFL, O_NONBLOCK) || bind(ls, (struct sockaddr*)&addr, size) || listen(ls, 4) ||
      getsockname(ls, (struct sockaddr*)&addr, &size)) { perror("listen"); return 1; }
  struct sockaddr_storage from;
  socklen_t len = sizeof from;
  if (accept(ls, (struct sockaddr*)&from, &len) != -1 || errno != EWOULDBLOCK) { perror("accept, nothing waiting"); return 1; }
  int kq = kqueue();
  struct kevent64_s ev = {.ident = ls, .filter = EVFILT_READ, .flags = EV_ADD};
  struct timespec none = {0, 50000000}, wait = {3, 0};
  if (kevent64(kq, &ev, 1, &ev, 1, 0, &none) != 0) { printf("TCP listen: readable with nothing waiting\n"); return 1; }
  int c = socket(AF_INET, SOCK_STREAM, 0);
  addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
  if (c < 0 || connect(c, (struct sockaddr*)&addr, sizeof addr)) { perror("connect"); return 1; }
  if (kevent64(kq, NULL, 0, &ev, 1, 0, &wait) != 1 || ev.filter != EVFILT_READ || ev.data < 1) {
    printf("TCP listen: not readable with a connection waiting\n");
    return 1;
  }
  len = sizeof from;
  int s = accept(ls, (struct sockaddr*)&from, &len);
  struct sockaddr_in* peer = (struct sockaddr_in*)&from;
  if (s < 0 || len != sizeof *peer || peer->sin_len != sizeof *peer || peer->sin_family != AF_INET ||
      peer->sin_addr.s_addr != htonl(INADDR_LOOPBACK) || !(fcntl(s, F_GETFL) & O_NONBLOCK)) {
    printf("TCP listen: accept %d len %u family %u\n", s, len, peer->sin_family);
    return 1;
  }
  char buf[8];
  struct pollfd p = {s, POLLIN, 0};
  int bad = write(c, "ping", 4) != 4 || poll(&p, 1, 2000) != 1 || read(s, buf, sizeof buf) != 4 || memcmp(buf, "ping", 4);
  printf("TCP listen: %s\n", bad ? "failed" : "ok");
  close(s);
  close(c);
  close(ls);
  close(kq);
  return bad;
}

static int datagram(struct sockaddr* addr) {
  int fd = socket(addr->sa_family, SOCK_DGRAM, IPPROTO_UDP);
  socklen_t size = addr->sa_len;
  if (fd < 0 || bind(fd, addr, size) || getsockname(fd, addr, &size)) { perror("bind"); return 1; }
  if (addr->sa_family == AF_INET) {
    int index = -1, tos = 0x20, actual = 0;
    socklen_t n = sizeof index;
    if (getsockopt(fd, IPPROTO_IP, ip_out_if, &index, &n) || index ||
        setsockopt(fd, IPPROTO_IP, IP_TOS, &tos, sizeof tos) ||
        getsockopt(fd, IPPROTO_IP, IP_TOS, &actual, &n) || actual != tos) return 1;
  }
  char buf[16];
  struct sockaddr_storage from;
  socklen_t len = sizeof from;
  struct pollfd p = {fd, POLLIN, 0};
  int bad = sendto(fd, "ping", 4, 0, addr, size) != 4 || poll(&p, 1, 2000) != 1 ||
            recvfrom(fd, buf, sizeof buf, 0, (struct sockaddr*)&from, &len) != 4 ||
            memcmp(buf, "ping", 4) || len != size || memcmp(&from, addr, len);
  printf("UDP family %u: %s\n", addr->sa_family, bad ? "failed" : "ok");
  close(fd);
  return bad;
}

static int http(int port) {
  int fd = socket(AF_INET, SOCK_STREAM, 0);
  struct sockaddr_in addr = {.sin_len = sizeof addr, .sin_family = AF_INET, .sin_port = htons(port),
                             .sin_addr.s_addr = htonl(INADDR_LOOPBACK)};
  sa_endpoints_t ep = {.sae_dstaddr = (struct sockaddr*)&addr, .sae_dstaddrlen = sizeof addr};
  if (fd < 0 || fcntl(fd, F_SETFL, O_NONBLOCK)) return 1;
  // Network.framework registers the private EVFILT_SOCK before connecting.
  enum { sock_filter = -13, connected = 0x800, disconnected = 0x1000 };
  int kq = kqueue();
  struct kevent64_s ev = {.ident = fd, .filter = sock_filter, .flags = EV_ADD | EV_ONESHOT,
                          .fflags = connected | disconnected};
  if (kevent64(kq, &ev, 1, NULL, 0, 0, NULL)) return 1;
  if (connectx(fd, &ep, 0, 0, NULL, 0, NULL, NULL) && errno != EINPROGRESS) { perror("connectx"); return 1; }
  struct timespec timeout = {3, 0};
  struct kevent64_s read_event = {.ident = fd, .filter = EVFILT_READ, .flags = EV_ADD};
  if (kevent64(kq, &read_event, 1, &ev, 1, 0, &timeout) != 1 ||
      ev.filter != sock_filter || ev.fflags != connected) return 1;
  int error = -1;
  socklen_t len = sizeof error;
  struct pollfd p = {fd, POLLOUT, 0};
  if (poll(&p, 1, 3000) != 1 || getsockopt(fd, SOL_SOCKET, SO_ERROR, &error, &len) || error) return 1;
  int index = 0;
  if (getsockopt(fd, IPPROTO_IP, ip_out_if, &index, &len) || len != sizeof index || index != 4) return 1;
  const char request[] = "GET / HTTP/1.0\r\nHost: localhost\r\n\r\n";
  struct iovec parts[] = {{(void*)request, 4}, {(void*)(request + 4), sizeof request - 5}};
  struct msghdr msg = {.msg_iov = parts, .msg_iovlen = 2};
  if (sendmsg(fd, &msg, 0) != sizeof request - 1) return 1;
  char response[256] = {0};
  p.events = POLLIN;
  if (kevent64(kq, NULL, 0, &ev, 1, 0, &timeout) != 1 || ev.filter != EVFILT_READ) return 1;
  close(kq);
  size_t used = 0;
  while (used < 12) {
    if (poll(&p, 1, 3000) != 1) return 1;
    struct iovec dst = {response + used, sizeof response - 1 - used};
    struct msghdr reply = {.msg_iov = &dst, .msg_iovlen = 1};
    ssize_t n = recvmsg(fd, &reply, 0);
    if (n <= 0) return 1;
    used += n;
  }
  printf("HTTP: %.12s\n", response);
  close(fd);
  return strncmp(response, "HTTP/", 5) || strncmp(response + 9, "200", 3);
}
