# SPDX-License-Identifier: GPL-3.0-or-later
"""Verify iOS volume_reader retires hung-up/errored volume descriptors without spinning or exiting."""

from pathlib import Path
import subprocess
import tempfile
import unittest

SOURCE = (Path(__file__).resolve().parents[2] / "guest/audio/idroid_audio.c").read_text(encoding="utf-8")


def ios_volume_reader() -> str:
    anchor = SOURCE.index("#else\n#define kVolumeDomain")
    start = SOURCE.index("static void* volume_reader(void* arg)", anchor)
    depth = 0
    for i in range(SOURCE.index("{", start), len(SOURCE)):
        if SOURCE[i] == "{":
            depth += 1
        elif SOURCE[i] == "}":
            depth -= 1
            if depth == 0:
                return SOURCE[start:i + 1]
    raise AssertionError("iOS volume_reader not found")


HARNESS = r"""
#include <assert.h>
#include <errno.h>
#include <poll.h>
#include <setjmp.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/types.h>
#include <time.h>

static const uint32_t kVolumeMagic = 0x4C564449u;
static int gVolumeDev = 7;
static float gVolume = -1.0f;

static jmp_buf g_done;
static int g_iters;
static int g_max_iters;
static int g_poll_calls;
static int g_read_calls;
static int g_sleep_calls;
static int g_haptic_retries;
static int g_mic_syncs;
static int g_sys_vol_reads;
static int g_sys_vol_sets;
static float g_last_sys_vol_set;
static int g_vol_reports;
static int g_mode;  // 0=POLLHUP, 1=poll error, 2=EOF read, 3=EINTR read then valid

static void haptic_retry(void) {
  if (++g_iters > g_max_iters) longjmp(g_done, 1);
  g_haptic_retries++;
}
static void mic_sync(bool notify) { (void)notify; g_mic_syncs++; }
static float system_volume(void) { g_sys_vol_reads++; return -1.0f; }
static void system_volume_set(float v) { g_sys_vol_sets++; g_last_sys_vol_set = v; }
static void volume_report(float v) { (void)v; g_vol_reports++; }

static int fake_poll(struct pollfd *fds, nfds_t nfds, int timeout) {
  (void)nfds; (void)timeout;
  g_poll_calls++;
  if (g_mode == 0) { fds[0].revents = POLLHUP; return 1; }
  if (g_mode == 1) { errno = EBADF; return -1; }
  if (g_mode == 2) { fds[0].revents = POLLIN; return 1; }
  if (g_mode == 3) {
    if (g_poll_calls == 1) { fds[0].revents = POLLIN; return 1; }
    fds[0].revents = POLLHUP;
    return 1;
  }
  return 0;
}

static ssize_t fake_read(int fd, void *buf, size_t n) {
  (void)fd;
  g_read_calls++;
  if (g_mode == 2) return 0;
  if (g_mode == 3) {
    if (g_read_calls == 1) { errno = EINTR; return -1; }
    assert(n == 8);
    uint32_t magic = kVolumeMagic;
    float vol = 0.5f;
    memcpy(buf, &magic, 4);
    memcpy((uint8_t *)buf + 4, &vol, 4);
    return 8;
  }
  return -1;
}

static int fake_nanosleep(const struct timespec *req, struct timespec *rem) {
  (void)rem;
  assert(req->tv_sec == 0 && req->tv_nsec == 500000000L);
  g_sleep_calls++;
  return 0;
}

#define poll fake_poll
#define read fake_read
#define nanosleep fake_nanosleep

VOLUME_READER

#undef poll
#undef read
#undef nanosleep

static void reset_state(int mode, int max_iters) {
  gVolumeDev = 7;
  gVolume = -1.0f;
  g_iters = 0;
  g_max_iters = max_iters;
  g_poll_calls = 0;
  g_read_calls = 0;
  g_sleep_calls = 0;
  g_haptic_retries = 0;
  g_mic_syncs = 0;
  g_sys_vol_reads = 0;
  g_sys_vol_sets = 0;
  g_last_sys_vol_set = -1.0f;
  g_vol_reports = 0;
  g_mode = mode;
}

int main(void) {
  // 1. POLLHUP must retire polling locally and fall back to 500 ms nanosleep without spinning.
  reset_state(0, 4);
  if (setjmp(g_done) == 0) volume_reader(NULL);
  assert(g_poll_calls == 1);
  assert(g_read_calls == 0);
  assert(g_sleep_calls == 3);
  assert(g_haptic_retries == 4 && g_mic_syncs == 4);
  assert(g_sys_vol_reads == 0);
  assert(gVolumeDev == 7);  // never closed behind volume_report()'s back

  // 2. Non-EINTR poll error must not exit volume_reader (keeps haptic_retry & mic_sync alive).
  reset_state(1, 4);
  if (setjmp(g_done) == 0) volume_reader(NULL);
  assert(g_poll_calls == 1);
  assert(g_sleep_calls == 3);
  assert(g_haptic_retries == 4 && g_mic_syncs == 4);
  assert(g_sys_vol_reads == 0);

  // 3. EOF read (0 bytes) must retire polling locally and sleep 500 ms on subsequent iterations.
  reset_state(2, 4);
  if (setjmp(g_done) == 0) volume_reader(NULL);
  assert(g_poll_calls == 1);
  assert(g_read_calls == 1);
  assert(g_sleep_calls == 3);
  assert(g_haptic_retries == 4 && g_mic_syncs == 4);

  // 4. EINTR during read must retry and apply the 8-byte volume update; later POLLHUP retires cleanly.
  reset_state(3, 4);
  if (setjmp(g_done) == 0) volume_reader(NULL);
  assert(g_read_calls == 2);
  assert(g_sys_vol_sets == 1);
  assert(g_last_sys_vol_set == 0.5f);
  assert(g_poll_calls == 2);
  assert(g_sleep_calls == 2);

  printf("ios volume_reader: all passed\n");
  return 0;
}
"""


class AudioVolumeReaderTest(unittest.TestCase):
    def test_ios_volume_reader_handles_hup_error_eof_and_eintr(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "test.c"
            exe = Path(tmp) / "test_bin"
            src.write_text(HARNESS.replace("VOLUME_READER", ios_volume_reader()), encoding="utf-8")
            subprocess.run(
                ["cc", "-std=c11", "-Wall", "-Wextra", "-Werror", str(src), "-o", str(exe)],
                check=True,
                capture_output=True,
                text=True,
            )
            res = subprocess.run([str(exe)], check=True, capture_output=True, text=True)
            self.assertIn("ios volume_reader: all passed", res.stdout)


if __name__ == "__main__":
    unittest.main()
