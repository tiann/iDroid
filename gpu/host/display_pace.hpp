// SPDX-License-Identifier: GPL-3.0-or-later

// Release pacer for DisplayOut: when the physical panel's live refresh rate drops
// below the guest's boot rate (e.g. a 120 -> 60 Hz thermal cap), paces swap
// surface releases to the physical period without blocking the swap RPC thread,
// so the next queued swap presents immediately with normal swap-to-picture
// latency while the guest compositor still caps at the physical refresh rate.
// Wakes and flushes immediately in strict FIFO order when the rate recovers,
// the display hides, the link disconnects, or an event port is unnamed.
#pragma once

#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <deque>
#include <mutex>
#include <thread>
#include <vector>

class DisplayPace {
 public:
  using ReleaseFn = void (*)(void* ctx, uint64_t name, uint64_t value);

  DisplayPace() = default;
  ~DisplayPace() { stop(); }
  DisplayPace(const DisplayPace&) = delete;
  DisplayPace& operator=(const DisplayPace&) = delete;

  // Active only when the physical panel is meaningfully slower than the guest's
  // nominal rate (>12.5%, e.g. 120 -> 90/60 Hz, ignoring minor refresh jitter).
  static constexpr bool is_throttled(int64_t guest_period_ns, int64_t live_period_ns) {
    return guest_period_ns > 0 && live_period_ns > guest_period_ns + guest_period_ns / 8;
  }

  void set_release_callback(ReleaseFn fn, void* ctx) {
    std::lock_guard<std::mutex> hold(lock_);
    release_fn_ = fn;
    release_ctx_ = ctx;
  }

  void set_period(int64_t live_period_ns) {
    bool wake = false;
    {
      std::lock_guard<std::mutex> hold(lock_);
      if (live_period_ns_ == live_period_ns) return;
      // Wake any waiter on rate change (recovery, link clear, or step-down/up).
      wake = true;
      live_period_ns_ = live_period_ns;
      if (live_period_ns_ <= 0) last_release_ = {};
    }
    if (wake) changed_.notify_all();
  }

  void set_active(bool active) {
    bool wake = false;
    {
      std::lock_guard<std::mutex> hold(lock_);
      if (active_ == active) return;
      active_ = active;
      if (!active_) {
        last_release_ = {};
        wake = true;
      }
    }
    if (wake) changed_.notify_all();
  }

  // Schedules a swap surface release when the panel is throttled below the guest
  // rate. Returns true if queued for paced asynchronous release (the caller skips
  // its immediate signal), or false if the caller should signal immediately.
  // Before returning false, guarantees all earlier queued or in-flight releases
  // have finished so shared-event values are never posted out of order.
  bool defer_release(uint64_t guest_period_ns, uint64_t name, uint64_t value) {
    const int64_t guest_ns = static_cast<int64_t>(guest_period_ns);
    std::unique_lock<std::mutex> hold(lock_);
    if (stop_ || guest_ns <= 0 || !release_fn_ || !active_ ||
        !is_throttled(guest_ns, live_period_ns_)) {
      last_release_ = {};
      flush_all_locked(hold);
      return false;
    }
    const auto now = Clock::now();
    const auto period = std::chrono::nanoseconds(live_period_ns_);
    if (pending_.empty() &&
        (last_release_ == Clock::time_point{} || now - last_release_ >= period)) {
      // Wait for any in-flight release callback so caller's immediate signal stays FIFO.
      changed_.wait(hold, [this] { return in_flight_ == 0; });
      if (pending_.empty()) {
        const auto after = Clock::now();
        if (last_release_ == Clock::time_point{} || after - last_release_ >= period * 2) {
          last_release_ = after;
        } else {
          last_release_ += period;
        }
        return false;
      }
    }
    pending_.push_back({guest_ns, name, value});
    ensure_worker_locked();
    changed_.notify_all();
    return true;
  }

  // Flushes any queued or in-flight releases for `name` before its event port is
  // destroyed. Other event names stay queued on their paced schedule.
  void flush_name(uint64_t name) {
    std::unique_lock<std::mutex> hold(lock_);
    changed_.wait(hold, [this] { return in_flight_ == 0; });
    std::vector<Item> matched;
    for (auto it = pending_.begin(); it != pending_.end();) {
      if (it->name == name) {
        matched.push_back(*it);
        it = pending_.erase(it);
      } else {
        ++it;
      }
    }
    if (matched.empty()) return;
    emit_locked(hold, matched);
  }

  // Synchronously flushes any queued releases and stops the background worker.
  void stop() {
    std::thread worker;
    {
      std::unique_lock<std::mutex> hold(lock_);
      if (stop_) return;
      stop_ = true;
      worker = std::move(worker_);
    }
    changed_.notify_all();
    if (worker.joinable()) worker.join();
    std::unique_lock<std::mutex> hold(lock_);
    flush_all_locked(hold);
  }

 private:
  using Clock = std::chrono::steady_clock;
  struct Item {
    int64_t guest_ns;
    uint64_t name;
    uint64_t value;
  };

  void emit_locked(std::unique_lock<std::mutex>& hold, const std::vector<Item>& items) {
    const ReleaseFn fn = release_fn_;
    void* const ctx = release_ctx_;
    if (!fn || items.empty()) return;
    ++in_flight_;
    hold.unlock();
    for (const Item& item : items) fn(ctx, item.name, item.value);
    hold.lock();
    --in_flight_;
    changed_.notify_all();
  }

  void flush_all_locked(std::unique_lock<std::mutex>& hold) {
    changed_.wait(hold, [this] { return in_flight_ == 0; });
    if (pending_.empty()) return;
    std::vector<Item> all(pending_.begin(), pending_.end());
    pending_.clear();
    emit_locked(hold, all);
  }

  void ensure_worker_locked() {
    if (worker_.joinable() || stop_) return;
    worker_ = std::thread([this] { worker_loop(); });
  }

  void worker_loop() {
    std::unique_lock<std::mutex> hold(lock_);
    for (;;) {
      changed_.wait(hold, [this] { return stop_ || (!pending_.empty() && in_flight_ == 0); });
      if (stop_ && pending_.empty()) return;
      if (in_flight_ > 0 || pending_.empty()) continue;

      const Item front = pending_.front();
      if (stop_ || !active_ || !is_throttled(front.guest_ns, live_period_ns_)) {
        last_release_ = {};
        std::vector<Item> all(pending_.begin(), pending_.end());
        pending_.clear();
        emit_locked(hold, all);
        continue;
      }

      const auto period = std::chrono::nanoseconds(live_period_ns_);
      const auto now = Clock::now();
      const auto due =
          last_release_ == Clock::time_point{} ? now : (last_release_ + period);
      if (now >= due) {
        pending_.pop_front();
        if (last_release_ == Clock::time_point{} || now - last_release_ >= period * 2) {
          last_release_ = now;
        } else {
          last_release_ += period;
        }
        std::vector<Item> one = {front};
        emit_locked(hold, one);
      } else {
        changed_.wait_until(hold, due);
      }
    }
  }

  std::mutex lock_;
  std::condition_variable changed_;
  ReleaseFn release_fn_ = nullptr;
  void* release_ctx_ = nullptr;
  int64_t live_period_ns_ = 0;
  bool active_ = false;
  bool stop_ = false;
  int in_flight_ = 0;
  Clock::time_point last_release_{};
  std::deque<Item> pending_;
  std::thread worker_;
};
