// SPDX-License-Identifier: GPL-3.0-or-later

// The app's end of the display link (kernel/display_link.h): the panel's pictures arrive as
// AHardwareBuffers the GPU drew into, and each becomes the buffer of a layer over the panel's
// view (a child of its surface), which SurfaceFlinger composes or scans out as it is. Nothing
// is copied: not into this process, not into a bitmap.
//
// Java (DisplayLink) says what the layer lies on and where; a thread here serves the link.
#include <android/hardware_buffer.h>
#include <android/log.h>
#include <android/native_window_jni.h>
#include <android/surface_control.h>
#include <dlfcn.h>
#include <errno.h>
#include <jni.h>
#include <poll.h>
#include <pthread.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#include "../../kernel/display_link.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "iDroid", __VA_ARGS__)

enum { kBuffers = 16 };
struct Buffer {
  uint64_t id;
  AHardwareBuffer* buffer;
  uint32_t width, height;
};

// The layer, held by the surface it lies on and by each transaction whose end is yet to come
// (ASurfaceControl_acquire is Android 12's; this runs from 10).
struct Layer {
  ASurfaceControl* control;
  int holds;  // guarded by g_lock
};

static void layer_drop(struct Layer* layer) {  // g_lock held
  if (--layer->holds) return;
  ASurfaceControl_release(layer->control);
  free(layer);
}

static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
// Guarded by g_lock.
static ANativeWindow* g_window;
static struct Layer* g_layer;
static int g_left, g_top, g_width, g_height;  // the panel's rectangle on the surface
static int g_shown = 1;                       // the panel is on
static float g_alpha = 0;                     // how much the layer shows (Java's boot animation is under it)
static int64_t g_frames;                      // frames the host has sent, all told
static int g_client = -1;                     // the host's connection
static uint32_t g_generation;                 // of g_client
static int g_on_screen;                       // a frame of this client's is the layer's buffer
static uint32_t g_on_screen_seq;
static uint32_t g_frame_width, g_frame_height;  // of the frame on the screen
static struct Buffer g_buffers[kBuffers];
static int g_started;
static float g_rate;      // the pictures a second the layer gets at most (0: not said)
static float g_rate_set;  // what the layer was last told

// The layer's frame rate goes with the next transaction where it changed (g_lock held). The
// call is Android 11's, looked up: this library loads from 10.
static void set_rate(ASurfaceTransaction* t) {
  static void (*set)(ASurfaceTransaction*, ASurfaceControl*, float, int8_t);
  static int looked;
  if (!looked) {
    looked = 1;
    set = (void (*)(ASurfaceTransaction*, ASurfaceControl*, float, int8_t))dlsym(RTLD_DEFAULT,
                                                                                 "ASurfaceTransaction_setFrameRate");
  }
  if (!set || !g_layer || g_rate == g_rate_set) return;
  set(t, g_layer->control, g_rate, 0 /* ANATIVEWINDOW_FRAME_RATE_COMPATIBILITY_DEFAULT */);
  g_rate_set = g_rate;
}

static void send_released(int fd, uint32_t seq) {
  struct DisplayPacket p = {kDisplayReleased, seq, 0, 0, 0};
  send(fd, &p, sizeof p, MSG_NOSIGNAL);
}

static void send_showing(void) {  // g_lock held
  if (g_client < 0) return;
  struct DisplayPacket p = {kDisplayShowing, g_layer != NULL, 0, 0, 0};
  send(g_client, &p, sizeof p, MSG_NOSIGNAL);
}

// A transaction's end: the frame it replaced is off the screen once its release fence
// signals. The context is the frame replaced.
struct Shown {
  uint32_t generation;
  uint32_t replaced_seq;
  int replaced;
  struct Layer* layer;  // held
};

