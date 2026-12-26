// SPDX-License-Identifier: GPL-3.0-or-later

// Disk images (.dmg) for macOS guests: attached by unpacking their volume on the host.
//
// macOS attaches an image through a kernel driver (IOHDIXController for hdiutil's
// diskimages-helper, AppleDiskImagesController for DiskImages2: diskimagescontroller /
// diskimagesiod / simdiskimaged / DiskImageMounter / diskutil image) that publishes a
// virtual block device, which diskarbitrationd or mount_apfs then mounts. ikernel has no
// block device or HFS+/APFS filesystem driver, so it provides two paths backed by fwprep:
//
// 1. Direct shortcuts for hdiutil (attach/detach/info via plan_exec) and DiskImageMounter
//    (Finder double-click via opening()): fwprep ("fwprep dmg", tools/fwprep/hfs.go) unpacks
//    the image into a staging folder under /Volumes and renames it atomically onto an empty
//    mount point.
// 2. Virtual DiskImages2 controller path (iokit.cpp AppleDiskImagesController /
//    AppleDiskImageDevice publishing disk16..disk23) paired with /sbin/mount_apfs
//    interception (plan_exec): used by CoreSimulator (simdiskimaged) and other DiskImages2
//    clients. Regular-file images mounted under /Library/Developer/CoreSimulator/ are
//    unpacked once into a content-addressed shared backing cache
//    (/Library/Developer/CoreSimulator/.idroid-cache/<size>-<sha256>, up to 2 entries LRU)
//    so concurrent runtime and verification mounts share one read-only backing while keeping
//    distinct fsids, mount points, and deterministic volume UUIDs; sparse bundles and /Volumes
//    mounts bypass the persistent cache.
//
// Every attached volume is added to the shared mount table (bsd_fs.cpp: add_volume): read-only
// (darwin::is_read_only_host_path -> EROFS), local, nosuid, nodev, typed apfs, with its own
// monotonic fsid, size, and EVFILT_FS VQ_MOUNT/VQ_UNMOUNT notifications. unmount(2) detaches
// it (EBUSY while open or mapped unless MNT_FORCE). On reboot, boot() cleans up any attached
// volumes left behind (using remove_tree for unpacked /Volumes folders and rmdir-only for
// cached mount placeholders marked with "c:<token>"), stale .idroid-attach-/.idroid-detach-
// hidden folders, and interrupted cache .staging-/.evict-/.meta.new directories.
#pragma once
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <string>

