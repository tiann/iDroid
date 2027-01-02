# SPDX-License-Identifier: GPL-3.0-or-later
"""The real methods that put a wait for completions by and answer it, over real sockets."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
SOURCE = (ROOT / 'gpu/host/gpu-host.cpp').read_text()


def block(start_text, source=SOURCE):
    start = source.index(start_text)
    opening = source.index('{', start)
    depth, end = 1, opening + 1
    while depth:
        depth += (source[end] == '{') - (source[end] == '}')
        end += 1
    return source[start:end]


PREAMBLE = r"""
#include <algorithm>
#include <cassert>
#include <cerrno>
#include <csignal>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <memory>
#include <mutex>
#include <sys/socket.h>
#include <sys/uio.h>
#include <unistd.h>
#include <utility>
#include <vector>
#include "kernel/gpu_link.h"
namespace gpulink = idroid::gpulink;
#ifndef MSG_NOSIGNAL
#define MSG_NOSIGNAL 0
#endif
constexpr int32_t kIOReturnSuccess = 0, kIOReturnNotOpen = 0x2cd;
bool g_verbose = false;
"""

HOST = r"""
struct Client {
  uint64_t wakes = 0;
  bool closed = false;
  std::vector<std::shared_ptr<ParkedWait>> parked;
};
struct Host {
  std::mutex lock_;
"""

TESTS = r"""
};

struct Connection {
  int host, process;
  std::shared_ptr<ParkedWait> wait;
  Connection() {
    int pair[2];
    assert(!socketpair(AF_UNIX, SOCK_DGRAM, 0, pair));
    host = pair[0], process = pair[1];
  }
  ~Connection() { close(host), close(process); }
  // The answer the process has, or false.
  bool answer(gpulink::Reply* rp) {
    return recv(process, rp, sizeof *rp, MSG_DONTWAIT) == static_cast<ssize_t>(sizeof *rp);
  }
};

gpulink::Request wait_from(uint64_t seen) {
  gpulink::Request rq = {};
  rq.scalars_in = rq.scalars_out = 1;
  rq.in[0] = seen;
  return rq;
}

