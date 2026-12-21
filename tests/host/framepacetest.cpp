// SPDX-License-Identifier: GPL-3.0-or-later

// Host test of the display's pace (kernel/frame_pace.h): how many refreshes after the one it
// asked for a swap's picture is shown, as the frames' way to the screen gets longer and shorter.
//   scripts/test-host.sh
#include <cstdint>
#include <cstdio>

#include "../../kernel/frame_pace.h"
#include "../../kernel/frame_phase.h"
#include "../../kernel/gpu_link.h"

namespace {

int failures;

void check(bool ok, const char* what) {
  printf("%s %s\n", ok ? "ok" : "FAIL", what);
  if (!ok) ++failures;
}

using idroid::FramePace;

constexpr uint64_t kMs = 1000000;
constexpr uint64_t k60 = 1000000000ull / 60, k120 = 1000000000ull / 120;
constexpr uint64_t kLead = 10 * kMs;
constexpr uint64_t k144 = 1000000000ull / 144;

// Give each feedback record a distinct target. The fake host sends at a
// specified distance from the original latch. Presentation can be late even
// when the buffer was ready early.
struct Stream {
  FramePace pace;
  uint64_t period, beat = 1000000000ull;
  uint32_t swap = 0;
  explicit Stream(uint64_t p) : period(p) {}

  uint64_t issue() {
    beat += period;
    return pace.not_before(++swap, beat + period + kLead, beat, kLead, period);
  }
  void frame(uint64_t before, uint64_t copy, unsigned late = 0, bool feedback = true) {
    const auto target = issue() + period / 4;
    const auto sent = beat + period - before;
    const auto glass = target + late * period;
    pace.returned(swap, sent + copy);
    pace.shown(swap, glass, feedback ? glass - sent : 0, feedback ? copy : 0);
  }
};

// A deliberately short, deterministic route to the screen. A hold moves
// the feedback timestamp, but never the compositor's next request.
struct HalfStream {
  FramePace pace;
  uint64_t period = k144, now = 1000000000ull, target = 0;
  uint32_t swap = 0;
  bool enabled = true, feedback = true;

