# SPDX-License-Identifier: GPL-3.0-or-later
"""Run display image attribution between a control notice and the waiter's wakeup."""
import unittest

from test_gpu_display_color import HOST, ROOT, extract_method, run_cpp_test

DISPLAY = (ROOT / 'gpu/host/display_out.hpp').read_text()

# Simulate the control ring and clock. Step the real posting and service paths
# separately so the image can always arrive before the waiter resumes.
PROGRAM = r"""
#include <cassert>
#include <condition_variable>
#include <mutex>
#include "gpu/host/swap_images.hpp"

constexpr int64_t ms = 1000000;
static int64_t now;
static int64_t mono_ns() { return now; }

struct Out {
  std::mutex lock_;
  unsigned presented_ = 0;
  bool hidden_ = false;
  SwapImages presents_;
  void sync_gate_locked() {}
  // DISPLAY_METHODS
};

constexpr unsigned kPresentCopied = 55, RGFX_STATUS_OK = 0;
void say(const char*, ...) {}
struct Host {
  Out out;
  Out* display_out_ = &out;
  std::mutex present_lock_;
  std::condition_variable copy_changed_;
  enum class CopyState { kPending, kDrawn, kRefused };
  std::map<uint64_t, CopyState> copies_;
  std::map<uint64_t, uint32_t> presents_;
  uint64_t shown_seqno_ = 1ULL << 32, shown_block_ = 0;
  uint32_t refused_surface_ = 0, presents_refused_ = 0;

  uint64_t post_present(uint32_t surface, int) {
    presents_[++shown_seqno_] = surface;
    return shown_seqno_;
  }
  uint64_t post(uint32_t swap, uint64_t not_before_ns) {
    std::lock_guard<std::mutex> hold(present_lock_);
    const uint32_t surface = 4, signal = 0;
    DisplayColorState frame_color;
    struct Stage { uint64_t posted(uint64_t seq) { return seq; } } stage;
    // POST_UNTIL_WAIT
    return pending->first;
  }
  bool dispatch(uint64_t seq) {
    struct Header { unsigned type; uint64_t seqno; } h{kPresentCopied, seq};
    bool copied = false;
    auto flush_control = [] {};
    do {
      // COPY_NOTICE
    } while (false);
    return copied;
  }
  // PRESENT_ANSWERED
};

enum Case { BeforeWake, AfterTimeout, RefusedFirst, WrongNotice, EarlierImage };
int main() {
  for (Case scenario : {BeforeWake, AfterTimeout, RefusedFirst, WrongNotice, EarlierImage}) {
    Host host;
    now = 5000 * ms;
    const auto a = host.post(11, now + 10 * ms);
    now += 60 * ms;
    host.copies_.erase(a);  // A timed out without an image.
    const uint64_t target = now + 100 * ms;
    const auto b = host.post(12, target);
    now += 2 * ms;
    if (scenario == RefusedFirst) {
      assert(host.present_answered(a, 42));
    } else if (scenario == WrongNotice) {
      assert(!host.dispatch(a));
      assert(host.copies_.at(b) == Host::CopyState::kPending);
    } else if (scenario == AfterTimeout) {
      now += 60 * ms;
      host.copies_.erase(b);
      assert(!host.dispatch(b));  // No waiter left to release the surface.
    } else {
      assert(host.dispatch(b));
      assert(host.copies_.at(b) == Host::CopyState::kDrawn);
    }

    const int64_t queued = now + (scenario == EarlierImage ? -ms : ms);
    now += 2 * ms;
    uint64_t time = 0;
    bool sure = false;
    const auto swap = host.out.presents_.image(queued, now, &time, &sure);
    if (scenario == WrongNotice || scenario == EarlierImage)
      assert(swap == 11 && !sure && time == 0);
    else
      assert(swap == 12 && sure && time == target);
  }
}
"""


class PresentFeedback(unittest.TestCase):
    def test_image_before_waiter_resumes(self):
        present = extract_method(HOST, '  int32_t present(uint32_t surface,')
        posting = present[present.index('display_out_->note_presented('):present.index('const int drawn_ms')]
        display = DISPLAY[DISPLAY.index('  void note_presented('):DISPLAY.index('  using Shown =')]
        code = (PROGRAM.replace('// DISPLAY_METHODS', display)
                .replace('// POST_UNTIL_WAIT', posting)
                .replace('// COPY_NOTICE', extract_method(HOST, 'if (h.type == kPresentCopied) {'))
                .replace('// PRESENT_ANSWERED', extract_method(HOST, '  bool present_answered(')))
        run_cpp_test(code, 'present-feedback')


if __name__ == '__main__':
    unittest.main()