static void on_complete(void* context, ASurfaceTransactionStats* stats) {
  struct Shown* shown = context;
  int fence = ASurfaceTransactionStats_getPreviousReleaseFenceFd(stats, shown->layer->control);
  if (fence >= 0) {
    struct pollfd p = {fence, POLLIN, 0};
    poll(&p, 1, 1000);
    close(fence);
  }
  pthread_mutex_lock(&g_lock);
  if (shown->replaced && shown->generation == g_generation && g_client >= 0)
    send_released(g_client, shown->replaced_seq);
  layer_drop(shown->layer);
  pthread_mutex_unlock(&g_lock);
  free(shown);
}

// Shows or hides the layer, and how much (g_lock held, g_layer there).
static void set_shown(ASurfaceTransaction* t) {
  int visible = g_shown && g_on_screen && g_alpha > 0;
  ASurfaceTransaction_setVisibility(t, g_layer->control,
                                    visible ? ASURFACE_TRANSACTION_VISIBILITY_SHOW : ASURFACE_TRANSACTION_VISIBILITY_HIDE);
  if (visible) ASurfaceTransaction_setBufferAlpha(t, g_layer->control, g_alpha);
}

// Places the layer and shows or hides it (g_lock held). With a buffer, a frame of it.
static void apply(AHardwareBuffer* buffer, uint32_t width, uint32_t height, int fence, uint32_t seq) {
  if (!g_layer) {
    if (fence >= 0) close(fence);
    if (buffer && g_client >= 0) send_released(g_client, seq);
    return;
  }
  ASurfaceTransaction* t = ASurfaceTransaction_create();
  if (buffer) {
    ASurfaceTransaction_setBuffer(t, g_layer->control, buffer, fence);
    ASurfaceTransaction_setBufferTransparency(t, g_layer->control, ASURFACE_TRANSACTION_TRANSPARENCY_OPAQUE);
    ARect source = {0, 0, (int32_t)width, (int32_t)height};
    ARect dest = {g_left, g_top, g_left + g_width, g_top + g_height};
    if (g_width > 0 && g_height > 0)
      ASurfaceTransaction_setGeometry(t, g_layer->control, &source, &dest, ANATIVEWINDOW_TRANSFORM_IDENTITY);
    struct Shown* shown = calloc(1, sizeof *shown);
    shown->generation = g_generation;
    shown->replaced = g_on_screen;
    shown->replaced_seq = g_on_screen_seq;
    shown->layer = g_layer;
    ++g_layer->holds;
    ASurfaceTransaction_setOnComplete(t, shown, on_complete);
    g_on_screen = 1;
    g_on_screen_seq = seq;
    g_frame_width = width, g_frame_height = height;
  }
  set_shown(t);
  ASurfaceTransaction_setZOrder(t, g_layer->control, 1);
  set_rate(t);
  ASurfaceTransaction_apply(t);
  ASurfaceTransaction_delete(t);
}

static void forget_buffers(void) {
  for (int i = 0; i < kBuffers; ++i) {
    if (g_buffers[i].buffer) AHardwareBuffer_release(g_buffers[i].buffer);
    g_buffers[i].buffer = NULL;
  }
}

