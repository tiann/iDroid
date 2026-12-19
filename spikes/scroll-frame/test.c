// SPDX-License-Identifier: GPL-3.0-or-later
// cc -std=c11 -Wall -Wextra -Werror test.c -lm -o /tmp/scroll-frame-test
#include <assert.h>
#include <stdio.h>

#include "FramePlan.h"

// Start each frame before dispatch. A normal flush uses half the available
// window. Each expected decision is checked at all three Core Animation calls.
static void frame(FramePlan *p, double model, double period, double used, bool early) {
  double deadline = model + period, shift = early ? period : 0;
  assert(sameTime(startPlan(p, 1, model, deadline, model - period * .75), shift, period));
  assert(!p->committing && !p->sawDeadline && !p->paired && !p->finished);
  assert(!matchesUpdate(p, model, deadline, deadline + 2 * period));
  assert(!matchesUpdate(p, model, deadline + period, deadline + period));
  assert(matchesUpdate(p, model, deadline, deadline + period));

  double target = model + period / 8;
  p->dispatch = model - period / 2;
  assert(updateDeadline(p, deadline) == deadline && !p->sawDeadline);
  p->committing = true;
  assert(commitTime(p, target) == target && !p->paired);
  assert(updateDeadline(p, model) == model && !p->sawDeadline);
  assert(sameTime(updateDeadline(p, deadline), deadline - shift, period));
  assert(commitTime(p, 0) == 0 && !p->paired);
  assert(isnan(commitTime(p, NAN)) && !p->paired);
  assert(commitTime(p, deadline + period) == deadline + period && !p->paired);
  assert(sameTime(commitTime(p, target), target - shift, period) && p->paired);
  assert(updateDeadline(p, deadline) == deadline && commitTime(p, target) == target);
  finishPlan(p, p->dispatch + used * period / 2);
  assert(!p->committing);
}

static void checkBudget(double period) {
  FramePlan p = {0};
  double model = 10;
  // No headroom on a cold start. An isolated fast update cannot qualify.
  double cold[] = {1.1, .5, .85, 1.2, .5, .5};
  for (size_t i = 0; i < sizeof(cold) / sizeof(cold[0]); ++i) {
    frame(&p, model, period, cold[i], false);
    model += period;
  }
  FramePlan late = p;
  assert(startPlan(&late, 1, model, model + period, model - period / 8) == 0);

  // Several isolated misses must not oscillate between the two targets.
  double work[] = {.5, 1.1, .5, 1.1, 1.2, .7, 1.2, 1.1, 1.2};
  for (size_t i = 0; i < sizeof(work) / sizeof(work[0]); ++i) {
    frame(&p, model, period, work[i], true);
    model += period;
  }
  // A short burst must not disable the entire gesture. Neither a slow
  // update nor a rate change may inherit partial recovery credit.
  assert(p.recovery == 1 && p.ready == 0);
  for (int i = 0; i < 7; ++i) {
    if (i == 4) period *= 2;
    frame(&p, model, period, i == 2 ? .95 : .25, false);
    model += period;
  }
  assert(p.recovery == 0);
  frame(&p, model, period, .5, true);
  p = (FramePlan){0};
  frame(&p, model, period, .5, false);
  frame(&p, model + period, period, .5, false);
  frame(&p, model + 2 * period, period, .5, true);
}

static void checkLead(double period) {
  FramePlan p = {0};
  double normal = period / 2;
  double t = 20;
  assert(wakeupLead(&p, normal) == normal);
  frame(&p, t, period, .5, false);
  frame(&p, t + period, period, .5, false);
  frame(&p, t + 2 * period, period, .9, true);
  t += 3 * period;
  assert(startPlan(&p, 1, t, t + period, t - .75 * period) > 0);
  assert(sameTime(wakeupLead(&p, normal), period * .6, period));
  assert(sameTime(wakeupLead(&p, normal), period * .6, period));
  assert(wakeupLead(&p, .65 * period) == .65 * period);
  assert(wakeupLead(&p, 0) == 0 && isnan(wakeupLead(&p, NAN)));
  p.dispatch = t - normal;
  assert(wakeupLead(&p, normal) == normal);
  p.committing = true;
  updateDeadline(&p, t + period);
  commitTime(&p, t);
  finishPlan(&p, t + period);
  t += period;
  assert(startPlan(&p, 1, t, t + period, t - .75 * period) > 0);
  assert(sameTime(wakeupLead(&p, normal), normal + period / 8, period));
  p.dispatch = t - normal;
  p.committing = true;
  updateDeadline(&p, t + period);
  commitTime(&p, t);
  finishPlan(&p, t - period / 3);
  for (int i = 1; i <= 64; ++i) {
    frame(&p, t + i * period, period, .5, true);
    if (i == 20) assert(p.required > normal);
  }
  t += 65 * period;
  assert(startPlan(&p, 1, t, t + period, t - .75 * period) > 0);
  assert(wakeupLead(&p, normal) == normal);
}

