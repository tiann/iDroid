// SPDX-License-Identifier: GPL-3.0-or-later
#include <sys/mman.h>
#include <fcntl.h>
#include <unistd.h>

#include <cstdio>
#include <cstdlib>
#include <cstring>

#include "memobj.h"

namespace idroid {
char g_exe_path[1024];
}

namespace {
void require(bool condition, const char* message) {
  if (!condition) {
    fprintf(stderr, "vmcopytest: %s\n", message);
    exit(1);
  }
}
}

int main() {
  constexpr size_t page = 0x4000;
  constexpr size_t size = page * 8;
  constexpr int writable = PROT_READ | PROT_WRITE;
  auto* source = static_cast<unsigned char*>(mmap(
      reinterpret_cast<void*>(0x200000000ull), size, writable,
      MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE, -1, 0));
  require(source != MAP_FAILED, "map source in guest address range");
  for (size_t i = 0; i < size; ++i) source[i] = static_cast<unsigned char>(i * 17 + 11);

  char filename[] = "/data/local/tmp/idroid-vmcopy-XXXXXX";
  int fd = mkstemp(filename);
  require(fd >= 0, "create backing file");
  unlink(filename);
  require(ftruncate(fd, size) == 0, "size backing file");
  auto* destination = static_cast<unsigned char*>(mmap(
      reinterpret_cast<void*>(0x210000000ull), size, writable,
      MAP_SHARED | MAP_FIXED_NOREPLACE, fd, 0));
  require(destination != MAP_FAILED, "map shared destination");

  require(idroid::memobj::vm_copy(reinterpret_cast<uint64_t>(source), size,
      reinterpret_cast<uint64_t>(destination)) == 0, "copy into shared destination");
  unsigned char actual[size];
  require(pread(fd, actual, size, 0) == static_cast<ssize_t>(size), "read backing file");
  require(memcmp(source, actual, size) == 0, "shared copy must update backing file");

  require(idroid::memobj::vm_copy(reinterpret_cast<uint64_t>(source + 3), 1021,
      reinterpret_cast<uint64_t>(destination + 7)) == 0, "unaligned copy");
  require(pread(fd, actual, 1021, 7) == 1021 && memcmp(source + 3, actual, 1021) == 0,
      "unaligned copy must update backing file");
  require(idroid::memobj::vm_copy(0, 0, 0) == 0, "empty copy");

  // Both endpoints are private. A shared mapping lies inside the copied range.
  auto* mixed = static_cast<unsigned char*>(mmap(
      reinterpret_cast<void*>(0x220000000ull), size, writable,
      MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED_NOREPLACE, -1, 0));
  require(mixed != MAP_FAILED, "map mixed destination");
  require(mmap(mixed + page * 2, page, writable, MAP_SHARED | MAP_FIXED, fd, 0) != MAP_FAILED,
      "map shared interior page");
  require(idroid::memobj::vm_copy(reinterpret_cast<uint64_t>(source), size,
      reinterpret_cast<uint64_t>(mixed)) == 0, "copy across mixed destination");
  require(pread(fd, actual, page, 0) == static_cast<ssize_t>(page) &&
      memcmp(source + page * 2, actual, page) == 0, "interior shared page must update file");

  munmap(source, size);
  munmap(destination, size);
  munmap(mixed, size);
  close(fd);
  puts("done");
}
