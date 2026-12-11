// SPDX-License-Identifier: GPL-3.0-or-later

// Datagrams on a privileged loopback port, as iOS's resolver at 127.0.0.1:53 has them
// (mDNSResponder's queries, #210): the port binds, both ends see 127.0.0.1 addresses, an
// answer wakes a kqueue registered before the first query, and a new server takes the port
// once the last one is gone.
#include <arpa/inet.h>
#include <errno.h>
#include <stdio.h>
#include <string.h>
#include <sys/event.h>
#include <sys/socket.h>
#include <unistd.h>

static int server(void) {
  int fd = socket(AF_INET, SOCK_DGRAM, 0);
  struct sockaddr_in addr = {.sin_len = sizeof addr, .sin_family = AF_INET, .sin_port = htons(53),
                             .sin_addr.s_addr = htonl(INADDR_LOOPBACK)};
  if (fd < 0 || bind(fd, (struct sockaddr*)&addr, sizeof addr) != 0) {
    printf("bind 127.0.0.1:53: errno %d\n", errno);
    if (fd >= 0) close(fd);
    return -1;
  }
  return fd;
}

static int is_loopback(const struct sockaddr_in* a, socklen_t len, int port) {
  return len == sizeof *a && a->sin_len == sizeof *a && a->sin_family == AF_INET &&
         a->sin_addr.s_addr == htonl(INADDR_LOOPBACK) && (port < 0 ? a->sin_port != 0 : a->sin_port == htons(port));
}

// One query and its answer between a new client and the server.
static int exchange(int srv, int with_msg) {
  int bad = 0;
  int cl = socket(AF_INET, SOCK_DGRAM, 0);
  int kq = kqueue();
  struct kevent64_s ev = {.ident = (uint64_t)cl, .filter = EVFILT_READ, .flags = EV_ADD};
  struct timespec none = {0, 0}, wait = {3, 0};
  if (cl < 0 || kq < 0 || kevent64(kq, &ev, 1, 0, 0, 0, &none) != 0) {
    printf("client: setup errno %d\n", errno);
    return 1;
  }
  struct sockaddr_in to = {.sin_len = sizeof to, .sin_family = AF_INET, .sin_port = htons(53),
                           .sin_addr.s_addr = htonl(INADDR_LOOPBACK)};
  if (sendto(cl, "query", 5, 0, (struct sockaddr*)&to, sizeof to) != 5) {
    printf("client: sendto errno %d\n", errno);
    bad = 1;
  }

  char buf[16] = {0};
  struct sockaddr_in from;
  socklen_t from_len = sizeof from;
  ssize_t n = recvfrom(srv, buf, sizeof buf, 0, (struct sockaddr*)&from, &from_len);
  if (n != 5 || memcmp(buf, "query", 5) || !is_loopback(&from, from_len, -1)) {
    printf("server: recvfrom %zd, from family %u port %u\n", n, from.sin_family, ntohs(from.sin_port));
    bad = 1;
  }
  struct sockaddr_in self;
  socklen_t self_len = sizeof self;
  if (getsockname(cl, (struct sockaddr*)&self, &self_len) != 0 || !is_loopback(&self, self_len, ntohs(from.sin_port))) {
    printf("client: getsockname is not the server's sender\n");
    bad = 1;
  }
  if (sendto(srv, "answer", 6, 0, (struct sockaddr*)&from, from_len) != 6) {
    printf("server: sendto errno %d\n", errno);
    bad = 1;
  }

  if (kevent64(kq, 0, 0, &ev, 1, 0, &wait) != 1 || ev.ident != (uint64_t)cl) {
    printf("client: no read event for the answer\n");
    bad = 1;
  }
  memset(buf, 0, sizeof buf);
  struct sockaddr_in peer;
  socklen_t peer_len = sizeof peer;
  if (with_msg) {
    struct iovec iov = {buf, sizeof buf};
    struct msghdr msg = {.msg_name = &peer, .msg_namelen = sizeof peer, .msg_iov = &iov, .msg_iovlen = 1};
    n = recvmsg(cl, &msg, 0);
    peer_len = msg.msg_namelen;
  } else {
    n = recvfrom(cl, buf, sizeof buf, 0, (struct sockaddr*)&peer, &peer_len);
  }
  if (n != 6 || memcmp(buf, "answer", 6) || !is_loopback(&peer, peer_len, 53)) {
    printf("client: %s %zd, from family %u port %u\n", with_msg ? "recvmsg" : "recvfrom", n,
           peer.sin_family, ntohs(peer.sin_port));
    bad = 1;
  }
  close(kq);
  close(cl);
  return bad;
}

int main(void) {
  int bad = 0;
  int srv = server();
  if (srv < 0) {
    puts("FAILED");
    return 1;
  }
  struct sockaddr_in name;
  socklen_t name_len = sizeof name;
  if (getsockname(srv, (struct sockaddr*)&name, &name_len) != 0 || !is_loopback(&name, name_len, 53)) {
    printf("server: getsockname is not 127.0.0.1:53\n");
    bad = 1;
  }
  bad |= exchange(srv, 0);
  bad |= exchange(srv, 1);
  close(srv);
  // The port is free again once its server has closed it.
  srv = server();
  if (srv < 0) bad = 1;
  else {
    bad |= exchange(srv, 0);
    close(srv);
  }
  printf("loopback datagrams on a privileged port: %s\n", bad ? "failed" : "ok");
  puts(bad ? "FAILED" : "done");
  return bad;
}
