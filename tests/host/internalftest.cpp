// SPDX-License-Identifier: GPL-3.0-or-later

// The kernel's own descriptors are not the guest's to use by number.
//
// bsd() refuses a descriptor at or above fileport::kPrivate only for the two families
// is_open_receiver and gpu::is_host_pidfd know (bsd.cpp, the guard at the top of bsd()). The
// fileport queues are neither, and every task inherits them: fileport::init makes up to eight
// socketpairs at kPrivate and above, "All tasks must retain the same queue endpoints across
// forks" (fileport.cpp, is_endpoint). A call that takes a descriptor therefore reaches them:
// fcntl answers with the queue's flags, read and recvmsg read the relay's packets, and recvmsg
// would take the descriptors a packet carries.
//
// close, dup2 and dup3 already answer EBADF for a fileport endpoint (bsd.cpp). A descriptor the
// guest may not close or replace is one it may not read either, so this asks the same of the
// calls that carry bytes, and shutdown, which ends a side of the queue: EBADF, not the queue's
// answer. fcntl and fstat are not among them: a guest probing a slot with fcntl(F_GETFD) still
// gets the kernel's answer.
//
// A syscall test: the whole kernel is linked but its main (scripts/test-host.sh
// link_syscall_test), so the calls run against the real descriptor table.
#include <fcntl.h>
#include <sys/resource.h>

#include "../../kernel/fileport.h"
#include "../../kernel/log.h"
#include "../../kernel/ipc.h"
#include "syscalls.h"

int main() {
  setvbuf(stdout, nullptr, _IONBF, 0);
  start("internalftest");
  // An endpoint is placed at kPrivate and above, so the test needs that many descriptors.
  rlimit was{}, now{};
  if (!fileport::raise_open_files(was, now)) {
    printf("FAIL cannot read the open-file limit\n");
    return 1;
  }
  constexpr rlim_t kNeeded = fileport::kPrivate + 128;
  if (now.rlim_cur < kNeeded) {
    printf("FAILED: this test needs %llu open files, the limit is %llu\n",
           static_cast<unsigned long long>(kNeeded), static_cast<unsigned long long>(now.rlim_cur));
    return 1;
  }
  ipc::init(static_cast<int32_t>(getpid()));
  fileport::init(false);  // the shared queues, at kPrivate and above

  // The first queue is placed at 2048 and the rest at kPrivate (fileport.cpp, init).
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

  // The calls that already check the family still refuse it.
  expect("close on a fileport endpoint is refused", result(call(B_close, endpoint)),
         -darwin::EBADF_);
  expect("dup2 onto a fileport endpoint is refused", result(call(B_dup2, 1, endpoint)),
         -darwin::EBADF_);

  // The calls that move bytes took the number too: what they would read or write is the relay's.
  const uint64_t buf = guest_pages(64);
  expect("read on a fileport endpoint is refused", result(call(B_read, endpoint, buf, 16)),
         -darwin::EBADF_);
  expect("write on a fileport endpoint is refused", result(call(B_write, endpoint, buf, 16)),
         -darwin::EBADF_);
  // The guard refuses before the message is looked at, so this builds none.
  expect("recvmsg on a fileport endpoint is refused", result(call(B_recvmsg, endpoint, 0, 0)),
         -darwin::EBADF_);
  // No byte moves, but a side of the queue ends: the relay every task inherits would see EPIPE.
  expect("shutdown on a fileport endpoint is refused", result(call(B_shutdown, endpoint, 2)),
         -darwin::EBADF_);

  // The kernel log sits at kLogFd, below kPrivate: the range the old guard stopped at is where
  // it was, and it is covered by number now.
  expect("read on the kernel log is refused", result(call(B_read, kLogFd, buf, 16)), -darwin::EBADF_);
  expect("write on the kernel log is refused", result(call(B_write, kLogFd, buf, 16)),
         -darwin::EBADF_);

  // A descriptor the guest opened itself still works, so the refusal is the endpoint's and not
  // every descriptor's.
  const int own = open("/dev/null", O_RDONLY);
  printf("  a descriptor of this process's own: %d\n", own);
  expect("a descriptor this process opened answers fcntl",
         own >= 0 && result(call(B_fcntl, own, F_GETFL)) >= 0, 1);
  if (own >= 0) close(own);
  return finish();
}
