// SPDX-License-Identifier: GPL-3.0-or-later

// The host's part of each frame, timed against the panel's refresh for Android's performance
// hints (APerformanceHint, API 33).
//
// A frame of the compositor's crosses this process in stages: its command buffers, which the
// library takes from the guest, turns into Vulkan work and submits; their completion, which
// the guest's swap waits for; and the swap's present, whose surface the window draws. Each stage
// is short, and each runs on a thread of this process that wakes for it, on a CPU the kernel's
// governor keeps slow while each thread's load looks light. The compositor draws into two
// surfaces, and starts a frame only once the frame two before is off its surface: where the
// stages add up to more than a refresh, the next frame starts a refresh late.
//
// So this process keeps one hint session of its threads, the way a game's renderer does, and
// reports for each present the window drew how long the frame took from the compositor's swap
// (ikernel's SwapEnd) to the window's picture of it, with the panel's refresh period as the
// target. Android raises the session's threads' clamps while frames take longer and lowers
// them as frames fit; with no frames nothing is reported, and the boost lapses. A Pixel 11 Pro
// (PowerVR CXTP-48-1536) dragging its Home Screen at 120 Hz showed 83 to 93 frames a second
// with no session (--no-frame-hint) and 100 to 109 with one over this process's threads
// (**measured** 2026-12-11, docs/gpu/powervr.md); one over a single stage's threads did little,
// one of no thread of this process's (the GPU's headroom alone) nothing, and one over the
// compositor's threads in the guest no more than this one.
//
// Android limits the threads one session may hold: MaxGraphicsPipelineThreadsCount, which
// `dumpsys performance_hint` shows and APerformanceHint_getMaxGraphicsPipelineThreadsCount
// (API 36, NDK r30's header) returns. Where that is smaller than this process's thread count — 5
// on a Mali-G720, against the 46 this process had at its first frame — a session over all of
// them is refused, and the feature would do nothing at all. So a session takes at most that
// many of them, the thread reporting the frame first and this host's own (its display link, its
// service, the calls) before the library's (its compile pool and queues, which wait on those
// calls). Where the platform has no such call (before API 36), a refused session is asked for
// again over half its threads, down to one, and the most that was taken is the most asked for
// while this process's threads stand: one over five present threads beats none, and it grows
// again only when the thread set does.
//
// The session's threads are this process's, all of them: each guest process's work runs on
// threads of its own, which come and go with it. They are read again at most once a second,
// as frames are reported, and a changed set replaces the session's (setThreads, API 34; before
// it a new session), or is asked for over fewer where the service refuses it. Where the device
// has no hint service (before API 33, or a manager or session refused) nothing is reported, and
// the host runs as it would without.
#pragma once
#include <dirent.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <time.h>
#include <unistd.h>

#include <algorithm>
#include <mutex>
#include <vector>

class FrameHint {
  using GetManager = void* (*)();
  using CreateSession = void* (*)(void* manager, const int32_t* tids, size_t size, int64_t target_ns);
  using UpdateTarget = int (*)(void* session, int64_t target_ns);
  using ReportActual = int (*)(void* session, int64_t actual_ns);
  using CloseSession = void (*)(void* session);
  using SetThreads = int (*)(void* session, const pid_t* tids, size_t size);
  using MaxThreads = int (*)(void* manager);

 public:
  // The hint service's functions, this process's threads and clock, and which of those threads
  // are the library's: the platform's below, a test's where it gives them.
  struct Seams {
    std::vector<int32_t> (*threads)() = nullptr;
    int64_t (*now)() = nullptr;
    int32_t (*self)() = nullptr;
    bool (*library_thread)(int32_t tid) = nullptr;
    GetManager get_manager = nullptr;
    CreateSession create = nullptr;
    UpdateTarget update_target = nullptr;
    ReportActual report = nullptr;
    CloseSession close = nullptr;
    SetThreads set_threads = nullptr;
    MaxThreads max_threads = nullptr;
  };

  // `say` writes a line of the host's log.
  explicit FrameHint(void (*say)(const char* fmt, ...)) : say_(say) { defaults(); }

  // A test's: the service and the process as `seams` gives them, with `manager` its own.
  FrameHint(void (*say)(const char* fmt, ...), const Seams& seams, void* manager)
      : say_(say), seams_(seams), manager_(manager) {
    defaults();
    loaded_ = true;
    limit_ = platform_limit();
  }

