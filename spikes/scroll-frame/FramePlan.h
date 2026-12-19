// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <math.h>
#include <stdbool.h>

// UIKit and Core Animation use the same monotonic clock, in seconds. A
// zeroed plan starts a new drag. All estimates belong to that drag only.
enum { kWarmup = 2, kMissLimit = 3 };
typedef struct {
  double model, deadline, shift;
  double dispatch, required, recovery;
  int reason;
  unsigned ready, misses, display;
  bool sawModelWake, useDefaultWake;
  bool committing, sawDeadline, paired, finished;
} FramePlan;

static inline bool sameTime(double a, double b, double period) {
  // Allow for timestamp rounding, well below a frame at any refresh rate.
  return isfinite(period) && period > 0 && fabs(a - b) < period / 1024;
}

// Core Animation starts a frame before UIUpdateLink can identify it. Only
// predict the immediate successor of a complete update at the same rate.
static inline double startPlan(FramePlan *p, int reason, double model, double deadline,
                               double now) {
  double period = deadline - model;
  bool next = p->finished && p->reason == reason && model > period &&
              sameTime(period, p->deadline - p->model, period) &&
              fabs(model - p->deadline) < period / 2 && now < model && model - now < period;
  bool prepare = next && p->useDefaultWake;
  bool advance = next && p->ready == kWarmup && !p->recovery &&
                 (p->shift > 0 || model - now >= p->required);
  *p = (FramePlan){.model = model, .deadline = deadline, .reason = reason,
                   .required = advance || prepare ? fmin(p->required, model - now) : 0,
                   .useDefaultWake = prepare, .display = prepare ? p->display : 0,
                   .ready = next ? p->ready : 0,
                   .misses = next ? p->misses : 0,
                   .recovery = next ? p->recovery : (p->recovery > 0 ? 1 : 0),
                   .shift = advance ? period : 0};
  return p->shift;
}

// On 24B156 a DisplayLink can request dispatch exactly at model time,
// leaving no time to hit the earlier target. Learn that conflict on a
// complete update before returning UIKit's "no explicit wake" value for
// the same display and deadline. UIKit then uses its normal early wake.
static inline double scheduledWake(FramePlan *p, double deadline, unsigned display,
                                   double value) {
  double period = p->deadline - p->model;
  if (p->dispatch || !(value > 0) || !sameTime(deadline, p->deadline, period) ||
      !sameTime(value, p->model, period)) return value;
  if (p->useDefaultWake) return display == p->display ? 0 : value;
  p->sawModelWake = true;
  p->display = display;
  return value;
}

// UIKit may ask more than once while waiting for the same inputs. Keep the
// requested lead stable until dispatch. Spend at most an eighth of a
// period of input freshness, even after an unusually costly flush.
static inline double wakeupLead(FramePlan *p, double normal) {
  if (p->dispatch || !(normal > 0 && normal < p->required)) return normal;
  p->required = fmin(p->required, normal + (p->deadline - p->model) / 8);
  return p->required;
}

static inline bool matchesUpdate(const FramePlan *p, double model, double deadline,
                                 double presentation) {
  // UIKit estimates presentation one more period beyond the deadline.
  double period = p->deadline - p->model;
  return sameTime(p->model, model, period) && sameTime(p->deadline, deadline, period) &&
         fabs(presentation - deadline - period) < period / 20;
}

static inline double updateDeadline(FramePlan *p, double value) {
  if (!p->committing || p->paired) return value;
  p->sawDeadline = sameTime(value, p->deadline, p->deadline - p->model);
  return value - (p->sawDeadline ? p->shift : 0);
}

static inline double commitTime(FramePlan *p, double value) {
  if (!p->committing || !p->sawDeadline || p->paired ||
      !(value >= p->model && value <= p->deadline))
    return value;
  p->paired = true;
  return value - p->shift;
}

static inline void finishPlan(FramePlan *p, double now) {
  p->committing = false;
  if (!p->paired || p->finished || !(p->dispatch > 0 && now > p->dispatch) ||
      !isfinite(now)) return;
  p->finished = true;
  if (p->sawModelWake && p->dispatch >= p->model) p->useDefaultWake = true;
  // Reserve a quarter of the event-to-target window for delivery and
  // scheduling jitter. A costly flush may recur only every few dozen
  // updates. Give back 1% of each successful update's spare time.
  double need = (now - p->dispatch) * 4 / 3;
  p->required = fmax(need, p->required - fmax(0, p->model - now) / 100);
  if (p->shift > 0) {
    // Alternating targets skips one slot and then targets the next twice.
    // Ride out isolated misses. After a burst, require a full period of
    // spare time accumulated across consecutive healthy updates to reenter.
    p->misses = now >= p->model ? p->misses + 1 : 0;
    if (p->misses == kMissLimit) {
      p->ready = p->misses = 0;
      p->recovery = 1;
    }
    return;
  }
  if (p->model - p->dispatch < need) {
    p->ready = 0;
    if (p->recovery > 0) p->recovery = 1;
  } else {
    if (p->ready < kWarmup) ++p->ready;
    p->recovery = fmax(0, p->recovery - (p->model - now) / (p->deadline - p->model));
  }
}
