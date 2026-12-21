// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <algorithm>
#include <cstdint>

namespace idroid {

// A half-rate compositor sometimes crosses between two neighbouring
// refreshes. Its requests then alternate between three and one ticks,
// with any number of twos in between. Follow the later of the two phases
// by delaying only early requests. Never predict a future buffer.
class HalfRatePace {
 public:
  bool holding() const { return held_; }

  bool tracking() const { return previous_ != 0; }

  void depth_recovered() { recovered_ = held_; }

  bool observe(uint64_t asked, uint64_t period, bool eligible) {
    const uint64_t gap = previous_ && asked > previous_ ? asked - previous_ : 0;
    previous_ = asked;
    const uint64_t tolerance = period / 8;
    // A delivery step already consumes one refresh of this gap. Leave
    // room for both pictures before draining the phase offset as well.
    const bool carry = held_ && gap && gap < (recovered_ ? 3 : 2) * period - tolerance;
    recovered_ = false;
    if (!eligible || !period || (held_ && !odd_) ||
        gap < period - tolerance || gap > 3 * period + tolerance)
      return reset(asked, carry);
    const unsigned ticks = (gap + period / 2) / period;
    const uint64_t rounded = ticks * period;
    if ((gap > rounded ? gap - rounded : rounded - gap) > tolerance ||
        (odd_ && asked - odd_ >= kQuietNs))
      return reset(asked, carry);

    run_ = std::min(run_ + 1, kWarmup);
    if (ticks == 2) return held_;
    // Repeated shorts or repeated longs drift relative to half rate.
    // This also excludes ordinary 1/2 and 2/3 pulldown.
    if (ticks == last_) return reset(asked, carry);
    held_ = ticks == 1 && last_ == 3 && mixed_ && run_ == kWarmup;
    mixed_ = last_ != 0;
    last_ = ticks;
    odd_ = asked;
    return held_;
  }

 private:
  bool reset(uint64_t asked, bool carry) {
    // A carry through a full-rate burst cannot start another run.
    *this = {};
    previous_ = asked;
    held_ = carry;
    return held_;
  }
  static constexpr unsigned kWarmup = 8;
  static constexpr uint64_t kQuietNs = 2000000000ull;
  uint64_t previous_ = 0, odd_ = 0;
  unsigned run_ = 0, last_ = 0;
  bool held_ = false, mixed_ = false, recovered_ = false;
};

// The guest requests a refresh. Keep a steady number of extra refreshes when
// delivery repeatedly misses it. A reduction costs a picture, so demand more
// evidence to reduce than to raise. All calls are under the frame-info lock.
// Times are CLOCK_MONOTONIC nanoseconds. Zero denotes a missing timestamp.
class FramePace {
 public:
  static constexpr uint64_t kWayNs = 2 * (1000000000ull / 60);
  static constexpr uint32_t kDeepest = 7;

  static uint32_t most(uint64_t period) {
    if (!period) return 0;
    const uint64_t whole = (kWayNs + period / 8) / period;
    return whole < 2 ? 0 : static_cast<uint32_t>(std::min<uint64_t>(whole - 1, kDeepest));
  }

  // A swap outside the timed path breaks the request sequence. Keep the
  // regular delivery budget and any outstanding presentation records.
  void interrupt_half_rate() {
    half_ = {};
    aligned_ = 0;
  }

  // Retain the target as it was at issue. Feedback can arrive several swaps
  // later, after a phase change, or after a different queue depth was chosen.
  uint64_t not_before(uint32_t swap, uint64_t asked, uint64_t given, uint64_t lead, uint64_t period,
                      bool smooth_half_rate = false) {
    if (!period || !asked || !lead) {
      interrupt_half_rate();
      return 0;
    }
    if (period != period_ || given < given_ || given - given_ >= 120 * period) {
      *this = {};
      period_ = period;
    } else if (given - given_ >= 4 * period) {
      // A gap is a cheap opportunity to step down, but only if several
      // preceding frames had room. Idling alone says nothing about load.
      if (later_ && spare_ >= 4) recover_depth();
      clear_votes();
      // A long queue gap need not be a long request gap. Disqualify
      // the run but still let observe() drain any carry safely.
      aligned_ = 0;
      for (auto& f : pending_) f = {};
    }
    if (smooth_half_rate && period <= 1000000000ull / 120 && later_ < most(period)) {
      const bool recent = last_ && given >= last_ && given - last_ < 6 * period;
      half_.observe(asked, period, recent && aligned_ >= 4 && given > given_);
    } else {
      interrupt_half_rate();
    }
    given_ = given;
    pending_[swap % kSlots] = {swap, later_, asked, given, lead, 0, half_.holding()};
    const uint64_t target = asked + issued_depth() * period;
    return target > period / 4 ? target - period / 4 : 0;
  }