static void serve(int fd) {
  pthread_mutex_lock(&g_lock);
  g_client = fd;
  ++g_generation;
  g_on_screen = 0;
  send_showing();
  pthread_mutex_unlock(&g_lock);
  LOGI("display link: the host is here");
  for (;;) {
    struct DisplayPacket p;
    char control[CMSG_SPACE(sizeof(int) * 4)];
    struct iovec iov = {&p, sizeof p};
    struct msghdr msg = {0};
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = control;
    msg.msg_controllen = sizeof control;
    ssize_t n = recvmsg(fd, &msg, MSG_CMSG_CLOEXEC);
    if (n < 0 && errno == EINTR) continue;
    if (n != (ssize_t)sizeof p) break;
    int fence = -1;
    for (struct cmsghdr* c = CMSG_FIRSTHDR(&msg); c; c = CMSG_NXTHDR(&msg, c)) {
      if (c->cmsg_level != SOL_SOCKET || c->cmsg_type != SCM_RIGHTS) continue;
      int count = (int)((c->cmsg_len - CMSG_LEN(0)) / sizeof(int));
      for (int i = 0; i < count; ++i) {
        int got;
        memcpy(&got, CMSG_DATA(c) + i * sizeof(int), sizeof got);
        if (fence < 0) fence = got; else close(got);
      }
    }
    uint64_t id = (uint64_t)p.b << 32 | p.a;
    if (p.magic == kDisplayBuffer) {
      if (fence >= 0) close(fence);
      AHardwareBuffer* buffer = NULL;
      if (AHardwareBuffer_recvHandleFromUnixSocket(fd, &buffer) != 0 || !buffer) break;
      pthread_mutex_lock(&g_lock);
      int slot = -1;
      for (int i = 0; i < kBuffers; ++i)
        if (g_buffers[i].buffer && g_buffers[i].id == id) slot = i;
      for (int i = 0; slot < 0 && i < kBuffers; ++i)
        if (!g_buffers[i].buffer) slot = i;
      if (slot < 0) slot = (int)(id % kBuffers);
      if (g_buffers[slot].buffer) AHardwareBuffer_release(g_buffers[slot].buffer);
      g_buffers[slot] = (struct Buffer){id, buffer, p.c, p.d};
      pthread_mutex_unlock(&g_lock);
    } else if (p.magic == kDisplayFrame) {
      pthread_mutex_lock(&g_lock);
      struct Buffer* b = NULL;
      for (int i = 0; i < kBuffers; ++i)
        if (g_buffers[i].buffer && g_buffers[i].id == id) b = &g_buffers[i];
      if (b) {
        ++g_frames;
        apply(b->buffer, b->width, b->height, fence, p.c);
      } else {
        if (fence >= 0) close(fence);
        send_released(fd, p.c);
      }
      pthread_mutex_unlock(&g_lock);
    } else {
      if (fence >= 0) close(fence);
      break;
    }
  }
  pthread_mutex_lock(&g_lock);
  g_client = -1;
  ++g_generation;
  g_on_screen = 0;
  forget_buffers();
  apply(NULL, 0, 0, -1, 0);  // the layer hides: what is under it shows
  pthread_mutex_unlock(&g_lock);
  close(fd);
  LOGI("display link: the host is gone");
}

static void* listen_main(void* arg) {
  (void)arg;
  struct sockaddr_un sa = {0};
  sa.sun_family = AF_UNIX;
  const size_t n = strlen(IDROID_DISPLAY_LINK_NAME);
  memcpy(sa.sun_path + 1, IDROID_DISPLAY_LINK_NAME, n);
  int ls = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
  if (ls < 0 || bind(ls, (struct sockaddr*)&sa, (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + n)) != 0 ||
      listen(ls, 1) != 0) {
    LOGI("display link: cannot listen: %s", strerror(errno));
    if (ls >= 0) close(ls);
    return NULL;
  }
  for (;;) {
    int fd = accept4(ls, NULL, NULL, SOCK_CLOEXEC);
    if (fd < 0) {
      if (errno == EINTR) continue;
      break;
    }
    serve(fd);
  }
  close(ls);
  return NULL;
}

// The surface the layer lies on (null: none), from the panel's view.
JNIEXPORT void JNICALL Java_dev_idroid_panel_DisplayLink_setSurface(JNIEnv* env, jclass cls, jobject surface) {
  (void)cls;
  pthread_mutex_lock(&g_lock);
  if (g_layer) layer_drop(g_layer);
  if (g_window) ANativeWindow_release(g_window);
  g_layer = NULL;
  g_window = surface ? ANativeWindow_fromSurface(env, surface) : NULL;
  ASurfaceControl* control = g_window ? ASurfaceControl_createFromWindow(g_window, "iDroid panel") : NULL;
  if (control) {
    g_layer = calloc(1, sizeof *g_layer);
    g_layer->control = control;
    g_layer->holds = 1;
  }
  g_rate_set = 0;  // a new layer has no rate yet
  // The frame that was on the old layer went with it.
  if (g_on_screen && g_client >= 0) send_released(g_client, g_on_screen_seq);
  g_on_screen = 0;
  send_showing();
  if (!g_started) {
    g_started = 1;
    pthread_t t;
    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
    pthread_create(&t, &attr, listen_main, NULL);
    pthread_attr_destroy(&attr);
  }
  pthread_mutex_unlock(&g_lock);
}