namespace idroid::diskimage {

// The room a volume's mount point and f_mntfromname have in the mount table (bsd_fs.cpp),
// their NULs included.
inline constexpr size_t kMountPointMax = 256;
inline constexpr size_t kSourceMax = 128;

// /Volumes' hidden folders of an attach unpacking (.idroid-attach-PID) and of an eject
// deleting (.idroid-detach-PID-N): what a boot finds of them was cut short, and goes. Read-only
// to the guest, always (bsd_fs.cpp: on_attached_volume): an eject killed in the middle leaves
// its folder, with what a descriptor kept into the volume reaches, until the next boot.
inline constexpr char kAttachPrefix[] = ".idroid-attach-";
inline constexpr char kDetachPrefix[] = ".idroid-detach-";

// An attached volume's folder carries its attachment's token (random, hex) in this xattr, and
// the list of attached volumes has it beside the folder's path: a boot removes a listed folder
// only when it still carries that token, never another folder made at that place since (a
// record an eject could not take out of the list). user.idroid.*: no guest lists it. The
// mount table keeps the token of a reservation too (trap::add_volume): an attach killed after
// moving its folder into place left a volume, which is mounted, not freed.
inline constexpr char kMarkAttr[] = "user.idroid.volume";
inline constexpr size_t kTokenBytes = 16;

// Whether a guest path is one of those folders or in one.
inline bool in_hidden_folder(const char* guest) {
  if (strncmp(guest, "/Volumes/", 9) == 0) {
    return strncmp(guest + 9, kAttachPrefix, sizeof kAttachPrefix - 1) == 0 ||
           strncmp(guest + 9, kDetachPrefix, sizeof kDetachPrefix - 1) == 0;
  }
  if (strncmp(guest, "/Library/Developer/CoreSimulator/", 33) == 0) {
    const char* rest = guest + 33;
    for (const char* p = rest; *p;) {
      if (strncmp(p, kAttachPrefix, sizeof kAttachPrefix - 1) == 0 ||
          strncmp(p, kDetachPrefix, sizeof kDetachPrefix - 1) == 0)
        return true;
      const char* slash = strchr(p, '/');
      if (!slash) break;
      p = slash + 1;
    }
  }
  return false;
}

// The f_mntfromname of the volume named `name` (UTF-8), into out (cap bytes, cap > 0):
// "idroid-dmg:" and the name %-escaped as a URL, with no spaces (with one, Finder lists no
// volume). Letters and digits of ASCII, '.', '_', '-' and whole UTF-8 characters are kept;
// any other byte (one that is no part of a valid character too) is escaped. A name too long
// is cut before the character or escape that does not fit, never inside one: statfs and
// ATTR_VOL_MOUNTEDDEVICE give no malformed UTF-8.
inline void mount_source(const char* name, char* out, size_t cap) {
  size_t n = 0;
  auto put = [&](const char* s, size_t len) {
    if (n + len >= cap) return false;
    memcpy(out + n, s, len);
    n += len;
    return true;
  };
  // The length of the valid UTF-8 character of two bytes or more at p, or 0.
  auto char_len = [](const unsigned char* p) -> size_t {
    unsigned char c = p[0];
    size_t len = c >= 0xc2 && c <= 0xdf ? 2 : c >= 0xe0 && c <= 0xef ? 3 : c >= 0xf0 && c <= 0xf4 ? 4 : 0;
    if (!len) return 0;
    // No overlong forms, surrogates or code points past U+10FFFF.
    unsigned char lo = c == 0xe0 ? 0xa0 : c == 0xf0 ? 0x90 : 0x80;
    unsigned char hi = c == 0xed ? 0x9f : c == 0xf4 ? 0x8f : 0xbf;
    if (p[1] < lo || p[1] > hi) return 0;
    for (size_t i = 2; i < len; ++i)
      if (p[i] < 0x80 || p[i] > 0xbf) return 0;
    return len;
  };
  if (cap == 0) return;
  if (put("idroid-dmg:", 11)) {
    for (const unsigned char* p = reinterpret_cast<const unsigned char*>(name); *p;) {
      unsigned char c = *p;
      if (size_t len = c >= 0x80 ? char_len(p) : 0) {
        if (!put(reinterpret_cast<const char*>(p), len)) break;
        p += len;
        continue;
      }
      bool plain = (c >= '0' && c <= '9') || (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || c == '.' ||
                   c == '_' || c == '-';
      static const char kHex[] = "0123456789ABCDEF";
      const char esc[3] = {'%', kHex[c >> 4], kHex[c & 15]};
      if (!(plain ? put(reinterpret_cast<const char*>(p), 1) : put(esc, 3))) break;
      ++p;
    }
  }
  out[n] = 0;
}

// These are called from traps, which run on the signal stack: their buffers stay in their own
// frames (diskimage.cpp defines them noinline), not in their callers'.

// The fwprep to read images with, instead of the one beside ikernel: for tests (null).
extern const char* g_fwprep;

// Attaches the image at guest path `image`. `mount_point`: where (a guest path), or null for
// /Volumes/NAME. `from_override`: explicit f_mntfromname (e.g. /dev/disk16s1s1 for mount_apfs).
// When `disk_slot >= 0 && disk_gen != 0`, coordinates publication and volume-label updates
// against that DiskImages2 device generation so an ejected or reused slot is never published.
// 0 and the mount point in `on` (an image attached already gives its volume's), or a Darwin
// errno and a message in `error`.
int attach(const char* image, const char* mount_point, bool browse, char* on, size_t on_cap, char* error,
           size_t error_cap, const char* from_override = nullptr, std::string* vol_name_out = nullptr,
           int disk_slot = -1, uint32_t disk_gen = 0);

// Detaches the volume mounted at guest path `on`: 0 or a Darwin errno (EBUSY while a process
// has one of its files open or mapped, unless forced).
int detach(const char* on, bool force);

// Parse only, borrowing the saved argv strings. No disk operation or lookup until
// the replacement image has loaded and a START_SUSPENDED child has resumed.
struct ExecRequest {
  const char *verb = nullptr, *target = nullptr, *mount_point = nullptr, *mount_root = nullptr;
  const char* dev_path = nullptr;
  bool attaching = false, plist = false, quiet = false, browse = true, force = false;
  bool mount_apfs = false;
  int disk_slot = -1;
};
bool plan_exec(const char* path, const char* const* argv, ExecRequest& request);
char** run_exec(const ExecRequest& request);  // argv for /bin/sh to print the result

// do_open's hook, before the open of host path `host_path` (Linux open flags): when it is
// DiskImageMounter opening a disk image, the image is attached and the process becomes a
// shell that announces and opens the volume (does not return then).
void opening(const char* host_path, int linux_flags);

// Whether this exec is the one that announces a volume coming or going: notifyutil -p
// com.apple.system.kernel.mount or .unmount. Those names are root's to post (notifyd), as
// KernelEventAgent does on macOS; the exec runs as a setuid-root one does (dyld ignores
// DYLD_ variables then), and can do nothing else.
bool root_exec(const char* path, char* const* argv);

// At boot, before the first process: the volumes an earlier boot attached are removed.
void boot();

}  // namespace idroid::diskimage
