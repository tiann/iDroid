// SPDX-License-Identifier: GPL-3.0-or-later

// Clean-room legacy bundle layout helper for LiveExec32-prepared ARM32 apps whose guest
// slice reports an SDK earlier than iOS 8.0. Pre-iOS-8 apps expect bundle resources under
// the app's data container layout; LiveExec32 manages an inner symlink inside Documents/
// once the installer publishes the outer managed symlink:
//   <DataContainer>/LiveExec32.app -> Documents/.LiveExec32.app
//
// Interface reference: LiveContainer/LiveExec32 public header include/LC32LegacyBundleLayout.h
// and Mach-O / Fat Mach-O header formats (EXTERNAL_HEADERS/mach-o/{loader,fat}.h).
#ifndef IDROID_LEGACY_BUNDLE_LAYOUT_H
#define IDROID_LEGACY_BUNDLE_LAYOUT_H

#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <mach-o/fat.h>
#include <mach-o/loader.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#ifdef __cplusplus
extern "C" {
#endif

#define IDROID_LC32_ALIAS_NAME "LiveExec32.app"
#define IDROID_LC32_MANAGED_TARGET "Documents/.LiveExec32.app"
#define IDROID_LC32_INNER_ALIAS_NAME ".LiveExec32.app"

static inline uint32_t idroid_lc32_be32(const uint8_t* p) {
  return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) | ((uint32_t)p[2] << 8) | p[3];
}

static inline uint32_t idroid_lc32_le32(const uint8_t* p) {
  uint32_t v;
  memcpy(&v, p, sizeof v);
  return v;
}

static inline uint64_t idroid_lc32_le64(const uint8_t* p) {
  uint64_t v;
  memcpy(&v, p, sizeof v);
  return v;
}

static inline bool idroid_lc32_pread_all(int fd, void* dst, size_t len, uint64_t off) {
  uint8_t* out = (uint8_t*)dst;
  size_t done = 0;
  while (done < len) {
    ssize_t n = pread(fd, out + done, len - done, (off_t)(off + done));
    if (n < 0) {
      if (errno == EINTR) continue;
      return false;
    }
    if (n == 0) return false;
    done += (size_t)n;
  }
  return true;
}

static inline bool idroid_lc32_slice_has_shim(int fd, uint64_t slice_off, uint64_t slice_size) {
  static const char kMarker[] = "LiveExec32InjectedShim:1";
  if (slice_size < sizeof(struct mach_header_64)) return false;
  uint8_t hdr[32];
  if (!idroid_lc32_pread_all(fd, hdr, sizeof hdr, slice_off)) return false;
  if (idroid_lc32_le32(hdr) != MH_MAGIC_64 ||
      idroid_lc32_le32(hdr + 4) != (uint32_t)CPU_TYPE_ARM64 ||
      idroid_lc32_le32(hdr + 12) != MH_EXECUTE) {
    return false;
  }
  uint32_t ncmds = idroid_lc32_le32(hdr + 16);
  uint32_t sizeofcmds = idroid_lc32_le32(hdr + 20);
  if (sizeofcmds > slice_size - 32u || ncmds > 65536u) return false;
  uint8_t* cmds = (uint8_t*)malloc(sizeofcmds);
  if (!cmds) return false;
  bool found = false;
  bool has_ios_build = false;
  if (idroid_lc32_pread_all(fd, cmds, sizeofcmds, slice_off + 32u)) {
    uint32_t off = 0;
    for (uint32_t i = 0; i < ncmds && off + 8u <= sizeofcmds; ++i) {
      uint32_t cmd = idroid_lc32_le32(cmds + off);
      uint32_t cmdsize = idroid_lc32_le32(cmds + off + 4);
      if (cmdsize < 8u || cmdsize > sizeofcmds - off) break;
      if (cmd == LC_BUILD_VERSION && cmdsize >= 12u) {
        has_ios_build = idroid_lc32_le32(cmds + off + 8) == PLATFORM_IOS;
      } else if (cmd == LC_SEGMENT_64 && cmdsize >= 72u &&
                 strncmp((const char*)(cmds + off + 8), "__TEXT", 16) == 0) {
        uint32_t nsects = idroid_lc32_le32(cmds + off + 64);
        if (nsects <= (cmdsize - 72u) / 80u) {
          for (uint32_t s = 0; s < nsects; ++s) {
            const uint8_t* sect = cmds + off + 72u + s * 80u;
            if (strncmp((const char*)sect, "__lc32shim", 16) != 0 ||
                strncmp((const char*)(sect + 16), "__TEXT", 16) != 0) {
              continue;
            }
            uint64_t ssize = idroid_lc32_le64(sect + 40);
            uint32_t soff = idroid_lc32_le32(sect + 48);
            if (ssize == sizeof(kMarker) && soff <= slice_size && ssize <= slice_size - soff) {
              char buf[sizeof(kMarker)];
              if (idroid_lc32_pread_all(fd, buf, sizeof buf, slice_off + soff) &&
                  memcmp(buf, kMarker, sizeof buf) == 0) {
                found = true;
              }
            }
          }
        }
      }
      off += cmdsize;
    }
  }
  free(cmds);
  return found && has_ios_build;
}