  unsigned frame(unsigned ticks, int64_t phase = 0, int64_t drift = 0) {
    now += ticks * period;
    const uint64_t asked = now + period / 2 + phase;
    target = pace.not_before(++swap, asked, now, period / 10, period, enabled) + period / 4;
    const auto depth = pace.issued_depth();
    if (feedback) pace.shown(swap, target + drift, period / 3, period / 10, false, 0, period);
    return depth;
  }
  unsigned warm() {
    for (int i = 0; i < 16; ++i) frame(2);
    frame(3);
    frame(1);
    frame(3);
    return frame(1);
  }
};

void half_rate_tests() {
  for (const auto period : {k120, k144, uint64_t{1000000000} / 165}) {
    HalfStream s;
    s.period = period;
    check(s.warm() == 1 && !s.pace.later(), "alternating short and long requests select one extra refresh");
    bool steady = true;
    for (unsigned ticks : {2, 2, 3, 2, 1, 3, 1, 2, 3, 1}) {
      const auto before = s.target;
      s.frame(ticks);
      steady &= s.target == before + 2 * period && s.pace.later() == 0;
    }
    check(steady, "either phase keeps each picture two refreshes without changing delivery depth");
    const auto budget = s.pace.budget_ns();
    s.pace.interrupt_half_rate();
    check(!s.pace.issued_depth() && budget && s.pace.budget_ns() == budget,
          "an untimed swap discards the phase but retains the delivery budget");
    s.warm();
    s.feedback = false;
    for (int i = 0; i < 6; ++i) s.frame(2);
    check(!s.pace.issued_depth(), "missing feedback releases the held phase");
  }
  {
    HalfStream s;
    s.enabled = false;
    check(!s.warm(), "ordinary pacing makes no change to a half-rate stream");
    s.enabled = true;
    s.feedback = false;
    check(!s.warm(), "requests alone cannot start a hold");
    s.feedback = true;
    s.period = 1000000000ull / 90;
    check(!s.warm(), "a slower screen stays unmodified");
    s.period = k120;
    s.warm();
    s.period = k60;
    check(!s.frame(2), "a refresh change discards the extra refresh");
  }
  {
    HalfStream s;
    s.period = k120;
    s.warm();
    s.feedback = false;
    s.frame(2);
    s.pace.shown(s.swap, s.target, 0, 0, false, 0, k60);
    check(!s.pace.issued_depth(), "a physical switch to 60 Hz clears the hold with a fixed 120 Hz guest");
    s.feedback = true;
    check(!s.frame(3) && !s.frame(1) && s.warm(), "a matching display must qualify again after a rate change");
    s.feedback = false;
    s.frame(2);
    s.pace.shown(s.swap, s.target, 0, 0);
    check(!s.pace.issued_depth(), "an unavailable live period clears the hold");
    s.feedback = true;
    const bool held = s.warm();
    s.pace.shown(s.swap, 0, 0, 0, false, 0, k60);
    check(held && !s.pace.issued_depth(), "a cap reported with an untimed or retired swap clears the hold");
  }
  for (const uint64_t panel : {uint64_t{0}, k60, k120 + 9000}) {
    // All presentations lie on both grids. Each short request reaches
    // the glass one guest tick late at 60 Hz. A normal step is allowed.
    HalfStream s;
    s.period = k120;
    s.feedback = false;
    bool held = false;
    for (int i = 0; i < 64; ++i) {
      held |= s.frame(i % 2 ? 1 : 3) > s.pace.later();
      const uint64_t glass = s.now + k120 / 2 + (i % 2 ? k120 : 0);
      s.pace.shown(s.swap, glass, 0, 0, false, 0, panel);
    }
    check(held == (panel == k120 + 9000),
          "only a matching live period qualifies, including a slightly fractional 120 Hz");
  }
  {
    HalfStream s;
    bool unchanged = true;
    for (int i = 0; i < 64; ++i) unchanged &= s.frame(2) == 0;
    for (int i = 0; i < 64; ++i) unchanged &= s.frame(i % 2 ? 1 : 2) == 0;
    for (int i = 0; i < 64; ++i) unchanged &= s.frame(i % 2 ? 2 : 3) == 0;
    check(unchanged, "constant half rate and regular pulldowns never arm a hold");
    s.warm();
    bool distinct = true;
    for (int i = 0; i < 10; ++i) {
      const auto before = s.target;
      distinct &= s.frame(1) == 1 && s.target == before + s.period;
    }
    const auto before = s.target;
    check(distinct && !s.frame(2) && s.target == before + s.period,
          "full-rate burst drains the extra refresh without targeting a refresh twice");
  }
  {
    HalfStream s;
    s.warm();
    for (int i = 0; i < 120; ++i) s.frame(2);
    check(s.pace.issued_depth() == 1, "brief steady stretches preserve the phase");
    for (int i = 0; i < 32; ++i) s.frame(2);
    check(!s.pace.issued_depth(), "two seconds without a phase change releases the extra refresh");
    s.warm();
    check(!s.frame(4), "a stall resets tracking");
    s.warm();
    check(!s.frame(2, s.period / 4), "a fractional request breaks the cadence");
    s.warm();
    check(!s.pace.not_before(++s.swap, 0, s.now, kLead, s.period, true) && !s.pace.issued_depth(),
          "missing timestamps clear a hold");
  }
  {
    HalfStream s, ordinary;
    ordinary.enabled = false;
    bool unaligned = false;
    for (int i = 0; i < 64; ++i) {
      const auto drift = i % 2 ? s.period / 4 : 0;
      s.frame(i % 2 ? 1 : 3, 0, drift);
      ordinary.frame(i % 2 ? 1 : 3, 0, drift);
      unaligned |= s.pace.issued_depth() != s.pace.later() || s.target != ordinary.target;
    }
    check(!unaligned, "off-grid display feedback cannot confirm high-refresh pacing");
    s.warm();
    s.now -= 3 * s.period;
    check(!s.frame(2), "backwards time invalidates a hold");
  }
  struct Recovery {
    unsigned gap;
    bool idle;
  };
  for (auto [gap, idle] : {Recovery{1, false}, {2, false}, {3, false}, {2, true}}) {
    // First force one ordinary step, then arm a hold. Vary the request
    // gap when 16 safe replies recover the step. Also test the earlier
    // recovery after four safe replies and a four-tick queue gap.
    constexpr unsigned kFull = 33;
    const unsigned lag = idle ? 4 : 3, recover = kFull + (idle ? 3 : 15) + lag;
    const uint64_t advance = idle ? 2 * k144 : k144 / 2;
    FramePace ordinary, smooth;
    uint64_t glass[2][4]{}, asked = 1000000000;
    bool recovered = true, armed = false;
    for (unsigned i = 1; i <= 80; ++i) {
      unsigned ticks = i <= 6 ? 2 : i < kFull ? (i % 2 ? 3 : 1) : 1;
      if (i == recover) ticks = gap;
      if (i == recover + 1 && gap > 1) ticks = 2;
      const auto previous = glass[1][(i - 1) % lag];
      asked += ticks * k144;
      const uint64_t given = idle && i >= recover ? asked : asked - advance;
      for (unsigned j : {0u, 1u}) {
        auto& pace = j ? smooth : ordinary;
        auto& due = glass[j][i % lag];
        if (i > lag) pace.shown(i - lag, due, 0, 0, false, 0, k144);
        due = pace.not_before(i, asked, given, k144 / 10, k144, j != 0) + k144 / 4;
        if (i <= 3) due += k144;
        pace.returned(i, given + (i < kFull ? advance : k144 / 10));
      }
      if (i == kFull - 1) armed = smooth.later() == 1 && smooth.issued_depth() == 2;
      if (i == recover && gap > 1)
        check(glass[1][i % lag] == previous + k144, "recovery leaves a distinct refresh for the next picture");
      if (i >= kFull) {
        const bool carry = i < recover || gap == 1 || (i == recover && gap == 2);
        recovered &= ordinary.later() == unsigned(i < recover) && smooth.later() == ordinary.later() &&
                     glass[1][i % lag] == glass[0][i % lag] + (carry ? k144 : 0);
      }
    }
    check(armed, "a half-rate hold can coexist with an ordinary delivery step");
    check(recovered, "ordinary depth recovers on schedule and the carry drains at the first available gap");
  }
  {
    Stream heavy(k144);
    for (int i = 0; i < 24; ++i) heavy.frame(k144 / 2, k144 / 8, 1);
    const unsigned cap = FramePace::most(k144);
    bool limited = heavy.pace.later() == cap;
    for (int i = 0; i < 64; ++i) {
      heavy.beat += (i % 2 ? 3 : 1) * k144;
      const uint64_t target = heavy.beat + k144 + kLead;
      const auto t = heavy.pace.not_before(++heavy.swap, target, heavy.beat, kLead, k144, true);
      limited &= t + k144 / 4 == target + cap * k144 && heavy.pace.issued_depth() == cap;
    }
    check(limited, "half-rate smoothing cannot exceed the maximum queue depth");
  }
  {
    HalfStream s;
    s.warm();
    const auto before = s.target;
    const auto early = s.now + s.period / 2 + s.period;
    const auto due = s.pace.not_before(++s.swap, early, s.now, s.period / 10, s.period, true) + s.period / 4;
    s.now += s.period;
    check(due == before + s.period && !s.frame(2) && s.target == before + 2 * s.period,
          "a repeated queue timestamp drains the hold without reusing a refresh");
  }
  {
    FramePace queue;
    uint64_t time = 1000000000, last = 0;
    uint64_t issued[4]{}, sent[4]{};
    bool bounded = true;
    unsigned held = 0;
    for (unsigned i = 1; i < 4096; ++i) {
      const unsigned at = i % 4;
      if (i > 4) queue.shown(i - 4, issued[at], issued[at] - sent[at], k144 / 8, false, 0, k144);
      const unsigned phase = i % 128;
      const unsigned ticks = phase < 64 ? (i % 2 ? 1 : 3) : phase < 96 ? 1 : phase == 96 ? 5 : 2;
      time += ticks * k144;
      sent[at] = time - kLead - k144;
      issued[at] = queue.not_before(i, time, sent[at], kLead, k144, true) + k144 / 4;
      bounded &= issued[at] >= last + k144 && issued[at] >= time && issued[at] <= time + k144 &&
                 issued[at] == time + queue.issued_depth() * k144 && queue.later() == 0;
      held += issued[at] > time;
      last = issued[at];
    }
    check(bounded && held, "delayed feedback across half speed, full speed and pauses preserves order");
  }
}

}  // namespace

