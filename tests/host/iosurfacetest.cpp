// SPDX-License-Identifier: GPL-3.0-or-later

// Host test of IOSurface (kernel/iosurface.cpp).
//
// The layout test: callers (such as cameracaptured's LUT/curve buffers) may size an
// IOSurface to the end of the last row's elements without trailing stride padding
// ((rows - 1) * stride + row_bytes, or row_bytes for a 1-row surface), while omitted sizes
// still derive full rows * stride and short strides/sizes are refused.
//
// The surface test: a surface made, looked up, locked and released; and the part of the
// surface RAM a surface keeps while the GPU's host still uses it, which the next surface
// gets back once the host has let go.
//   scripts/test-host.sh
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#include <cstdarg>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <limits>
#include <vector>

#include "../../kernel/gpu.h"
#include "../../kernel/iosurface.h"
#include "../../kernel/ipc.h"
#include "../../kernel/log.h"
#include "../../kernel/path.h"
#include "../../kernel/shm.h"
#include "../../kernel/vm.h"

namespace idroid {
char g_exe_path[1024] = "iosurfacetest";
uint32_t g_log_mask = 0;
void logf(const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  vfprintf(stderr, fmt, ap);
  va_end(ap);
  fputc(10, stderr);
}
void vlogf(const char* fmt, va_list ap) { vfprintf(stderr, fmt, ap); }
[[noreturn]] void fatal(const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  vfprintf(stderr, fmt, ap);
  va_end(ap);
  fputc(10, stderr);
  abort();
}
}  // namespace idroid

using namespace idroid;

namespace {
int g_ram_fd = -1;
uint64_t g_ram_size = 0x10000;  // two surfaces of this test
bool g_gone = false;           // whether the GPU's host has let go of the surface
char g_shm_dir[512] = "/tmp";
int g_failures = 0;
}  // namespace

// The rest of ikernel that kernel/iosurface.cpp borrows from, as the test needs it: a
// surface RAM file, a shm dir, an arena of the process's own, and a guest address space.
namespace idroid::gpu {
// The GPU host's alignment of linear images' rows, as the device info gives it (64: none).
uint32_t g_rows = 64;
uint32_t surface_row_alignment() { return g_rows; }
bool surface_ram(int* fd, uint64_t* size) {
  if (g_ram_fd < 0) return false;
  *fd = g_ram_fd;
  *size = g_ram_size;
  return true;
}
void surface_lock(uint32_t, bool) {}
bool surface_gone(uint32_t) { return g_gone; }
}  // namespace idroid::gpu

namespace idroid::ipc {
mig::Kobj kobject_of(uint32_t, uint64_t* data) {
  if (data) *data = 0;
  return mig::Kobj::kNone;
}
uint32_t kobject_port(mig::Kobj, uint64_t) { return 0x800; }
}  // namespace idroid::ipc

namespace idroid::path {
const char* shm_dir() { return g_shm_dir; }
}  // namespace idroid::path

namespace idroid::shm {
void* alloc(size_t n) { return calloc(1, n); }
void free(void* p) { ::free(p); }
void Lock::lock() {
  while (s_.exchange(1, std::memory_order_acquire)) {}
}
void Lock::unlock() { s_.store(0, std::memory_order_release); }
}  // namespace idroid::shm