// How many pictures a second the host sends at most.
JNIEXPORT void JNICALL Java_dev_idroid_panel_DisplayLink_setFrameRate(JNIEnv* env, jclass cls, jfloat hz) {
  (void)env;
  (void)cls;
  pthread_mutex_lock(&g_lock);
  g_rate = hz;
  if (g_layer && g_rate != g_rate_set) {
    ASurfaceTransaction* t = ASurfaceTransaction_create();
    set_rate(t);
    ASurfaceTransaction_apply(t);
    ASurfaceTransaction_delete(t);
  }
  pthread_mutex_unlock(&g_lock);
}

// The panel's rectangle on the surface, in its pixels, and whether the panel is on.
JNIEXPORT void JNICALL Java_dev_idroid_panel_DisplayLink_setPanel(JNIEnv* env, jclass cls, jint left, jint top,
                                                                   jint width, jint height, jboolean on) {
  (void)env;
  (void)cls;
  pthread_mutex_lock(&g_lock);
  g_left = left, g_top = top, g_width = width, g_height = height;
  g_shown = on;
  if (g_layer) {
    ASurfaceTransaction* t = ASurfaceTransaction_create();
    if (g_on_screen && g_width > 0 && g_height > 0) {
      ARect source = {0, 0, (int32_t)g_frame_width, (int32_t)g_frame_height};
      ARect dest = {g_left, g_top, g_left + g_width, g_top + g_height};
      ASurfaceTransaction_setGeometry(t, g_layer->control, &source, &dest, ANATIVEWINDOW_TRANSFORM_IDENTITY);
    }
    set_shown(t);
    ASurfaceTransaction_apply(t);
    ASurfaceTransaction_delete(t);
  }
  pthread_mutex_unlock(&g_lock);
}

// How much the layer shows, from 0 (hidden) to 1: the panel fades in over the boot animation.
JNIEXPORT void JNICALL Java_dev_idroid_panel_DisplayLink_setAlpha(JNIEnv* env, jclass cls, jfloat alpha) {
  (void)env;
  (void)cls;
  if (alpha < 0) alpha = 0;
  if (alpha > 1) alpha = 1;
  pthread_mutex_lock(&g_lock);
  if (alpha != g_alpha) {
    g_alpha = alpha;
    if (g_layer) {
      ASurfaceTransaction* t = ASurfaceTransaction_create();
      set_shown(t);
      ASurfaceTransaction_apply(t);
      ASurfaceTransaction_delete(t);
    }
  }
  pthread_mutex_unlock(&g_lock);
}

// How many frames the host has sent: the panel tells from them when iOS's screen moves.
JNIEXPORT jlong JNICALL Java_dev_idroid_panel_DisplayLink_frameCount(JNIEnv* env, jclass cls) {
  (void)env;
  (void)cls;
  pthread_mutex_lock(&g_lock);
  int64_t n = g_frames;
  pthread_mutex_unlock(&g_lock);
  return n;
}