int main() {
  half_rate_tests();
  {
    using namespace idroid::gpulink;
    Shown out[kShownMax]{};
    for (unsigned flags = 0; flags <= (kTimeline | kTransit | kPanelPeriod); ++flags) {
      const unsigned stride = shown_stride(flags);
      const unsigned count = (kScalars - 1) / stride;
      Reply rp{};
      rp.out[0] = count;
      rp.scalars_out = 1 + count * stride;
      for (unsigned i = 1; i < rp.scalars_out; ++i) rp.out[i] = i;
      const uint64_t panel = (flags & kPanelPeriod) ? k144 : 0;
      for (unsigned i = 0; i < count; ++i) rp.out[1 + stride * i] |= panel << 32;
      const auto& last = out[count - 1];
      const unsigned start = 1 + (count - 1) * stride;
      check(read_shown(rp, out, kShownMax) == int(count) && last.swap == start &&
                last.panel_period_ns == panel &&
                last.glass_ns == start + 1 && last.lead_ns == start + 2 &&
                last.budget == (stride >= 4 ? start + 3 : 0) &&
                last.delivery == ((flags & kTransit) ? start + 4 : 0),
            "decode a full batch of presentation feedback");
      --rp.scalars_out;
      check(read_shown(rp, out, kShownMax) == -1, "reject a truncated batch");
    }
    Reply rp{};
    rp.out[0] = kShownMax + 1;
    rp.scalars_out = kScalars;
    check(read_shown(rp, out, kShownMax) == -1, "reject an oversized count");
  }
  check(FramePace::most(k60) == 1, "at 60 Hz a picture is kept one refresh at most");
  check(FramePace::most(1000000000ull / 90) == 2, "at 90 Hz two");
  check(FramePace::most(k120) == 3, "at 120 Hz three: the same two sixtieths from the beat");
  check(FramePace::most(k120 + 20000) == 3, "a period a little over its nominal one is the same rate's");
  check(FramePace::most(1000000000ull / 240) == FramePace::kDeepest, "and no more than kDeepest");
  check(FramePace::most(1000000000ull / 50) == 0, "at 50 Hz none: a second refresh ends past the two sixtieths");
  check(FramePace::most(1000000000ull / 30) == 0, "nor at 30 Hz, where the refresh asked for is all of them");
  check(FramePace::most(1000000000ull / 24) == 0, "nor on a slower screen");
  check(FramePace::most(0) == 0, "no period, no pace");

  {
    FramePace pace;
    check(!pace.not_before(1, 50 * kMs, 40 * kMs, kLead, 0), "no period, no timing");
    check(!pace.not_before(2, 50 * kMs, 40 * kMs, 0, k60), "no latch lead, no timing");
    check(!pace.not_before(3, 0, 40 * kMs, kLead, k60), "untimed swap stays untimed");
    check(!pace.budget_ns(), "no device constant before the first sample");
  }
  for (const auto p : {k60, k120}) {
    Stream s(p);
    const auto first = s.issue();
    check(first == s.beat + p + kLead - p / 4, "quarter-period tolerance");
    for (int i = 0; i < 40; ++i) s.frame(p / 2, p / 16);
    check(!s.pace.later() && s.pace.budget_ns() == p / 16, "light delivery learns real transit");
    s.frame(p / 2, p, 1);
    check(!s.pace.later() && s.pace.budget_ns() == p / 16, "one stall cannot raise budget or depth");
    for (int i = 0; i < 8; ++i) s.frame(p / 2, p / 16);
    s.frame(p / 2, p / 16, 1);
    s.frame(p / 2, p / 16, 1);
    check(!s.pace.later(), "two misses are not enough");
    s.frame(p / 2, p / 16, 1);
    check(s.pace.later() == 1, "three late presentations add one refresh");
    for (int i = 0; i < 32; ++i) s.frame(p / 8, p / 16);
    check(s.pace.later() == 1, "borderline earlier deadlines retain the step");
    for (int i = 0; i < 15; ++i) s.frame(p / 2, p / 16);
    check(s.pace.later() == 1, "do not drop a step prematurely");
    s.frame(p / 2, p / 16);
    check(!s.pace.later(), "16 safe frames recover during motion");
    for (int i = 0; i < 40; ++i) s.frame(p / 4, p / 3);
    check(s.pace.budget_ns() == p / 3 && s.pace.later() == 1,
          "higher measured cost changes the predicted deadline");
    for (int i = 0; i < 6; ++i) s.frame(3 * p / 4, p / 4);
    s.beat += 4 * p;
    s.issue();
    check(!s.pace.later(), "ample headroom permits recovery at a pause");
    for (int i = 0; i < 40; ++i) s.frame(p / 2, p / 16, 0, false);
    check(!s.pace.budget_ns(), "old host replies never masquerade as transit");
    for (int i = 0; i < 3; ++i) s.frame(p / 2, p / 16, 1, false);
    check(s.pace.later() == 1, "old host still reports late presentations");
    for (int i = 0; i < 18; ++i) s.frame(p / 2, p / 16, 0, false);
    check(!s.pace.later(), "old host can recover with repeated early replies");
    for (int i = 0; i < 40; ++i) s.frame(p / 4, p / 8, 1);
    check(s.pace.later() == FramePace::most(p), "a sustained overload respects the cap");
    s.beat += 150 * p;
    s.issue();
    check(!s.pace.later() && !s.pace.budget_ns(), "a long idle expires the estimate and tier");
  }
  {
    Stream s(k120);
    for (int i = 0; i < 12; ++i) s.frame(k120 / 4, k120 / 8, 1);
    check(s.pace.later() == 3, "120 Hz reaches three steps under persistent misses");
    // The first on-time frame shares the last late frame's presentation.
    s.frame(k120 / 2, k120 / 8);
    for (int i = 0; i < 15; ++i) s.frame(k120 / 2, k120 / 8);
    check(s.pace.later() == 3, "a repeated glass timestamp cannot count toward recovery");
    s.frame(k120 / 2, k120 / 8);
    check(s.pace.later() == 2, "recover one step per window");
    s.period = k60;
    s.issue();
    check(!s.pace.budget_ns() && !s.pace.later(), "rate switch discards old samples");
    s.pace.shown(s.swap - 1, s.beat + k60, kLead, kMs);
    check(!s.pace.budget_ns(), "stale rate feedback cannot retrain");
  }
  {
    Stream s(k60);
    const uint64_t glass = s.issue() + k60 / 4;
    s.pace.shown(s.swap + 1, glass, kLead, kMs);
    check(!s.pace.budget_ns(), "unknown swap ignored");
    s.pace.shown(s.swap, glass, kLead, kMs);
    s.pace.shown(s.swap, glass + k60, kLead, 2 * kMs);
    check(s.pace.budget_ns() == kMs, "duplicate feedback ignored");
    s.issue();
    s.pace.shown(s.swap, glass + k60, kMs, kLead);
    check(s.pace.budget_ns() == kMs, "invalid timing order ignored");
    for (int i = 0; i < 3; ++i) {
      const auto target = s.issue() + k60 / 4;
      s.pace.shown(s.swap, target, kLead + 3 * kMs, kMs, true, -1);
    }
    check(s.pace.later() == 1, "timeline deadlines also report sustained pressure");
  }
  {
    Stream s(k120);
    // Queue six frames before any feedback comes back. The last three
    // still target the old depth when the first three trigger a step.
    uint64_t targets[6];
    for (auto& t : targets) t = s.issue() + k120 / 4;
    for (unsigned i = 0; i < 6; ++i)
      s.pace.shown(i + 1, targets[i], kLead + k120 / 2, k120 / 8, true, -1);
    check(s.pace.later() == 1, "in-flight feedback cannot force a second step");
    s.beat += 4 * k120;
    s.issue();
    check(s.pace.later() == 1, "a pause alone does not prove there is headroom");
  }
  {
    Stream s(k60);
    for (int i = 0; i < 9; ++i) {
      const auto glass = s.issue() + k60 / 4;
      s.pace.shown(s.swap, glass, kLead + k60 / 2, k60 / 8, true, i % 4 ? kMs : -1);
    }
    check(!s.pace.later(), "misses outside the last six frames expire");
    const auto glass = s.issue() + k60 / 4;
    s.pace.shown(s.swap, glass, kLead + k60 / 2, k60 / 8, true, -1);
    check(s.pace.later() == 1, "three nonconsecutive misses in six frames raise depth");
  }
  {
    Stream s(1000000000ull / 30);
    for (int i = 0; i < 50; ++i) s.frame(kMs, 2 * kMs, 1);
    check(s.pace.later() == 0, "a slow screen never adds delay");
  }

  // Closed loop: if only W of lead is needed, the spare time is L-W.
  for (uint64_t period : {k60, k120}) {
    idroid::FramePhase phase;
    const uint64_t measured = period * 9 / 10;
    uint64_t now = 1000000000;
    auto frame = [&](int64_t needed, bool valid = true) {
      now += period;
      const int64_t slack = int64_t(phase.lead(measured)) - needed;
      phase.observe(now, period, measured, slack, valid);
    };
    for (int i = 0; i < 31; ++i) frame(period / 5);
    check(phase.lead(measured) == measured, "phase waits for a full window");
    frame(period / 5);
    check(phase.lead(measured) == measured - period / 12, "first phase step is bounded");
    for (int i = 0; i < 80; ++i) frame(period / 5);
    const uint64_t steady = phase.lead(measured);
    check(steady >= period / 4 && steady <= period / 2, "slack moves the beat later with a margin");
    for (uint64_t stamp : {now, now - period}) {
      auto copy = phase;
      copy.observe(stamp, period, measured, 0, true);
      check(copy.lead(measured) == steady, "duplicate or stale feedback keeps the learned phase");
    }
    frame(period);
    for (int i = 0; i < 40; ++i) frame(period / 5);
    check(phase.lead(measured) == steady, "one spike cannot hold the phase back");
    now += period * 10;
    frame(period / 5);
    check(phase.lead(measured) == steady, "a short idle retains the learned phase");
    for (int i = 0; i < 64; ++i) frame(i % 2 ? period / 3 : period / 12);
    check(phase.lead(measured) > steady, "jitter adds headroom");
    for (int i = 0; i < 64; ++i) frame(period * 4 / 5);
    check(phase.lead(measured) >= period * 4 / 5 && phase.lead(measured) <= measured,
          "a sustained heavier load increases lead up to the measured ceiling");
    for (int i = 0; i < 80; ++i) frame(period / 5);
    for (int i = 0; i < 32; ++i) frame(0, false);
    check(phase.lead(measured) == measured, "missing or mismatched timelines restore the measured lead");
    for (int i = 0; i < 80; ++i) frame(period / 5);
    phase.observe(now + period, period / 2, measured / 2, 0, true);
    check(phase.lead(measured / 2) == measured / 2, "refresh change discards the old phase");
  }

  printf("%s\n", failures ? "FAILED" : "done");
  return failures ? 1 : 0;
}