// Some display links only participate in every other update. The first
// late dispatch must be observed before changing a scheduling request.
static void checkAlternatingWake(double period, double t) {
  FramePlan p = {0};
  const unsigned display = 7;
  const double normal = period / 4;
  for (int i = 0; i < 8; ++i, t += period) {
    double d = t + period;
    bool explicitWake = i % 2 == 0;
    double shift = startPlan(&p, 1, t, d, t - .75 * period);
    assert((shift > 0) == (i >= 3));
    assert(scheduledWake(&p, d, display, 0) == 0);
    assert(!p.sawModelWake);
    assert(scheduledWake(&p, t, display, t) == t);
    assert(scheduledWake(&p, d, display, t - normal) == t - normal);
    assert(isnan(scheduledWake(&p, d, display, NAN)));
    if (i > 0) assert(scheduledWake(&p, d, display + 1, t) == t);
    double wake = explicitWake ? scheduledWake(&p, d, display, t) : 0;
    assert(wake == (i == 0 ? t : 0));
    if (explicitWake) assert(scheduledWake(&p, d, display, t) == wake);
    double lead = wakeupLead(&p, normal);
    assert(lead >= normal && lead <= normal + (d - t) / 8);
    p.dispatch = wake ? wake + period / 100 : t - lead;
    assert(scheduledWake(&p, d, display, t) == t);
    p.committing = true;
    assert(updateDeadline(&p, d) == d - shift);
    assert(commitTime(&p, t) == t - shift);
    finishPlan(&p, p.dispatch + period / 8);
    assert(p.finished && p.useDefaultWake);
  }
  // Do not carry the override across a cadence change or a missing update.
  for (int gap = 0; gap < 2; ++gap) {
    FramePlan next = p;
    double model = t + gap * period, d = model + (gap ? period : period / 2);
    assert(!startPlan(&next, 1, model, d, t - period / 4));
    assert(scheduledWake(&next, d, display, model) == model);
    assert(wakeupLead(&next, normal) == normal);
  }
}

static void checkUnqualifiedWake(double period) {
  const double t = 42, d = t + period;
  for (int mode = 0; mode < 3; ++mode) {
    FramePlan p = {0};
    startPlan(&p, 1, t, d, t - period / 2);
    assert(scheduledWake(&p, d, 3, t) == t);
    p.dispatch = mode == 0 ? t - period / 3 : t;
    p.committing = true;
    updateDeadline(&p, d);
    if (mode != 1) commitTime(&p, t);
    if (mode != 2) finishPlan(&p, t + period / 4);
    assert(!startPlan(&p, 1, d, d + period, t + period / 3));
    assert(scheduledWake(&p, d + period, 3, d) == d);
  }
}

static void checkContinuity(void) {
  const double slow = 1.0 / 60, fast = 1.0 / 120;
  FramePlan p = {0};
  double t = 100;
  for (int i = 0; i < 3; ++i, t += slow) frame(&p, t, slow, .5, i == 2);
  for (int i = 0; i < 3; ++i, t += fast) frame(&p, t, fast, .5, i == 2);

  // Relearn after a gap, unknown update, missing setter or invalid clock.
  const double d = t + fast;
  FramePlan next = p;
  assert(startPlan(&next, 1, d, d + fast, d - fast / 2) == 0);
  next = p;
  assert(startPlan(&next, 2, t, d, t - fast / 2) == 0);
  next = p;
  assert(startPlan(&next, 1, t, d, t + 2 * fast) == 0);
  next = p;
  assert(startPlan(&next, 1, t, d, t) == 0);
  next = p;
  assert(startPlan(&next, 1, t, NAN, t) == 0);
  next = p;
  assert(startPlan(&next, 1, t, t, t) == 0);
  next = p;
  assert(startPlan(&next, 1, t, d, NAN) == 0);
  for (int missing = 0; missing < 5; ++missing) {
    next = p;
    assert(startPlan(&next, 1, t, d, t - fast / 2) > 0);
    if (missing != 0) next.dispatch = t - fast / 3;
    next.committing = true;
    if (missing != 1) updateDeadline(&next, d);
    if (missing != 2) commitTime(&next, t);
    if (missing != 3) finishPlan(&next, missing == 4 ? NAN : t);
    assert(!next.finished);
    frame(&next, d, fast, .5, false);
    frame(&next, d + fast, fast, .5, false);
    frame(&next, d + 2 * fast, fast, .5, true);
  }
}

int main(void) {
  const int rates[] = {30, 60, 90, 120, 144, 240};
  for (size_t i = 0; i < sizeof(rates) / sizeof(rates[0]); ++i) {
    checkBudget(1.0 / rates[i]);
    checkLead(1.0 / rates[i]);
    checkAlternatingWake(1.0 / rates[i], 20);
    checkAlternatingWake(1.0 / rates[i], 1000000);
    checkUnqualifiedWake(1.0 / rates[i]);
  }
  checkContinuity();
  puts("Scroll frame timing checks passed");
}