static inline bool idroid_lc32_arm32_is_pre_ios8(int fd, uint64_t slice_off, uint64_t slice_size) {
  if (slice_size < 28u) return false;
  uint8_t hdr[28];
  if (!idroid_lc32_pread_all(fd, hdr, sizeof hdr, slice_off)) return false;
  if (idroid_lc32_le32(hdr) != MH_MAGIC ||
      idroid_lc32_le32(hdr + 4) != (uint32_t)CPU_TYPE_ARM ||
      idroid_lc32_le32(hdr + 12) != MH_EXECUTE) {
    return false;
  }
  uint32_t ncmds = idroid_lc32_le32(hdr + 16);
  uint32_t sizeofcmds = idroid_lc32_le32(hdr + 20);
  if (sizeofcmds > slice_size - 28u || ncmds > 65536u) return false;
  uint8_t* cmds = (uint8_t*)malloc(sizeofcmds);
  if (!cmds) return false;
  bool pre_ios8 = true;
  if (idroid_lc32_pread_all(fd, cmds, sizeofcmds, slice_off + 28u)) {
    uint32_t off = 0;
    for (uint32_t i = 0; i < ncmds && off + 8u <= sizeofcmds; ++i) {
      uint32_t cmd = idroid_lc32_le32(cmds + off);
      uint32_t cmdsize = idroid_lc32_le32(cmds + off + 4);
      if (cmdsize < 8u || cmdsize > sizeofcmds - off) break;
      if (cmd == LC_VERSION_MIN_IPHONEOS && cmdsize >= 16u) {
        if (idroid_lc32_le32(cmds + off + 12) >= (8u << 16)) pre_ios8 = false;
      } else if (cmd == LC_BUILD_VERSION && cmdsize >= 20u) {
        if (idroid_lc32_le32(cmds + off + 8) != PLATFORM_IOS ||
            idroid_lc32_le32(cmds + off + 16) >= (8u << 16)) {
          pre_ios8 = false;
        }
      }
      off += cmdsize;
    }
  } else {
    pre_ios8 = false;
  }
  free(cmds);
  return pre_ios8;
}

