// SPDX-License-Identifier: GPL-3.0-or-later
//
// Test with an Android NDK compiler for arm64, then run the resulting binary:
// aarch64-linux-android29-clang -O2 -static -ffunction-sections -fdata-sections \
//   -Wl,--gc-sections,--wrap=pthread_create tests/host/displayreleasetest.c -o displayreleasetest
// Section GC drops the JNI entry points; the test needs no display or firmware.
#include "../../app/jni/display.c"
#include <assert.h>
#include <stdatomic.h>
#include <stdio.h>

static atomic_int starts;
extern int __real_pthread_create(pthread_t*, const pthread_attr_t*, void* (*)(void*), void*);
int __wrap_pthread_create(pthread_t* thread, const pthread_attr_t* attrs, void* (*start)(void*), void* arg) {
  atomic_fetch_add(&starts, 1);
  return __real_pthread_create(thread, attrs, start, arg);
}

static struct DisplayPacket receive(int fd) {
  struct pollfd poll_fd = {fd, POLLIN, 0};
  assert(poll(&poll_fd, 1, 2000) == 1 && poll_fd.revents & POLLIN);
  struct DisplayPacket p;
  assert(recv(fd, &p, sizeof p, 0) == sizeof p);
  return p;
}

static uint32_t connect_pair(int pair[2]) {
  assert(socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, pair) == 0);
  pthread_mutex_lock(&g_client_lock);
  g_client = pair[0];
  const uint32_t generation = ++g_generation;
  pthread_mutex_unlock(&g_client_lock);
  return generation;
}

static void disconnect(int pair[2]) {
  pthread_mutex_lock(&g_client_lock);
  assert(g_client == pair[0]);
  ++g_generation;
  g_client = -1;
  shutdown(pair[0], SHUT_RDWR);
  pthread_mutex_unlock(&g_client_lock);
  close(pair[0]);
  close(pair[1]);
}

static void enqueue(uint32_t gen, uint32_t seq, int fence) {
  int fd = dup(fence);
  assert(fd >= 0);
  release_frame(gen, seq, fd, 0);
}

static void expect(int fd, uint32_t seq) {
  struct DisplayPacket p = receive(fd);
  assert(p.magic == kDisplayReleased && p.a == seq && p.b == 0);
}

static void check_rect(ARect got, int l, int t, int r, int b) {
  assert(got.left == l && got.top == t && got.right == r && got.bottom == b);
}

static void test_look_clip(void) {
  g_on_screen = 1;
  g_shown = 1;
  g_hidden = 0;
  g_alpha = 1;
  g_frame_width = 100;
  g_frame_height = 200;
  g_left = -10;
  g_top = -30;
  g_width = 130;
  g_height = 260;
  g_clip_left = 0;
  g_clip_top = 0;
  g_clip_right = 100;
  g_clip_bottom = 200;
  g_cursor_control = NULL;

  const int sources[4][4] = {
      {7, 23, 85, 177},
      {11, 15, 89, 170},
      {15, 23, 93, 177},
      {11, 30, 89, 185},
  };
  for (int q = 0; q < 4; ++q) {
    g_quarter_turns = q;
    g_transform = transform_for_quarter_turns(q);
    struct Look look;
    look_now(&look);
    assert(look.visible && look.placed);
    check_rect(look.dest, 0, 0, 100, 200);
    check_rect(look.source, sources[q][0], sources[q][1], sources[q][2], sources[q][3]);
  }

  g_quarter_turns = 0;
  g_transform = transform_for_quarter_turns(0);
  g_layer = (struct Layer*)1;
  g_cursor_control = (ASurfaceControl*)1;
  g_cursor_visible = 1;
  g_cursor_panel_w = 100;
  g_cursor_panel_h = 200;
  g_cursor_x = 0;
  g_cursor_y = 20;
  g_cursor_w = 20;
  g_cursor_h = 20;
  g_cursor_img_w = 20;
  g_cursor_img_h = 20;
  struct Look look;
  look_now(&look);
  assert(look.cursor.shown);
  check_rect(look.cursor.dest, 0, 0, 16, 22);
  check_rect(look.cursor.source, 8, 3, 20, 20);
  g_layer = NULL;
  g_cursor_control = NULL;
  g_cursor_visible = 0;
}

int main(void) {
  test_look_clip();
  int pair[2];
  uint32_t gen = connect_pair(pair);
  int held = eventfd(0, EFD_CLOEXEC), ready = eventfd(1, EFD_CLOEXEC);
  assert(held >= 0 && ready >= 0);
  enqueue(gen, 1, held);
  enqueue(gen, 2, ready);
  expect(pair[1], 2);
  assert(eventfd_write(held, 1) == 0);
  expect(pair[1], 1);
  eventfd_t value;
  assert(eventfd_read(held, &value) == 0);
  const int frames = 120;
  for (int i = 0; i < frames; ++i) {
    enqueue(gen, 20 + i, ready);
    expect(pair[1], 20 + i);
  }
  enqueue(gen, 800, held);
  disconnect(pair);
  uint32_t previous = gen;
  gen = connect_pair(pair);
  assert(eventfd_write(held, 1) == 0);
  enqueue(previous, 801, ready);
  enqueue(gen, 802, ready);
  expect(pair[1], 802);

  int sndbuf = 1024;
  assert(setsockopt(pair[0], SOL_SOCKET, SO_SNDBUF, &sndbuf, sizeof sndbuf) == 0);
  int filled = 0;
  while (send_released(pair[0], 900, -1) == 0) ++filled;
  assert(filled > 0 && filled < 100);
  release_frame(gen, 901, -1, 0);
  for (int i = 0; i < filled; ++i) expect(pair[1], 900);
  expect(pair[1], 901);
  int workers = atomic_load(&starts);
  assert(workers == 1);
  printf("120 deferred frames, out-of-order fences, reconnect, and socket backpressure: %d worker starts\n",
         workers);
  disconnect(pair);
  close(held);
  close(ready);
}