  // Old hosts cannot timestamp sendmsg. Their reply provides a rough
  // readiness estimate for recovery only, never a transit sample.
  void returned(uint32_t swap, uint64_t now) {
    auto& f = pending_[swap % kSlots];
    if (f.swap == swap && f.asked) f.reply = now;
  }

  // age = glass - host sendmsg, transit = max(app preparation, GPU ready)
  // - host sendmsg. Only transit excludes the wait for the chosen refresh.
  // Only the host can safely pair the image with a swap.
  void shown(uint32_t swap, uint64_t glass, uint64_t age, uint64_t transit,
             bool has_slack = false, int64_t slack = 0, uint64_t panel_period = 0) {
    // The host samples the panel when it returns the batch, even for an
    // old swap or one without a timestamp. Battery saver can halve the
    // rate while presentations still lie exactly on the guest grid.
    if (half_.tracking() && (panel_period < period_ - period_ / 200 || panel_period > period_ + period_ / 200))
      interrupt_half_rate();
    auto& slot = pending_[swap % kSlots];
    if (!slot.asked || slot.swap != swap) return;
    const Pending f = slot;
    slot = {};
    if (!glass || glass <= last_ || glass < f.given || glass - f.given > 16 * period_) return;
    if (half_.tracking()) {
      const uint64_t gap = glass - last_;
      const uint64_t phase = gap % period_;
      const bool aligned = last_ && gap >= period_ - period_ / 12 && gap < 4 * period_ &&
                           std::min(phase, period_ - phase) <= period_ / 12;
      aligned_ = aligned ? std::min(aligned_ + 1, 4u) : 0;
    }
    last_ = glass;
    const bool sent = age && age <= glass - f.given;
    const bool sample = sent && transit && transit < age && transit <= 2 * period_;
    if (sample) {
      samples_[next_] = transit;
      next_ = (next_ + 1) % kWindow;
      if (count_ < kWindow) ++count_;
      uint64_t sorted[kWindow];
      std::copy_n(samples_, count_, sorted);
      // Lower P90. One exceptional copy cannot set the budget on its own.
      const unsigned tail = (count_ - 1) * 9 / 10;
      std::nth_element(sorted, sorted + tail, sorted + count_);
      budget_ = sorted[tail];
      missing_ = 0;
    } else if (++missing_ >= kWindow) {
      budget_ = next_ = count_ = 0;
    }
    if (f.kept != later_) return;  // in flight before the last step

    const int64_t period = period_;
    const int64_t extra = f.held ? period : 0;
    const int64_t target = f.asked + later_ * period_ + extra;
    const bool late = int64_t(glass) > target + period / 2;
    const bool estimate = sent && count_ >= 4;
    const bool reply = f.reply >= f.given && f.reply <= glass;
    const int64_t ready = estimate ? glass - age + budget_ : reply ? f.reply : glass;
    const int64_t room = target - int64_t(f.lead) - ready;
    // A late presentation is direct evidence. Predict marginal misses
    // only with recent delivery samples. Do not count an uncertain reply.
    const bool miss = late || (estimate && room < 0) || (has_slack && slack < 0);
    const int64_t reserve = period / 12;
    // Intentional time in the queue is never evidence that the normal
    // depth can be reduced, even if the feedback arrives after release.
    const bool spare = (estimate || reply) && room >= extra + period + reserve &&
                       (!has_slack || slack >= extra + period + reserve);
    votes_ = ((votes_ << 1) | unsigned(miss)) & 0x3fu;
    spare_ = !miss && spare ? std::min(spare_ + 1, 16u) : 0;
    if (later_ < most(period_) && __builtin_popcount(votes_) >= 3) {
      ++later_;
      interrupt_half_rate();
      clear_votes();
    } else if (later_ && spare_ >= 16) {
      recover_depth();
      clear_votes();
    }
  }

  uint32_t later() const { return later_; }
  uint32_t issued_depth() const { return later_ + unsigned(half_.holding()); }
  uint64_t budget_ns() const { return budget_; }

 private:
  void recover_depth() {
    --later_;
    half_.depth_recovered();
  }
  void clear_votes() { votes_ = spare_ = 0; }
  struct Pending {
    uint32_t swap, kept;
    uint64_t asked, given, lead, reply;
    bool held;
  };
  HalfRatePace half_;
  unsigned aligned_ = 0;
  static constexpr unsigned kSlots = 32, kWindow = 32;
  Pending pending_[kSlots]{};
  uint64_t samples_[kWindow]{};
  uint64_t period_ = 0, given_ = 0, last_ = 0, budget_ = 0;
  unsigned next_ = 0, count_ = 0, missing_ = 0;
  uint32_t later_ = 0, votes_ = 0, spare_ = 0;
};

}  // namespace idroid