static inline bool idroid_lc32_needs_legacy_layout(const char* exe_path) {
  if (!exe_path || exe_path[0] == '\0') return false;
  int fd = open(exe_path, O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
  if (fd < 0) return false;
  struct stat st;
  bool needed = false;
  if (fstat(fd, &st) == 0 && S_ISREG(st.st_mode) && st.st_size >= 8) {
    uint64_t fsize = (uint64_t)st.st_size;
    uint8_t fat[8];
    if (idroid_lc32_pread_all(fd, fat, sizeof fat, 0) && idroid_lc32_be32(fat) == FAT_MAGIC) {
      uint32_t nfat = idroid_lc32_be32(fat + 4);
      uint64_t hdr_end = 8u + (uint64_t)nfat * 20u;
      if (nfat >= 2u && nfat <= 32u && hdr_end <= fsize) {
        bool shim_ok = false;
        bool guest_ok = false;
        bool valid = true;
        for (uint32_t i = 0; i < nfat && valid; ++i) {
          uint8_t ent[20];
          if (!idroid_lc32_pread_all(fd, ent, sizeof ent, 8u + (uint64_t)i * 20u)) {
            valid = false;
            break;
          }
          uint32_t cpu = idroid_lc32_be32(ent);
          uint32_t sub = idroid_lc32_be32(ent + 4);
          uint32_t off = idroid_lc32_be32(ent + 8);
          uint32_t size = idroid_lc32_be32(ent + 12);
          if (off < hdr_end || off > fsize || size > fsize - off) {
            valid = false;
            break;
          }
          if (i == 0 && cpu == (uint32_t)CPU_TYPE_ARM64 &&
              (sub & ~(uint32_t)CPU_SUBTYPE_MASK) == (uint32_t)CPU_SUBTYPE_ARM64_ALL) {
            shim_ok = idroid_lc32_slice_has_shim(fd, off, size);
            if (!shim_ok) valid = false;
          } else if (cpu == (uint32_t)CPU_TYPE_ARM) {
            if (!idroid_lc32_arm32_is_pre_ios8(fd, off, size)) {
              valid = false;
            } else {
              guest_ok = true;
            }
          } else {
            valid = false;
          }
        }
        needed = valid && shim_ok && guest_ok;
      }
    }
  }
  close(fd);
  return needed;
}

static inline int idroid_lc32_check_outer_link(int home_fd) {
  struct stat st;
  if (fstatat(home_fd, IDROID_LC32_ALIAS_NAME, &st, AT_SYMLINK_NOFOLLOW) != 0) return errno;
  if (!S_ISLNK(st.st_mode)) return EEXIST;
  char target[sizeof(IDROID_LC32_MANAGED_TARGET)];
  ssize_t n = readlinkat(home_fd, IDROID_LC32_ALIAS_NAME, target, sizeof target);
  if (n < 0) return errno;
  return ((size_t)n == sizeof(IDROID_LC32_MANAGED_TARGET) - 1 &&
          memcmp(target, IDROID_LC32_MANAGED_TARGET, (size_t)n) == 0)
             ? 0
             : EEXIST;
}

static inline int idroid_lc32_create_legacy_outer_link(const char* home_path) {
  if (!home_path || home_path[0] != '/' || home_path[1] == '\0') return EINVAL;
  size_t len = strnlen(home_path, PATH_MAX);
  if (len == PATH_MAX) return ENAMETOOLONG;
  char home[PATH_MAX];
  memcpy(home, home_path, len + 1);
  while (len > 1 && home[len - 1] == '/') home[--len] = '\0';
  for (const char* p = home + 1; *p;) {
    const char* end = strchr(p, '/');
    size_t sz = end ? (size_t)(end - p) : strlen(p);
    if ((sz == 1 && p[0] == '.') || (sz == 2 && p[0] == '.' && p[1] == '.')) return EINVAL;
    if (!end) break;
    p = end + 1;
  }
  char resolved[PATH_MAX];
  if (!realpath(home, resolved) || resolved[1] == '\0') return errno ? errno : EINVAL;

  int home_fd = open(home, O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
  if (home_fd < 0) return errno;
  int docs_fd = openat(home_fd, "Documents", O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
  int res = docs_fd < 0 ? errno : idroid_lc32_check_outer_link(home_fd);
  if (docs_fd >= 0 && res == ENOENT) {
    struct stat inner;
    if (fstatat(docs_fd, IDROID_LC32_INNER_ALIAS_NAME, &inner, AT_SYMLINK_NOFOLLOW) == 0) {
      res = EEXIST;
    } else if (errno != ENOENT) {
      res = errno;
    } else if (symlinkat(IDROID_LC32_MANAGED_TARGET, home_fd, IDROID_LC32_ALIAS_NAME) == 0) {
      res = 0;
    } else {
      res = errno == EEXIST ? idroid_lc32_check_outer_link(home_fd) : errno;
    }
  }
  if (docs_fd >= 0) close(docs_fd);
  close(home_fd);
  return res;
}

#ifdef __cplusplus
}
#endif

#endif