  // A frame the window drew, `actual_ns` after the compositor's swap, against a refresh of
  // `period_ns`. Nothing for a time of none, or a frame that took a second or more (a guest
  // that stood still, not a frame).
  void report(int64_t actual_ns, int64_t period_ns) {
    if (actual_ns <= 0 || period_ns <= 0 || actual_ns >= kSecondNs) return;
    std::lock_guard<std::mutex> hold(lock_);
    if (!load()) return;
    const int64_t now = seams_.now();
    if (now - threads_at_ >= kSecondNs) update_threads(now);
    if (!session_) return;
    if (period_ns != target_ns_ && seams_.update_target(session_, period_ns) == 0) target_ns_ = period_ns;
    seams_.report(session_, actual_ns);
    note(now, actual_ns);
  }

 private:
  static constexpr int64_t kSecondNs = 1000000000;
  static constexpr size_t kTimes = 256;  // the frames of a second the summary's median is of

  // What a test leaves out: the platform's own.
  void defaults() {
    if (!seams_.threads) seams_.threads = &FrameHint::process_threads;
    if (!seams_.now) seams_.now = &FrameHint::now_ns;
    if (!seams_.self) seams_.self = &FrameHint::self_tid;
    if (!seams_.library_thread) seams_.library_thread = &FrameHint::library_thread;
  }

  static int64_t now_ns() {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<int64_t>(ts.tv_sec) * kSecondNs + ts.tv_nsec;
  }

  static int32_t self_tid() { return static_cast<int32_t>(syscall(SYS_gettid)); }

  // Whether `tid` is one of the library's threads, which wait on the host's calls: its compile
  // pool's and queues' (`reims-vgpu.*`, cut to the 15 bytes a thread's name keeps).
  static bool library_thread(int32_t tid) {
    char path[48];
    snprintf(path, sizeof path, "/proc/self/task/%d/comm", tid);
    char comm[16] = {};
    const int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return false;
    const ssize_t n = read(fd, comm, sizeof comm - 1);
    close(fd);
    return n > 0 && strncmp(comm, "reims-vgpu", 10) == 0;
  }

  // Whether the hint service's functions and manager are here: looked up once.
  bool load() {
    if (loaded_) return manager_ != nullptr;
    loaded_ = true;
    void* lib = dlopen("libandroid.so", RTLD_NOW);
    if (!lib) return false;
    auto get_manager = reinterpret_cast<GetManager>(dlsym(lib, "APerformanceHint_getManager"));
    seams_.create = reinterpret_cast<CreateSession>(dlsym(lib, "APerformanceHint_createSession"));
    seams_.update_target = reinterpret_cast<UpdateTarget>(dlsym(lib, "APerformanceHint_updateTargetWorkDuration"));
    seams_.report = reinterpret_cast<ReportActual>(dlsym(lib, "APerformanceHint_reportActualWorkDuration"));
    seams_.close = reinterpret_cast<CloseSession>(dlsym(lib, "APerformanceHint_closeSession"));
    seams_.set_threads = reinterpret_cast<SetThreads>(dlsym(lib, "APerformanceHint_setThreads"));
    // API 36's: no such call before it, and no limit to keep to.
    seams_.max_threads =
        reinterpret_cast<MaxThreads>(dlsym(lib, "APerformanceHint_getMaxGraphicsPipelineThreadsCount"));
    if (!get_manager || !seams_.create || !seams_.update_target || !seams_.report || !seams_.close) {
      say_("the frame hint: this Android has no performance hints");
      return false;
    }
    manager_ = get_manager();
    if (!manager_) {
      say_("the frame hint: no performance hint manager");
      return false;
    }
    limit_ = platform_limit();
    return true;
  }

  // The platform's cap on a session's threads, or 0 where it has no such call.
  size_t platform_limit() {
    if (!seams_.max_threads || !manager_) return 0;
    const int max = seams_.max_threads(manager_);
    return max > 0 ? static_cast<size_t>(max) : 0;
  }

  // This process's threads, in order.
  static std::vector<int32_t> process_threads() {
    std::vector<int32_t> tids;
    DIR* dir = opendir("/proc/self/task");
    if (!dir) return tids;
    while (dirent* e = readdir(dir))
      if (e->d_name[0] >= '0' && e->d_name[0] <= '9') tids.push_back(atoi(e->d_name));
    closedir(dir);
    std::sort(tids.begin(), tids.end());
    return tids;
  }