namespace idroid::vm {
uint64_t allocate(uint64_t len, uint64_t, uint64_t) {
  void* p = mmap(nullptr, len, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
  return p == MAP_FAILED ? 0 : reinterpret_cast<uint64_t>(p);
}
void release(uint64_t addr, uint64_t len) { munmap(reinterpret_cast<void*>(addr), len); }
}  // namespace idroid::vm

namespace {

// --- layout test's helpers
static int failures;
static void check(bool ok, const char* what) {
  if (!ok) {
    fprintf(stderr, "FAIL %s\n", what);
    ++failures;
  } else {
    printf("ok %s\n", what);
  }
}

// --- surface test's helpers
struct Made {
  uint32_t id;
  uint64_t state;  // this process's mapping of the surface's state page
};

uint32_t u32(const std::vector<uint8_t>& v, size_t off) {
  uint32_t x;
  memcpy(&x, v.data() + off, 4);
  return x;
}
uint64_t u64(const std::vector<uint8_t>& v, size_t off) {
  uint64_t x;
  memcpy(&x, v.data() + off, 8);
  return x;
}

Made make(uint64_t width, uint64_t height) {
  iosurface::Props p{};
  p.width = width;
  p.height = height;
  std::vector<uint64_t> out;
  std::vector<uint8_t> data;
  if (iosurface::method(0, {0}, "", &p, out, data) != 0 || data.size() < 0x20) return {0, 0};
  return {u32(data, 0x18), u64(data, 0x08)};
}

// The framework's end of a client: trap 5 until it has no reference left.
void release(uint32_t id) {
  uint64_t args[3] = {id, 0, 0};
  while (iosurface::trap(5, args) == 0) {}
}

#define CHECK(cond)                                       \
  do {                                                    \
    if (!(cond)) {                                        \
      ++g_failures;                                       \
      printf("FAIL %s:%d: %s\n", __FILE__, __LINE__, #cond); \
    }                                                     \
  } while (0)

}  // namespace

static int layout_tests() {
  {
    iosurface::Props p{};
    p.width = 514;
    p.height = 514;
    p.pixel_format = 0x52474241;  // 'RGBA'
    p.bytes_per_row = 2080;
    p.alloc_size = 0x105028;
    check(iosurface::layout(p), "514x514 RGBA tight last row accepted");
    check(p.bytes_per_element == 4 && p.bytes_per_row == 2080, "514x514 RGBA keeps bpe/bpr");
    check(p.alloc_size == vm::round_up(0x105028), "514x514 RGBA page-rounded alloc_size");
  }
  {
    iosurface::Props p{};
    p.width = 514;
    p.height = 514;
    p.pixel_format = 0x52474241;
    p.bytes_per_row = 2080;
    p.alloc_size = 0x105027;  // 1 byte short of last row
    check(!iosurface::layout(p), "514x514 RGBA 1 byte short refused");
  }

  // 360x1 A008 with omitted stride (derived 384) and exact single-row alloc_size 0x168 (360).
  {
    iosurface::Props p{};
    p.width = 360;
    p.height = 1;
    p.pixel_format = 0x41303038;  // 'A008'
    p.alloc_size = 0x168;
    check(iosurface::layout(p), "360x1 A008 tight single row accepted");
    check(p.bytes_per_element == 1 && p.bytes_per_row == 384, "360x1 A008 derives bpe=1 bpr=384");
    check(p.alloc_size == vm::kPage, "360x1 A008 rounds alloc_size to page");
  }
  {
    iosurface::Props p{};
    p.width = 360;
    p.height = 1;
    p.pixel_format = 0x41303038;
    p.alloc_size = 0x167;  // 1 byte short
    check(!iosurface::layout(p), "360x1 A008 1 byte short refused");
  }

  // Explicit stride narrower than a row's elements must be refused.
  {
    iosurface::Props p{};
    p.width = 514;
    p.height = 514;
    p.pixel_format = 0x52474241;
    p.bytes_per_row = 2052;  // < 514 * 4 = 2056
    p.alloc_size = 0x200000;
    check(!iosurface::layout(p), "stride narrower than row_bytes refused");
  }

  // Omitted alloc_size still derives full rows * stride (including tiled elements).
  {
    iosurface::Props p{};
    p.width = 35;
    p.height = 33;
    p.plane_count = 1;
    p.planes[0] = {35, 33, 0, 0, 0, 2048, 16, 16};
    check(iosurface::layout(p), "tiled plane derives full extent");
    check(p.planes[0].bytes_per_row == 3 * 2048 && p.planes[0].size == 3 * 3 * 2048,
          "tiled plane stride and size");
    check(p.alloc_size == vm::round_up(3 * 3 * 2048), "tiled plane alloc_size");
  }

  // Multi-plane surface with tight last-row plane sizes keeps explicit offsets.
  {
    iosurface::Props p{};
    p.width = 100;
    p.height = 2;
    p.plane_count = 2;
    p.planes[0] = {100, 2, 0, 128, 128 + 100, 1, 1, 1};
    p.planes[1] = {50, 1, 256, 128, 100, 2, 1, 1};
    p.alloc_size = 256 + 100;
    check(iosurface::layout(p), "multi-plane tight last rows accepted");
    check(p.alloc_size == vm::kPage, "multi-plane alloc_size rounded to page");
  }

  // Raw 1D alloc_size-only surface (0x0 dimensions).
  {
    iosurface::Props p{};
    p.alloc_size = 4096;
    check(iosurface::layout(p), "0x0 alloc_size-only surface accepted");
    check(p.alloc_size == vm::kPage, "0x0 alloc_size rounded to page");
  }

  // Overflow in row_bytes or rows * stride must be refused.
  {
    iosurface::Props p{};
    p.width = std::numeric_limits<uint64_t>::max();
    p.height = 2;
    p.bytes_per_element = 4;
    check(!iosurface::layout(p), "overflowing width * bpe refused");
  }
  {
    iosurface::Props p{};
    p.width = 16;
    p.height = std::numeric_limits<uint64_t>::max();
    p.bytes_per_element = 4;
    p.bytes_per_row = 64;
    check(!iosurface::layout(p), "overflowing rows * stride refused");
  }

  // A tight size whose last row ends on a page boundary is backed to the end of that row's
  // padding: the GPU's copy of the surface moves whole rows at their stride.
  {
    iosurface::Props p{};
    p.width = 128;
    p.height = 43;
    p.pixel_format = 0x42475241;  // 'BGRA'
    p.bytes_per_row = 768;
    p.alloc_size = 32768;  // 42 * 768 + 128 * 4: two pages exactly
    check(iosurface::layout(p), "128x43 BGRA tight to a page boundary accepted");
    check(p.alloc_size >= 43 * 768 && p.alloc_size == vm::round_up(43 * 768),
          "128x43 BGRA backed to full rows");
  }
  {
    iosurface::Props p{};
    p.plane_count = 1;
    p.planes[0] = {128, 43, 0, 768, 32768, 4, 1, 1};
    p.alloc_size = 32768;
    check(iosurface::layout(p) && p.alloc_size == vm::round_up(43 * 768),
          "tight plane to a page boundary backed to full rows");
  }

  // A format whose element size is a guess keeps the creator's stride, held to full rows.
  {
    iosurface::Props p{};
    p.width = 640;
    p.height = 2;
    p.pixel_format = 0x00000018;  // 24-bit RGB: 3 bytes an element, not the guessed 4
    p.bytes_per_row = 1920;
    p.alloc_size = 3840;
    check(iosurface::layout(p) && p.bytes_per_row == 1920, "640x2 24RGB keeps its 1920-byte stride");
  }
  {
    iosurface::Props p{};
    p.width = 640;
    p.height = 2;
    p.pixel_format = 0x00000018;
    p.bytes_per_row = 1920;
    p.alloc_size = 3839;
    check(!iosurface::layout(p), "640x2 24RGB short of full rows refused");
  }
  // A GPU host whose linear images take rows of 256 bytes in place (Turnip, RADV): the rows and
  // plane offsets IOSurface works out are multiples of 256, as the bundle's placeInPlace needs.
  gpu::g_rows = 256;
  {
    iosurface::Props p{};
    p.width = 1179;  // a phone's full width: 4716 bytes of BGRA a row
    p.height = 10;
    p.pixel_format = 0x42475241;  // 'BGRA'
    check(iosurface::layout(p), "1179x10 BGRA at 256");
    check(p.bytes_per_row == 4864 && p.alloc_size == vm::round_up(4864 * 10),
          "1179x10 BGRA rows aligned to 256");
  }
  {
    iosurface::Props p{};
    p.width = 100;
    p.height = 3;
    p.pixel_format = 0x34323076;  // '420v'
    check(iosurface::layout(p), "100x3 420v at 256");
    check(p.planes[0].bytes_per_row == 256 && p.planes[1].bytes_per_row == 256 &&
              p.planes[1].offset == 768,
          "420v rows and second plane's offset aligned to 256");
  }
  {
    // A creator's own stride is kept, aligned or not.
    iosurface::Props p{};
    p.width = 514;
    p.height = 514;
    p.pixel_format = 0x52474241;
    p.bytes_per_row = 2080;
    p.alloc_size = 0x105028;
    check(iosurface::layout(p) && p.bytes_per_row == 2080, "explicit stride kept at 256");
  }
  {
    // A single row sized to its elements still fits a wider derived stride.
    iosurface::Props p{};
    p.width = 360;
    p.height = 1;
    p.pixel_format = 0x41303038;  // 'A008'
    p.alloc_size = 0x168;
    check(iosurface::layout(p) && p.bytes_per_row == 512, "360x1 A008 derives bpr=512 at 256");
  }
  // A layout that fits at 64 bytes but not at the host's wider rows keeps its 64-byte layout
  // (the surface is then a copy for the GPU), never refused and never overlapping.
  {
    // A first plane with its stride left out before a second plane at an offset the creator gave:
    // 256-byte rows would run the first plane's second row into the second plane.
    iosurface::Props p{};
    p.plane_count = 2;
    p.planes[0] = {128, 2, 0, 0, 0, 1, 1, 1};
    p.planes[1] = {64, 1, 256, 0, 0, 1, 1, 1};
    check(iosurface::layout(p), "explicit second plane offset at 256");
    check(p.planes[0].bytes_per_row == 128 && p.planes[0].size == 256 && p.planes[1].offset == 256,
          "first plane keeps 64-byte rows before an explicit offset");
  }
  {
    // Two rows sized to the last row's elements at 64-byte rows: 128 + 100.
    iosurface::Props p{};
    p.width = 100;
    p.height = 2;
    p.pixel_format = 0x41303038;  // 'A008'
    p.alloc_size = 228;
    check(iosurface::layout(p) && p.bytes_per_row == 128, "100x2 A008 of 228 bytes keeps 64-byte rows");
  }
  {
    // A whole surface's size the creator gave for two planes at 64-byte rows.
    iosurface::Props p{};
    p.plane_count = 2;
    p.planes[0] = {100, 2, 0, 0, 0, 1, 1, 1};
    p.planes[1] = {50, 1, 0, 0, 0, 2, 1, 1};
    p.alloc_size = 384;  // 2 * 128, then 128
    check(iosurface::layout(p) && p.planes[0].bytes_per_row == 128 && p.planes[1].offset == 256,
          "two planes in 384 bytes keep 64-byte rows");
  }
  {
    // A single row sized to its elements fits 256-byte rows: no fallback needed.
    iosurface::Props p{};
    p.width = 128;
    p.height = 1;
    p.pixel_format = 0x41303038;
    p.alloc_size = 128;
    check(iosurface::layout(p) && p.bytes_per_row == 256, "128x1 A008 of 128 bytes at 256");
  }
  gpu::g_rows = 64;

  if (failures) {
    fprintf(stderr, "iosurfacetest: %d failed\n", failures);
    return 1;
  }
  printf("iosurfacetest: all ok\n");
  return 0;
}

static int ram_tests(int argc, char** argv) {
  // The shared memory files go beside the binary: writable wherever it runs.
  if (argv[0]) {
    snprintf(g_shm_dir, sizeof g_shm_dir, "%s", argv[0]);
    char* slash = strrchr(g_shm_dir, '/');
    if (slash) slash[1] = 0;
    else snprintf(g_shm_dir, sizeof g_shm_dir, ".");
  }
  strncat(g_shm_dir, "/iosurf-shm", sizeof g_shm_dir - strlen(g_shm_dir) - 1);
  mkdir(g_shm_dir, 0777);
  char ram[600];
  snprintf(ram, sizeof ram, "%s/ram", g_shm_dir);
  g_ram_fd = open(ram, O_RDWR | O_CREAT | O_TRUNC, 0600);
  if (g_ram_fd < 0 || ftruncate(g_ram_fd, static_cast<off_t>(g_ram_size)) != 0) {
    puts("no surface RAM file");
    return 1;
  }
  iosurface::init();

  // A surface: made, its seed changed by a write unlock and not by a read one.
  Made a = make(64, 64);
  CHECK(a.id != 0);
  uint32_t seed = 0;
  uint64_t lock_w[3] = {a.id, 0, reinterpret_cast<uint64_t>(&seed)};
  uint64_t lock_r[3] = {a.id, 1, reinterpret_cast<uint64_t>(&seed)};
  CHECK(iosurface::trap(2, lock_w) == 0);
  CHECK(seed == 1);
  CHECK(iosurface::trap(3, lock_w) == 0);
  CHECK(seed == 2);
  CHECK(iosurface::trap(2, lock_r) == 0);
  CHECK(seed == 2);
  CHECK(iosurface::trap(3, lock_r) == 0);
  CHECK(seed == 2);

  // Looked up by id: the same surface.
  {
    std::vector<uint64_t> out;
    std::vector<uint8_t> data;
    CHECK(iosurface::method(4, {a.id}, "", nullptr, out, data) == 0);
    CHECK(!data.empty() && u32(data, 0x18) == a.id);
  }

  // Its part of the surface RAM: the first, its pixels after its state page.
  uint64_t at = 0, length = 0;
  CHECK(iosurface::pages_for_gpu(a.id, a.state + vm::kPage, vm::kPage, &at, &length));
  CHECK(at == vm::kPage && length == vm::kPage);

  // Released while the GPU's host still uses it: the part is not given to the next surface.
  release(a.id);
  Made b = make(64, 64);
  CHECK(b.id != 0);
  CHECK(iosurface::pages_for_gpu(b.id, b.state + vm::kPage, vm::kPage, &at, &length));
  CHECK(at == 3 * vm::kPage);

  // The host lets go: with no room left, the next surface gets the part back, zeroed.
  g_gone = true;
  Made c = make(64, 64);
  CHECK(c.id != 0);
  CHECK(iosurface::pages_for_gpu(c.id, c.state + vm::kPage, vm::kPage, &at, &length));
  CHECK(at == vm::kPage);
  uint64_t registry = 0;
  CHECK(pread(g_ram_fd, &registry, sizeof registry, 0) == static_cast<ssize_t>(sizeof registry));
  CHECK(registry == 0x100001000ull + c.id);

  release(b.id);
  release(c.id);
  close(g_ram_fd);
  unlink(ram);
  rmdir(g_shm_dir);
  puts(g_failures ? "FAILED" : "done");
  return g_failures != 0;
}

int main(int argc, char** argv) {
  int status = layout_tests();
  if (ram_tests(argc, argv)) status = 1;
  return status;
}
