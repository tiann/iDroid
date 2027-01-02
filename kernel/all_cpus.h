// SPDX-License-Identifier: GPL-3.0-or-later

// The CPUs a program is started on (--all-cpus).
//
// Android's vendors hold an app's threads to the fast CPUs for the moment it opens. What the app
// starts in that moment inherits the affinity, and nobody takes it back: that is meant for the
// app's threads, and these are other processes. iOS then has the fast CPUs alone for as long as it
// runs, a hundred processes on them beside SpringBoard, with the efficiency CPUs idle. (Seen on
// HyperOS: CPUs 4-7 of a Dimensity 8300 in about half of the starts.)
//
// fwprep's PACGA question (tools/fwprep/pacga_linux_arm64.go) has to go to the same CPUs.
//
// Only when asked: an affinity can also be somebody's choice (taskset; the app's own on a phone
// with faulty CPUs, Pin.java). A cpuset keeps its say, as Linux applies it to whatever is asked.
#pragma once

#include <sched.h>

#include <cerrno>
#include <cstring>

namespace idroid::all_cpus {

struct Affinity {
  int (*get)(pid_t, size_t, cpu_set_t*) = sched_getaffinity;
  int (*set)(pid_t, size_t, const cpu_set_t*) = sched_setaffinity;
};

struct Taken {
  int before = 0, after = 0;  // how many CPUs; 0 where Linux did not say
  int error = 0;
  bool widened() const { return !error && after > before; }
};

// For the calling thread, which later threads and processes inherit it from: before those that matter.
inline Taken take(const Affinity& sys = {}) {
  Taken t;
  cpu_set_t was, now, all;
  if (sys.get(0, sizeof was, &was)) {
    t.error = errno;
    return t;
  }
  t.before = t.after = CPU_COUNT(&was);
  memset(&all, 0xff, sizeof all);  // (Linux drops those that are not there or not allowed)
  if (sys.set(0, sizeof all, &all)) t.error = errno;
  else if (sys.get(0, sizeof now, &now)) t.error = errno;
  else t.after = CPU_COUNT(&now);
  return t;
}

}  // namespace idroid::all_cpus