  // The threads a session should take, of this process's: this host's own (its display link, its
  // service, the calls) before the library's workers (its compile pool and queues, which wait on
  // those calls), the thread reporting the frame first of the new ones, and no more than the
  // platform takes. The session's own stay: a new host thread takes a library worker's place, so
  // a set that grows does not take another present thread every second.
  std::vector<int32_t> preferred(const std::vector<int32_t>& tids) {
    std::vector<int32_t> host, library;
    for (int32_t tid : tids) (seams_.library_thread(tid) ? library : host).push_back(tid);
    auto held = [&](int32_t tid) { return std::find(tids_.begin(), tids_.end(), tid) != tids_.end(); };
    std::vector<int32_t> held_host, fresh_host, held_library, fresh_library;
    for (int32_t tid : host) (held(tid) ? held_host : fresh_host).push_back(tid);
    for (int32_t tid : library) (held(tid) ? held_library : fresh_library).push_back(tid);
    auto self = std::find(fresh_host.begin(), fresh_host.end(), seams_.self());
    if (self != fresh_host.end()) std::rotate(fresh_host.begin(), self, self + 1);
    std::vector<int32_t> chosen;
    for (const auto* list : {&held_host, &fresh_host, &held_library, &fresh_library})
      chosen.insert(chosen.end(), list->begin(), list->end());
    if (limit_ && chosen.size() > limit_) chosen.resize(limit_);
    // The order of the call only: the service takes a set, and the reporting thread watches
    // the present.
    self = std::find(chosen.begin(), chosen.end(), seams_.self());
    if (self != chosen.end()) std::rotate(chosen.begin(), self, self + 1);
    return chosen;
  }

  // Whether two of the service's thread sets are the same: their order is the call's, not its.
  static bool same_threads(std::vector<int32_t> a, std::vector<int32_t> b) {
    if (a.size() != b.size()) return false;
    std::sort(a.begin(), a.end());
    std::sort(b.begin(), b.end());
    return a == b;
  }

  // The session of this process's threads as they are now, made or changed where they differ
  // from its own: over at most the platform's limit, and fewer where the service refuses one.
  void update_threads(int64_t now) {
    threads_at_ = now;
    std::vector<int32_t> all = seams_.threads();
    if (all.empty() || all == all_) return;
    all_ = std::move(all);
    std::vector<int32_t> want = preferred(all_);
    if (want.empty() || (session_ && same_threads(want, tids_))) return;
    if (session_ && seams_.set_threads) {
      set_session_threads(want);
      return;
    }
    if (session_) {
      seams_.close(session_);
      session_ = nullptr;
      tids_.clear();
    }
    new_session(want);
  }

  // The session's threads to `want`, or to as many of their start as the service takes. Where
  // it takes none, the session keeps the threads it has.
  void set_session_threads(const std::vector<int32_t>& want) {
    for (size_t n = want.size();; n = (n + 1) / 2) {
      if (seams_.set_threads(session_, want.data(), n) == 0) {
        settled(want, n);
        return;
      }
      if (n <= 1) {
        refused(want.size());
        return;
      }
    }
  }

  // A session of `want`, or of as many of their start as the service takes.
  void new_session(const std::vector<int32_t>& want) {
    for (size_t n = want.size();; n = (n + 1) / 2) {
      session_ = seams_.create(manager_, want.data(), n, target_ns_ ? target_ns_ : kSecondNs / 60);
      if (session_) {
        settled(want, n);
        return;
      }
      if (n <= 1) {
        refused(want.size());
        return;
      }
    }
  }

  // What a session took of `want`, whose start it holds: the most any asks for while this
  // process's threads stand is the fewer it took.
  void settled(const std::vector<int32_t>& want, size_t took) {
    tids_.assign(want.begin(), want.begin() + took);
    if (took < want.size() && (!limit_ || limit_ > took)) limit_ = took;
    refused_ = false;
    if (took < want.size()) say_("the frame hint: the session takes %zu of the %zu threads", took, want.size());
  }

  // The log's one line for a refused session, for as long as none is taken.
  void refused(size_t asked) {
    if (refused_) return;
    refused_ = true;
    say_("the frame hint: the session of %zu threads was refused", asked);
  }

  // Once a second while frames are reported: how many, their median and longest time, and
  // the target.
  void note(int64_t now, int64_t actual_ns) {
    if (times_.size() < kTimes) times_.push_back(actual_ns);
    if (!since_) since_ = now;
    if (now - since_ < kSecondNs) return;
    std::sort(times_.begin(), times_.end());
    say_("the frame hint: %zu frames in %.2f s took %.1f ms from swap to picture at the median (longest %.1f) "
         "against %.2f ms; %zu threads",
         times_.size(), (now - since_) / 1e9, times_[times_.size() / 2] / 1e6, times_.back() / 1e6,
         target_ns_ / 1e6, tids_.size());
    times_.clear();
    since_ = now;
  }

  void (*say_)(const char* fmt, ...);
  std::mutex lock_;  // all below
  Seams seams_;
  bool loaded_ = false, refused_ = false;
  void* manager_ = nullptr;
  void* session_ = nullptr;
  std::vector<int32_t> tids_;  // the session's
  std::vector<int32_t> all_;   // this process's, as last read
  size_t limit_ = 0;           // the most threads asked for: the platform's cap, or what was taken
  int64_t threads_at_ = 0;     // when they were last read
  int64_t target_ns_ = 0;
  int64_t since_ = 0;
  std::vector<int64_t> times_;
};