static int64_t monotonic_ms(void) {
  struct timespec ts;
  clock_gettime(CLOCK_MONOTONIC, &ts);
  return (int64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

static int is_ikernel_pid(pid_t pid) {
  if (pid <= 0) return 0;
  char proc_exe[64];
  char target[512];
  snprintf(proc_exe, sizeof proc_exe, "/proc/%d/exe", (int)pid);
  ssize_t n = readlink(proc_exe, target, sizeof target - 1);
  if (n <= 0) return 0;
  target[n] = '\0';
  static const char kSuffix[] = "/libikernel.so";
  const size_t slen = sizeof(kSuffix) - 1;
  return (size_t)n >= slen && memcmp(target + n - slen, kSuffix, slen) == 0;
}

// Probes ikernel's private Unix panel socket with bounded nonblocking connect and header-read
// deadlines. Returns 1 if a same-UID peer sends an initial 'IDPW'/'IDFB' header, 2 if a
// same-UID live ikernel peer accepted the connection but did not answer within read_ms, or 0
// otherwise (missing/stale socket, full backlog past connect_ms, wrong peer, or unexpected
// protocol).
JNIEXPORT jint JNICALL Java_dev_idroid_panel_DisplayLink_probePanelNative(JNIEnv* env, jclass cls, jstring jpath,
                                                                          jint connect_ms, jint read_ms) {
  (void)cls;
  if (!jpath) return 0;
  const char* path = (*env)->GetStringUTFChars(env, jpath, NULL);
  if (!path) return 0;
  struct sockaddr_un sa;
  memset(&sa, 0, sizeof sa);
  sa.sun_family = AF_UNIX;
  size_t path_len = strlen(path);
  if (path_len == 0 || path_len >= sizeof sa.sun_path) {
    (*env)->ReleaseStringUTFChars(env, jpath, path);
    return 0;
  }
  memcpy(sa.sun_path, path, path_len + 1);
  (*env)->ReleaseStringUTFChars(env, jpath, path);

  int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
  if (fd < 0) return 0;

  // Bounded nonblocking connect: on AF_UNIX, EAGAIN means the listen backlog is full.
  const int64_t connect_deadline = monotonic_ms() + (connect_ms > 0 ? connect_ms : 1);
  int connected = 0;
  while (1) {
    if (connect(fd, (struct sockaddr*)&sa, sizeof sa) == 0) {
      connected = 1;
      break;
    }
    int err = errno;
    if (err == EINTR) continue;
    int64_t left = connect_deadline - monotonic_ms();
    if (left <= 0) break;
    if (err == EAGAIN) {
      int64_t wait = left < 20 ? left : 20;
      struct timespec ts = {wait / 1000, (wait % 1000) * 1000000L};
      nanosleep(&ts, NULL);
      continue;
    }
    if (err == EINPROGRESS) {
      struct pollfd pfd = {fd, POLLOUT, 0};
      int pr = poll(&pfd, 1, (int)left);
      if (pr > 0) {
        int so_err = 0;
        socklen_t slen = sizeof so_err;
        if (getsockopt(fd, SOL_SOCKET, SO_ERROR, &so_err, &slen) == 0 && so_err == 0) {
          connected = 1;
          break;
        }
      }
    }
    break;
  }
  if (!connected) {
    close(fd);
    return 0;
  }

  struct ucred peer;
  socklen_t peer_len = sizeof peer;
  if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &peer, &peer_len) != 0 || peer.uid != getuid()) {
    close(fd);
    return 0;
  }

  const int64_t read_deadline = monotonic_ms() + (read_ms > 0 ? read_ms : 1);
  uint8_t hdr[16];
  size_t have = 0;
  int timed_out = 0;
  while (have < sizeof hdr) {
    int64_t left = read_deadline - monotonic_ms();
    if (left <= 0) {
      timed_out = 1;
      break;
    }
    struct pollfd pfd = {fd, POLLIN, 0};
    int pr = poll(&pfd, 1, (int)left);
    if (pr < 0) {
      if (errno == EINTR) continue;
      break;
    }
    if (pr == 0) {
      timed_out = 1;
      break;
    }
    ssize_t r = recv(fd, hdr + have, sizeof hdr - have, MSG_DONTWAIT);
    if (r < 0) {
      if (errno == EINTR || errno == EAGAIN || errno == EWOULDBLOCK) continue;
      break;
    }
    if (r == 0) break;
    have += (size_t)r;
    if (have >= 4) {
      uint32_t magic;
      memcpy(&magic, hdr, 4);
      if (magic != 0x57504449u /* 'IDPW' */ && magic != 0x42464449u /* 'IDFB' */) break;
    }
  }
  close(fd);

  if (have == sizeof hdr) {
    uint32_t magic;
    memcpy(&magic, hdr, 4);
    if (magic == 0x57504449u || magic == 0x42464449u) return 1;
    return 0;
  }
  if (timed_out && is_ikernel_pid(peer.pid)) return 2;
  return 0;
}