int main() {
  signal(SIGPIPE, SIG_IGN);  // where a send cannot ask for none (MSG_NOSIGNAL)
  Host h;
  Client c;
  Host::Answers answers;
  gpulink::Reply rp;
  {
    Connection one, two;
    c.wakes = 4;
    assert(!h.park(c, one.host, wait_from(3), one.wait) && "a wait already over is answered at once");
    assert(h.park(c, one.host, wait_from(4), one.wait));
    assert(h.park(c, two.host, wait_from(4), two.wait));
    assert(!one.answer(&rp) && "nothing completed");
    c.wakes = 5;
    h.take_parked(c, &answers);
    h.answer_parked(&answers, kIOReturnSuccess);
    for (Connection* each : {&one, &two}) {
      assert(each->answer(&rp) && rp.result == kIOReturnSuccess && rp.scalars_out == 1 && rp.out[0] == 5);
      assert(!each->answer(&rp) && "one answer to a wait");
    }
    // The connection's next wait is the same record again.
    auto* record = one.wait.get();
    assert(h.park(c, one.host, wait_from(5), one.wait) && one.wait.get() == record);
    c.wakes = 6;
    h.take_parked(c, &answers);
    h.answer_parked(&answers, kIOReturnSuccess);
    assert(one.answer(&rp) && rp.out[0] == 6 && !two.answer(&rp));
  }
  {
    // A connection that ends is answered nothing, before its wait is taken or after.
    Connection one, two;
    assert(h.park(c, one.host, wait_from(6), one.wait));
    assert(h.park(c, two.host, wait_from(6), two.wait));
    Host::drop_parked(c, one.wait);
    c.wakes = 7;
    h.take_parked(c, &answers);
    {
      std::lock_guard<std::mutex> own(two.wait->lock);
      two.wait->fd = -1;
    }
    h.answer_parked(&answers, kIOReturnSuccess);
    assert(!one.answer(&rp) && !two.answer(&rp) && "an ended connection is written to no more");
  }
  {
    // The client's close answers what waits, and no wait is put by after it.
    Connection one;
    assert(h.park(c, one.host, wait_from(7), one.wait));
    c.closed = true;
    h.take_parked(c, &answers);
    h.answer_parked(&answers, kIOReturnNotOpen);
    assert(one.answer(&rp) && rp.result == kIOReturnNotOpen);
    assert(!h.park(c, one.host, wait_from(7), one.wait) && "a closed client's wait ends at once");
    c.closed = false;
  }
  {
    // A process that takes nothing does not hold the thread that answers: it loses the connection.
    Connection one;
    const char full[1024] = {};
    for (size_t size : {sizeof full, size_t{1}})
      while (send(one.host, full, size, MSG_DONTWAIT) >= 0) {
      }
    assert(h.park(c, one.host, wait_from(7), one.wait));
    h.take_parked(c, &answers);
    h.answer_parked(&answers, kIOReturnSuccess);
    assert(one.wait->fd == -1);
    // With room again, so that only a connection that was shut refuses.
    char taken[sizeof full];
    while (recv(one.process, taken, sizeof taken, MSG_DONTWAIT) > 0) {
    }
    assert(send(one.host, full, 1, MSG_DONTWAIT) < 0 && "the connection is shut");
  }
  Connection one;
  g_verbose = true;
  assert(!h.park(c, one.host, wait_from(7), one.wait) && "the log's calls are made as ever");
  g_verbose = false;
  gpulink::Request odd = wait_from(7);
  odd.scalars_in = 3;
  assert(!h.park(c, one.host, odd, one.wait) && "a malformed wait is the call's to refuse");
}
"""


class ParkedWait(unittest.TestCase):
    def run_harness(self, source=SOURCE, message=None):
        code = (PREAMBLE + block('struct ParkedWait {', source) + ';\n' + HOST +
                '  using Answers = std::vector<std::pair<std::shared_ptr<ParkedWait>, uint64_t>>;\n' +
                '\n'.join(block(start, source) for start in (
                    '  static bool send_packet(', '  bool park(Client& c',
                    '  static void drop_parked(', '  static void take_parked(',
                    '  static void answer_parked(')) + TESTS)
        with tempfile.TemporaryDirectory() as temporary:
            binary = str(Path(temporary) / 'parked-wait')
            subprocess.run([os.environ.get('CXX', 'c++'), '-x', 'c++', '-std=c++20', '-O1',
                            '-UNDEBUG', '-pthread', '-Wall', '-Wextra', '-I', str(ROOT), '-',
                            '-o', binary], input=code, text=True, check=True, timeout=60)
            result = subprocess.run([binary], stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                    text=True, timeout=10)
        if message:
            self.assertNotEqual(result.returncode, 0, result.stdout)
            self.assertIn(message, result.stdout)
        else:
            self.assertEqual(result.returncode, 0, result.stdout)

    def test_waits_are_answered_once_and_never_after_their_end(self):
        self.run_harness()

    def test_a_wait_put_by_after_the_close_is_detected(self):
        check = 'if (c.closed || c.wakes != rq.in[0]) return false;'
        self.assertEqual(SOURCE.count(check), 1)
        self.run_harness(SOURCE.replace(check, 'if (c.wakes != rq.in[0]) return false;'),
                         message="a closed client's wait ends at once")

    def test_a_connection_left_open_after_a_failed_answer_is_detected(self):
        shut = ' shutdown(wait->fd, SHUT_RDWR);'
        self.assertEqual(SOURCE.count(shut), 1)
        self.run_harness(SOURCE.replace(shut, ' {}'), message='the connection is shut')


if __name__ == '__main__':
    unittest.main()
