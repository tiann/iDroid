// SPDX-License-Identifier: GPL-3.0-or-later

// sendfile takes two descriptors, and the guard at the top of bsd() reads only argument zero.
// The destination was checked against a list of its own: is_open_receiver and gpu::is_host_pidfd,
// at or above fileport::kPrivate (bsd.cpp, send_file). A fileport queue is neither, and it is a
// stream socket with a peer, which is all sendfile asks of a destination, so a guest could name a
// queue and have a file of its own written into the kernel's queue.
//
// A syscall test: the whole kernel is linked but its main (scripts/test-host.sh,
// link_syscall_test), so the calls run against the real descriptor table.
#include <fcntl.h>
#include <sys/socket.h>
#include <unistd.h>
#include <cstdlib>

#include "../../kernel/fileport.h"
#include "../../kernel/ipc.h"
#include "../../kernel/log.h"
#include "syscalls.h"

int main() {
  setvbuf(stdout, nullptr, _IONBF, 0);
  start("sendfiletest");
  ipc::init(static_cast<int32_t>(getpid()));
  fileport::init(false);  // the shared queues, at kPrivate and above

  int endpoint = -1;
  for (int fd = fileport::kPrivate; fd < fileport::kPrivate + 128; ++fd) {
    if (fileport::is_endpoint(fd)) {
      endpoint = fd;
      break;
    }
  }
  printf("  fileport endpoint: %d\n", endpoint);
  expect("a fileport endpoint exists at or above kPrivate", endpoint >= 0, 1);
  if (endpoint < 0) return finish();

  // A file of the guest's own, which is the source sendfile reads.
  char path[] = "/tmp/sendfiletest.XXXXXX";
  const int src = mkstemp(path);
  expect("a source file exists", src >= 0, 1);
  if (src < 0) return finish();
  unlink(path);
  const char body[] = "0123456789";
  if (write(src, body, sizeof body - 1) != static_cast<ssize_t>(sizeof body - 1)) {
    printf("FAIL could not fill the source file\n");
    return finish();
  }

  int64_t sent = 0;
  expect("sendfile into a fileport endpoint is refused",
         result(call(B_sendfile, src, endpoint, 0, &sent, 0, 0)), -darwin::EBADF_);
  expect("sendfile into the kernel log is refused",
         result(call(B_sendfile, src, kLogFd, 0, &sent, 0, 0)), -darwin::EBADF_);

  // The control: a socket of the guest's own is still a destination, so the refusal above is the
  // kernel descriptor's and not every descriptor's.
  int sv[2];
  expect("a socket pair exists", socketpair(AF_UNIX, SOCK_STREAM, 0, sv), 0);
  if (sv[0] >= 0 && sv[1] >= 0) {
    const int64_t r = result(call(B_sendfile, src, sv[1], 0, &sent, 0, 0));
    printf("  sendfile into a guest socket: %lld\n", static_cast<long long>(r));
    expect("sendfile into a guest socket is not refused as a kernel descriptor", r != -darwin::EBADF_, 1);
    close(sv[0]);
    close(sv[1]);
  }
  close(src);
  return finish();
}
