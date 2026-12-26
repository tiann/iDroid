// SPDX-License-Identifier: GPL-3.0-or-later

#include "diskimage.h"

#include <dirent.h>
#include <fcntl.h>
#include <ftw.h>
#include <poll.h>
#include <signal.h>
#include <spawn.h>
#include <sys/file.h>
#include <sys/random.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <sys/xattr.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <cctype>
#include <cerrno>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <string_view>
#include <vector>

#include "darwin.h"
#include "iokit.h"
#include "log.h"
#include "path.h"
#include "proc.h"
#include "trap.h"

namespace idroid { extern char g_exe_path[1024]; }

namespace idroid::diskimage {
namespace {

namespace d = idroid::darwin;

// MNT_RDONLY, NOSUID, NODEV, LOCAL, DOVOLFS, IGNORE_OWNERSHIP: as a disk image's volume is
// mounted (owners ignored: its files are the user's). MNT_DONTBROWSE for -nobrowse.
constexpr uint32_t kVolumeFlags = 0x1 | 0x8 | 0x10 | 0x1000 | 0x8000 | 0x200000;
constexpr uint32_t kDontBrowse = 0x100000;
constexpr int kMaxListed = 16;  // hdiutil info's and detach's look at the volumes attached

bool make_token(char* out, size_t cap) {
  unsigned char raw[kTokenBytes];
  if (cap < 2 * kTokenBytes + 1 || getrandom(raw, sizeof raw, 0) != static_cast<ssize_t>(sizeof raw)) return false;
  for (size_t i = 0; i < kTokenBytes; ++i) snprintf(out + 2 * i, 3, "%02x", raw[i]);
  return true;
}

// The list of attached volumes' host paths, one a line, for the next boot to remove
// (attached-volumes beside the root), and suffix's files beside it. On the heap: this runs on
// the signal stack.
std::string list_path(const char* suffix) { return std::string(path::root()) + "/../attached-volumes" + suffix; }

// The list's lock (flock of attached-volumes.lock: every process's attaches and ejects), held
// while a volume enters or leaves the mount table and its folder comes to or leaves its mount
// point, and the list is changed to match: an eject never takes out the record of, or moves
// away, a volume attached at the same place meanwhile. -1: it cannot be had.
int lock_list() {
  int fd = open(list_path(".lock").c_str(), O_RDWR | O_CREAT | O_CLOEXEC, 0600);
  if (fd < 0) return -1;
  int r;
  while ((r = flock(fd, LOCK_EX)) != 0 && errno == EINTR) {}
  if (r != 0) {
    close(fd);
    return -1;
  }
  return fd;
}

void unlock_list(int fd) {
  if (fd >= 0) close(fd);
}

// Adds `host` with its attachment's token to the list (its lock held), or with remove takes
// it out: true when done. A line is "TOKEN PATH". The list is replaced whole (a new one
// renamed over it), so it is never seen half written, and on a failure the one before stays.
bool update_list(int lock, const char* token, const char* host, bool remove) {
  if (lock < 0) return false;
  std::string lf = list_path(""), tmp = list_path(".new"), all, out;
  int fd = open(lf.c_str(), O_RDONLY | O_CLOEXEC);
  if (fd >= 0) {
    std::string buf(4096, '\0');
    for (;;) {
      ssize_t n = read(fd, buf.data(), buf.size());
      if (n > 0) {
        all.append(buf.data(), static_cast<size_t>(n));
      } else if (n == 0) {
        break;
      } else if (errno != EINTR) {
        close(fd);
        return false;
      }
    }
    close(fd);
  } else if (errno != ENOENT) {
    return false;
  }
  size_t pos = 0;
  while (pos < all.size()) {
    size_t nl = all.find('\n', pos);
    if (nl == std::string::npos) nl = all.size();
    std::string_view line(all.data() + pos, nl - pos);
    size_t sp = line.find(' ');
    if (sp != std::string_view::npos && line.substr(sp + 1) != host) out.append(line).push_back('\n');
    pos = nl + 1;
  }
  if (!remove) out.append(token).append(" ").append(host).push_back('\n');
  fd = open(tmp.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
  if (fd < 0) return false;
  size_t done = 0;
  while (done < out.size()) {
    ssize_t n = write(fd, out.data() + done, out.size() - done);
    if (n > 0) done += static_cast<size_t>(n);
    else if (n < 0 && errno == EINTR) continue;
    else break;
  }
  bool ok = done == out.size() && fsync(fd) == 0;
  if (close(fd) != 0) ok = false;
  if (!ok || rename(tmp.c_str(), lf.c_str()) != 0) {
    unlink(tmp.c_str());
    return false;
  }
  return true;
}

int remove_one(const char* p, const struct stat*, int type, struct FTW*) {
  if (type == FTW_DP) rmdir(p);
  else unlink(p);
  return 0;
}

void remove_tree(const char* host) { nftw(host, remove_one, 32, FTW_DEPTH | FTW_PHYS); }

// An attach's or eject's hidden folder of /Volumes (host), counted while it may be there
// (trap::hidden_folder_made): until it is gone at the end, or for good if it could not all be
// removed (a boot removes it) or this process is killed first.
struct HiddenFolder {
  const char* host;
  explicit HiddenFolder(const char* h) : host(h) { trap::hidden_folder_made(); }
  ~HiddenFolder() {
    struct stat st;
    if (lstat(host, &st) != 0 && errno == ENOENT) trap::hidden_folder_gone();
  }
};

// What is at a volume's place: 0 nothing, 1 an empty folder (a mount point made for it), -1
// anything else (not to be taken).
int place_kind(const char* host) {
  struct stat st;
  if (lstat(host, &st) != 0) return errno == ENOENT ? 0 : -1;
  if (!S_ISDIR(st.st_mode)) return -1;
  DIR* dir = opendir(host);
  if (!dir) return -1;
  int kind = 1;
  while (dirent* e = readdir(dir))
    if (strcmp(e->d_name, ".") != 0 && strcmp(e->d_name, "..") != 0) kind = -1;
  closedir(dir);
  return kind;
}

// fwprep beside ikernel: the app's libfwprep.so (its native libraries are ikernel's
// directory), or a host build's fwprep.
bool fwprep_path(char* out, size_t cap) {
  if (g_fwprep) {
    snprintf(out, cap, "%s", g_fwprep);
    return access(out, X_OK) == 0;
  }
  char exe[path::kMax];
  ssize_t n = readlink("/proc/self/exe", exe, sizeof exe - 1);
  if (n <= 0) return false;
  exe[n] = 0;
  char* slash = strrchr(exe, '/');
  if (!slash) return false;
  *slash = 0;
  for (const char* name : {"libfwprep.so", "fwprep"}) {
    snprintf(out, cap, "%s/%s", exe, name);
    if (access(out, X_OK) == 0) return true;
  }
  return false;
}

// Runs `fwprep dmg image dest`: 0, the volume's name and its size and free space, or an errno
// and fwprep's message. When `source_fd >= 0`, passes that pinned descriptor explicitly as
// child fd 3 (`/proc/self/fd/3`) so fwprep reads the exact open file hashed by the caller.
int unpack(const char* image, const char* dest, std::string* name, uint64_t* size, uint64_t* free,
           std::string* error, int source_fd = -1) {
  char prog[path::kMax];
  if (!fwprep_path(prog, sizeof prog)) {
    *error = "no fwprep to read disk images with";
    return d::ENXIO_;
  }
  int pfd[2];
  if (pipe2(pfd, O_CLOEXEC) != 0) return d::err(errno);
  // Keep child fd 3 free for source_fd when explicitly inheriting the pinned source file.
  int pass_fd = source_fd;
  int dup_src = -1;
  if (pass_fd >= 0 && pass_fd <= 3) {
    dup_src = fcntl(pass_fd, F_DUPFD_CLOEXEC, 4);
    if (dup_src < 0) {
      int de = errno;
      close(pfd[0]);
      close(pfd[1]);
      *error = std::string("cannot dup disk image descriptor: ") + strerror(de);
      return d::err(de);
    }
    pass_fd = dup_src;
  }
  posix_spawn_file_actions_t fa;
  posix_spawn_file_actions_init(&fa);
  posix_spawn_file_actions_addopen(&fa, 0, "/dev/null", O_RDONLY, 0);
  posix_spawn_file_actions_adddup2(&fa, pfd[1], 1);
  posix_spawn_file_actions_adddup2(&fa, pfd[1], 2);
  if (pass_fd >= 0) {
    // dup2 to fd 3 clears FD_CLOEXEC on child fd 3 while leaving pass_fd CLOEXEC.
    posix_spawn_file_actions_adddup2(&fa, pass_fd, 3);
  }
  posix_spawnattr_t at;
  posix_spawnattr_init(&at);
  sigset_t none, all;
  sigemptyset(&none);
  sigfillset(&all);
  sigdelset(&all, SIGKILL);
  sigdelset(&all, SIGSTOP);
  posix_spawnattr_setsigmask(&at, &none);  // not the trap handler's blocked signals
  posix_spawnattr_setsigdefault(&at, &all);
  posix_spawnattr_setflags(&at, POSIX_SPAWN_SETSIGMASK | POSIX_SPAWN_SETSIGDEF);
  const char* img_arg = pass_fd >= 0 ? "/proc/self/fd/3" : image;
  char* argv[] = {const_cast<char*>("fwprep"), const_cast<char*>("dmg"), const_cast<char*>(img_arg),
                  const_cast<char*>(dest), nullptr};
  // FWPREP_PARENT: fwprep ends with this thread (parent_linux.go), so an extraction does not
  // go on after the guest is powered off or the program asking is killed.
  char parent[32];
  snprintf(parent, sizeof parent, "FWPREP_PARENT=%d", static_cast<int>(getpid()));
  char* envp[] = {const_cast<char*>("PATH=/system/bin"), parent, nullptr};
  pid_t pid = -1;
  int r = posix_spawn(&pid, prog, &fa, &at, argv, envp);
  posix_spawn_file_actions_destroy(&fa);
  posix_spawnattr_destroy(&at);
  if (dup_src >= 0) close(dup_src);
  close(pfd[1]);
  if (r != 0) {
    close(pfd[0]);
    *error = std::string("cannot run fwprep: ") + strerror(r);
    return d::err(r);
  }
  // Its output until it ends. A guest process forked meanwhile holds the pipe too, so its
  // end is also looked for (the kernel's reaper may have collected it: ECHILD).
  std::string out;
  int status = -1;
  bool ended = false;
  for (;;) {
    struct pollfd p{pfd[0], POLLIN, 0};
    int pr = poll(&p, 1, ended ? 0 : 500);
    if (pr > 0) {
      char buf[4096];
      ssize_t n = read(pfd[0], buf, sizeof buf);
      if (n > 0) {
        if (out.size() < 65536) out.append(buf, static_cast<size_t>(n));
        continue;
      }
      if (n == 0) break;
      if (errno == EINTR) continue;
      break;
    }
    if (pr < 0 && errno == EINTR) continue;
    if (ended) break;
    int st;
    pid_t w = waitpid(pid, &st, WNOHANG);
    if (w == pid) {
      status = st;
      ended = true;
    } else if (w < 0 && errno != EINTR && kill(pid, 0) != 0) {
      ended = true;
    }
  }
  close(pfd[0]);
  if (!ended) {
    int st;
    pid_t w;
    do {
      w = waitpid(pid, &st, 0);
    } while (w < 0 && errno == EINTR);
    if (w == pid) status = st;
  }
  // Its records, a line each: "capacity TOTAL FREE", "volume NAME" (the rest of the line).
  bool named = false;
  for (size_t pos = 0; pos < out.size();) {
    size_t nl = out.find('\n', pos);
    std::string line = out.substr(pos, nl == std::string::npos ? std::string::npos : nl - pos);
    pos = nl == std::string::npos ? out.size() : nl + 1;
    unsigned long long s = 0, f = 0;
    if (line.compare(0, 9, "capacity ") == 0 && sscanf(line.c_str() + 9, "%llu %llu", &s, &f) == 2) {
      *size = s;
      *free = f;
    } else if (line.compare(0, 7, "volume ") == 0 && line.size() > 7) {
      *name = line.substr(7);
      named = true;
    }
  }
  if (named && status <= 0) return 0;  // -1: ended, collected by the reaper
  // The message: its last line ("error ..." from main.go).
  while (!out.empty() && out.back() == '\n') out.pop_back();
  size_t nl = out.rfind('\n');
  *error = nl == std::string::npos ? out : out.substr(nl + 1);
  if (error->compare(0, 6, "error ") == 0) error->erase(0, 6);
  if (error->empty()) *error = "the image could not be read";
  if (error->find("not enough space") != std::string::npos ||
      error->find("no space left on device") != std::string::npos)
    return d::ENOSPC_;
  return d::EINVAL_;
}

bool ends_with(std::string_view s, std::string_view t) { return s.size() >= t.size() && s.substr(s.size() - t.size()) == t; }

bool image_name(std::string_view p) {
  size_t dot = p.rfind('.');
  if (dot == std::string_view::npos) return false;
  std::string ext(p.substr(dot + 1));
  for (char& c : ext) c = static_cast<char>(tolower(static_cast<unsigned char>(c)));
  return ext == "dmg" || ext == "cdr" || ext == "iso" || ext == "img" || ext == "toast" || ext == "udif" ||
         ext == "sparseimage" || ext == "sparsebundle";
}

std::string xml_escape(const std::string& s) {
  std::string r;
  for (char c : s) {
    if (c == '&') r += "&amp;";
    else if (c == '<') r += "&lt;";
    else if (c == '>') r += "&gt;";
    else r += c;
  }
  return r;
}

char** make_argv(std::initializer_list<std::string> args) {
  char** v = static_cast<char**>(calloc(args.size() + 1, sizeof(char*)));
  size_t i = 0;
  for (const std::string& a : args) v[i++] = strdup(a.c_str());
  return v;
}

// The device the volume pretends to be on (hdiutil prints one): disk4 onwards, by its slot.
int disk_number(const char* on) {
  std::vector<trap::AttachedVolume> vols(kMaxListed);
  int count = trap::list_volumes(vols.data(), kMaxListed);
  for (int i = 0; i < count; ++i)
    if (strcmp(vols[i].on, on) == 0) return vols[i].disk;
  return 4;
}

// Whether a process has a file of the volume at host path `host` open or mapped (a program
// running from it, a document open): a guest process is a host one, so /proc tells. Folders
// open (a Finder window, a watcher) do not count.
bool in_use(const char* host) {
  size_t n = strlen(host);
  auto under = [&](const char* p) { return strncmp(p, host, n) == 0 && (p[n] == '/' || p[n] == 0); };
  // The guest's processes only (proc::host_pids): the whole of /proc is slow to look at as
  // the app's user, and no other process has the volume's files.
  std::vector<int32_t> pids(proc::kMaxProcs);
  int count = proc::host_pids(pids.data(), proc::kMaxProcs);
  for (int i = 0; i < count; ++i) {
    long pid = pids[i];
    if (pid <= 0) continue;
    char dir[64];
    snprintf(dir, sizeof dir, "/proc/%ld/fd", pid);
    bool busy = false;
    if (DIR* fds = opendir(dir)) {
      while (dirent* f = readdir(fds)) {
        if (f->d_name[0] == '.') continue;
        char link[96], target[path::kMax];
        snprintf(link, sizeof link, "%s/%s", dir, f->d_name);
        ssize_t len = readlink(link, target, sizeof target - 1);
        if (len <= 0) continue;
        target[len] = 0;
        struct stat st;
        if (under(target) && stat(target, &st) == 0 && !S_ISDIR(st.st_mode)) {
          busy = true;
          break;
        }
      }
      closedir(fds);
    }
    if (busy) return true;
    snprintf(dir, sizeof dir, "/proc/%ld/maps", pid);
    if (FILE* maps = fopen(dir, "re")) {
      char line[path::kMax + 128];
      while (!busy && fgets(line, sizeof line, maps)) {
        char* slash = strchr(line, '/');
        if (!slash) continue;
        slash[strcspn(slash, "\n")] = 0;
        busy = under(slash);
      }
      fclose(maps);
    }
    if (busy) return true;
  }
  return false;
}

// Whether a guest path is a mount point this attaches at: /Volumes/NAME, one level below,
// or under /Library/Developer/CoreSimulator/ (for simdiskimaged's /sbin/mount_apfs mounts).
bool volumes_child(const char* guest) {
  return strncmp(guest, "/Volumes/", 9) == 0 && guest[9] && guest[9] != '.' && !strchr(guest + 9, '/');
}

bool core_simulator_mount_point(const char* guest) {
  return strncmp(guest, "/Library/Developer/CoreSimulator/", 33) == 0 && guest[33] &&
         guest[33] != '.' && !strstr(guest, "/../") && !strstr(guest, "/.idroid-");
}

bool allowed_mount_point(const char* guest) {
  return volumes_child(guest) || core_simulator_mount_point(guest);
}

constexpr char kCacheDirGuest[] = "/Library/Developer/CoreSimulator/.idroid-cache";
constexpr size_t kMaxCacheEntries = 2;

// Clean-room FIPS 180-4 SHA-256 over a regular disk image file so cache keys reflect
// every byte of the image (including mid-file edits that keep file size unchanged).
struct Sha256 {
  uint32_t h[8] = {
      0x6a09e667u, 0xbb67ae85u, 0x3c6ef372u, 0xa54ff53au,
      0x510e527fu, 0x9b05688cu, 0x1f83d9abu, 0x5be0cd19u,
  };
  uint64_t bits = 0;
  uint8_t buf[64] = {};
  size_t used = 0;

  static uint32_t rotr(uint32_t x, unsigned n) { return (x >> n) | (x << (32 - n)); }

  void block(const uint8_t b[64]) {
    static constexpr uint32_t k[64] = {
        0x428a2f98u, 0x71374491u, 0xb5c0fbcfu, 0xe9b5dba5u, 0x3956c25bu, 0x59f111f1u, 0x923f82a4u, 0xab1c5ed5u,
        0xd807aa98u, 0x12835b01u, 0x243185beu, 0x550c7dc3u, 0x72be5d74u, 0x80deb1feu, 0x9bdc06a7u, 0xc19bf174u,
        0xe49b69c1u, 0xefbe4786u, 0x0fc19dc6u, 0x240ca1ccu, 0x2de92c6fu, 0x4a7484aau, 0x5cb0a9dcu, 0x76f988dau,
        0x983e5152u, 0xa831c66du, 0xb00327c8u, 0xbf597fc7u, 0xc6e00bf3u, 0xd5a79147u, 0x06ca6351u, 0x14292967u,
        0x27b70a85u, 0x2e1b2138u, 0x4d2c6dfcu, 0x53380d13u, 0x650a7354u, 0x766a0abbu, 0x81c2c92eu, 0x92722c85u,
        0xa2bfe8a1u, 0xa81a664bu, 0xc24b8b70u, 0xc76c51a3u, 0xd192e819u, 0xd6990624u, 0xf40e3585u, 0x106aa070u,
        0x19a4c116u, 0x1e376c08u, 0x2748774cu, 0x34b0bcb5u, 0x391c0cb3u, 0x4ed8aa4au, 0x5b9cca4fu, 0x682e6ff3u,
        0x748f82eeu, 0x78a5636fu, 0x84c87814u, 0x8cc70208u, 0x90befffau, 0xa4506cebu, 0xbef9a3f7u, 0xc67178f2u,
    };
    uint32_t w[64];
    for (int i = 0; i < 16; ++i) {
      w[i] = (uint32_t(b[4 * i]) << 24) | (uint32_t(b[4 * i + 1]) << 16) |
             (uint32_t(b[4 * i + 2]) << 8) | uint32_t(b[4 * i + 3]);
    }
    for (int i = 16; i < 64; ++i) {
      uint32_t s0 = rotr(w[i - 15], 7) ^ rotr(w[i - 15], 18) ^ (w[i - 15] >> 3);
      uint32_t s1 = rotr(w[i - 2], 17) ^ rotr(w[i - 2], 19) ^ (w[i - 2] >> 10);
      w[i] = w[i - 16] + s0 + w[i - 7] + s1;
    }
    uint32_t a = h[0], b0 = h[1], c = h[2], d0 = h[3], e = h[4], f = h[5], g = h[6], hh = h[7];
    for (int i = 0; i < 64; ++i) {
      uint32_t S1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25);
      uint32_t ch = (e & f) ^ ((~e) & g);
      uint32_t t1 = hh + S1 + ch + k[i] + w[i];
      uint32_t S0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22);
      uint32_t maj = (a & b0) ^ (a & c) ^ (b0 & c);
      uint32_t t2 = S0 + maj;
      hh = g; g = f; f = e; e = d0 + t1;
      d0 = c; c = b0; b0 = a; a = t1 + t2;
    }
    h[0] += a; h[1] += b0; h[2] += c; h[3] += d0;
    h[4] += e; h[5] += f; h[6] += g; h[7] += hh;
  }

  void update(const uint8_t* data, size_t n) {
    bits += uint64_t(n) * 8;
    while (n > 0) {
      if (used == 0 && n >= 64) {
        block(data);
        data += 64;
        n -= 64;
      } else {
        size_t take = std::min(n, 64 - used);
        memcpy(buf + used, data, take);
        used += take;
        data += take;
        n -= take;
        if (used == 64) {
          block(buf);
          used = 0;
        }
      }
    }
  }

  void finish(char hex[65]) {
    buf[used++] = 0x80;
    if (used > 56) {
      memset(buf + used, 0, 64 - used);
      block(buf);
      used = 0;
    }
    memset(buf + used, 0, 56 - used);
    for (int i = 0; i < 8; ++i) buf[56 + i] = static_cast<uint8_t>((bits >> (56 - 8 * i)) & 0xffu);
    block(buf);
    for (int i = 0; i < 8; ++i) snprintf(hex + i * 8, 9, "%08x", h[i]);
    hex[64] = 0;
  }
};

constexpr char kQuarantineAttr[] = "user.com.apple.quarantine";
constexpr int kCacheBypass = -2;

// Computes a full-content + quarantine-provenance digest key for an already-open regular
// image descriptor. Returns false for non-regular files or on read/xattr errors so the
// caller bypasses the persistent cache rather than sharing mismatched content or metadata.
bool cache_key_for_fd(int fd, struct stat* st_out, std::string* key_out) {
  if (fd < 0) return false;
  struct stat fst {};
  if (fstat(fd, &fst) != 0 || !S_ISREG(fst.st_mode) || fst.st_size < 0) return false;
  Sha256 sha;
  // Include presence and exact value of user.com.apple.quarantine (propagated by fwprep
  // tools/fwprep/hfs.go & macapps_linux.go) so byte-identical images with different
  // download provenance never share a cached extraction.
  std::vector<uint8_t> qbuf(65536);
  ssize_t qn = fgetxattr(fd, kQuarantineAttr, qbuf.data(), qbuf.size());
  if (qn >= 0) {
    const uint8_t tag[3] = {'Q', '1', ':'};
    sha.update(tag, sizeof tag);
    uint64_t qlen = static_cast<uint64_t>(qn);
    sha.update(reinterpret_cast<const uint8_t*>(&qlen), sizeof qlen);
    if (qn > 0) sha.update(qbuf.data(), static_cast<size_t>(qn));
  } else if (errno == ENODATA || errno == ENOTSUP || errno == EOPNOTSUPP) {
    const uint8_t tag[3] = {'Q', '0', ':'};
    sha.update(tag, sizeof tag);
  } else {
    return false;
  }
  const uint8_t dtag[2] = {'D', ':'};
  sha.update(dtag, sizeof dtag);
  if (lseek(fd, 0, SEEK_SET) != 0) return false;
  std::vector<uint8_t> chunk(256 * 1024);
  uint64_t total = 0;
  for (;;) {
    ssize_t r = read(fd, chunk.data(), chunk.size());
    if (r < 0) {
      if (errno == EINTR) continue;
      return false;
    }
    if (r == 0) break;
    sha.update(chunk.data(), static_cast<size_t>(r));
    total += static_cast<uint64_t>(r);
  }
  if (total != static_cast<uint64_t>(fst.st_size)) return false;
  char hex[65];
  sha.finish(hex);
  char buf[128];
  snprintf(buf, sizeof buf, "%llu-%s", static_cast<unsigned long long>(total), hex);
  if (st_out) *st_out = fst;
  *key_out = buf;
  return true;
}

bool cache_root_path(char* out, size_t cap, bool create) {
  if (path::resolve(kCacheDirGuest, false, out) != 0) return false;
  if (create) {
    char sim[path::kMax];
    if (path::resolve("/Library/Developer/CoreSimulator", false, sim) == 0) mkdir(sim, 0755);
    if (mkdir(out, 0700) != 0 && errno != EEXIST) return false;
  }
  struct stat st;
  return stat(out, &st) == 0 && S_ISDIR(st.st_mode);
}

int lock_cache(const char* cache_root) {
  std::string lock_path = std::string(cache_root) + "/.cache.lock";
  int fd = open(lock_path.c_str(), O_RDWR | O_CREAT | O_CLOEXEC, 0600);
  if (fd < 0) return -1;
  int r;
  while ((r = flock(fd, LOCK_EX)) != 0 && errno == EINTR) {}
  if (r != 0) {
    close(fd);
    return -1;
  }
  return fd;
}

void unlock_cache(int fd) {
  if (fd >= 0) close(fd);
}

struct CacheLockGuard {
  int fd = -1;
  ~CacheLockGuard() { unlock_cache(fd); }
  CacheLockGuard() = default;
  CacheLockGuard(const CacheLockGuard&) = delete;
  CacheLockGuard& operator=(const CacheLockGuard&) = delete;
};

void evict_cache_dir(const char* cache_root, const std::string& p) {
  static std::atomic<uint32_t> seq{0};
  std::string trash = std::string(cache_root) + "/.evict-" +
                      std::to_string(static_cast<int>(getpid())) + "-" +
                      std::to_string(seq.fetch_add(1, std::memory_order_relaxed));
  if (rename(p.c_str(), trash.c_str()) == 0) {
    remove_tree(trash.c_str());
  } else {
    remove_tree(p.c_str());
  }
}

bool read_cache_meta(const std::string& meta, std::string* name, uint64_t* size, uint64_t* free) {
  FILE* f = fopen(meta.c_str(), "re");
  if (!f) return false;
  unsigned long long s = 0, fr = 0;
  char line[512] = {};
  bool ok = fscanf(f, "%llu %llu\n", &s, &fr) == 2 && fgets(line, sizeof line, f) != nullptr;
  fclose(f);
  if (!ok) return false;
  line[strcspn(line, "\r\n")] = 0;
  if (!line[0]) return false;
  *size = s;
  *free = fr;
  *name = line;
  return true;
}

bool save_cache_meta(const char* cache_root, const std::string& key, const std::string& name,
                     uint64_t size, uint64_t free) {
  std::string meta = std::string(cache_root) + "/" + key + ".meta";
  std::string tmp = meta + ".new";
  FILE* f = fopen(tmp.c_str(), "we");
  if (!f) return false;
  bool ok = fprintf(f, "%llu %llu\n%s\n", static_cast<unsigned long long>(size),
                    static_cast<unsigned long long>(free), name.c_str()) > 0;
  if (fclose(f) != 0) ok = false;
  if (ok && rename(tmp.c_str(), meta.c_str()) == 0) return true;
  unlink(tmp.c_str());
  return false;
}

void prune_cache(const char* root, const std::string& keep_key) {
  struct Entry {
    std::string key;
    time_t mtime;
  };
  std::vector<Entry> entries;
  DIR* d = opendir(root);
  if (!d) return;
  while (dirent* e = readdir(d)) {
    std::string n = e->d_name;
    if (n.empty() || n[0] == '.' || ends_with(n, ".meta") || ends_with(n, ".new")) continue;
    if (n == keep_key) continue;
    std::string backing_guest = std::string(kCacheDirGuest) + "/" + n;
    if (trap::volume_backing_refs(backing_guest.c_str()) > 0) continue;
    std::string p = std::string(root) + "/" + n;
    struct stat st;
    if (lstat(p.c_str(), &st) != 0 || !S_ISDIR(st.st_mode)) continue;
    std::string meta = p + ".meta";
    struct stat mst;
    time_t mt = (lstat(meta.c_str(), &mst) == 0) ? mst.st_mtime : st.st_mtime;
    entries.push_back({n, mt});
  }
  closedir(d);
  if (entries.size() + 1 <= kMaxCacheEntries) return;
  std::sort(entries.begin(), entries.end(), [](const Entry& a, const Entry& b) {
    return a.mtime > b.mtime;
  });
  for (size_t i = kMaxCacheEntries - 1; i < entries.size(); ++i) {
    std::string backing_guest = std::string(kCacheDirGuest) + "/" + entries[i].key;
    if (trap::volume_backing_refs(backing_guest.c_str()) > 0) continue;
    std::string p = std::string(root) + "/" + entries[i].key;
    // Invalidate metadata first and rename atomically to a hidden .evict-* path so an
    // interrupted deletion can never leave a partial directory eligible for cache hits.
    unlink((p + ".meta").c_str());
    evict_cache_dir(root, p);
  }
}

bool has_valid_cache_meta(const std::string& meta) {
  std::string name;
  uint64_t size = 0, free = 0;
  return read_cache_meta(meta, &name, &size, &free);
}

// Reclaims a single unreferenced cached runtime under `root` to free disk space on ENOSPC.
// Prefers incomplete entries (missing or invalid .meta, including `keep_key`) ahead of valid
// LRU entries, and never removes a backing that still has active mounts.
bool reclaim_one_lru_cache_entry(const char* root, const std::string& keep_key) {
  std::string chosen_key;
  bool chosen_incomplete = false;
  time_t chosen_mtime = 0;
  bool found = false;
  DIR* d = opendir(root);
  if (!d) return false;
  while (dirent* e = readdir(d)) {
    std::string n = e->d_name;
    if (n.empty() || n[0] == '.' || ends_with(n, ".meta") || ends_with(n, ".new")) continue;
    std::string p = std::string(root) + "/" + n;
    struct stat st;
    if (lstat(p.c_str(), &st) != 0 || !S_ISDIR(st.st_mode)) continue;
    std::string meta = p + ".meta";
    const bool incomplete = !has_valid_cache_meta(meta);
    if (n == keep_key && !incomplete) continue;
    std::string backing_guest = std::string(kCacheDirGuest) + "/" + n;
    if (trap::volume_backing_refs(backing_guest.c_str()) > 0) continue;
    struct stat mst;
    time_t mt = (!incomplete && lstat(meta.c_str(), &mst) == 0) ? mst.st_mtime : st.st_mtime;
    if (!found || (incomplete && !chosen_incomplete) ||
        (incomplete == chosen_incomplete && mt < chosen_mtime)) {
      found = true;
      chosen_incomplete = incomplete;
      chosen_mtime = mt;
      chosen_key = n;
    }
  }
  closedir(d);
  if (!found) return false;
  std::string backing_guest = std::string(kCacheDirGuest) + "/" + chosen_key;
  if (trap::volume_backing_refs(backing_guest.c_str()) > 0) return false;
  std::string p = std::string(root) + "/" + chosen_key;
  unlink((p + ".meta").c_str());
  evict_cache_dir(root, p);
  logf("ikernel: disk image cache reclaimed unused%s entry %s on ENOSPC",
       chosen_incomplete ? " incomplete" : "", chosen_key.c_str());
  return true;
}

// Ensures the unpacked backing directory exists and returns with the cache lock held in
// *lock_out so concurrent prune_cache cannot evict it before the caller calls add_volume.
// Keeps the hashed source descriptor open and passes that exact fd to fwprep (/proc/self/fd/3),
// then re-verifies the pinned descriptor before publication so neither temporary pathname swaps
// nor in-place edits can publish an extraction under another image's digest. On ENOSPC, reclaims
// unreferenced cached runtimes in LRU order and retries extraction. Returns kCacheBypass if the
// source is not safely cacheable (e.g. non-regular or continuously mutating).
// Lock order across attach/detach is strictly:
//   cache -> list -> VolumePlaces -> g_disk_images->lock -> g_volumes->lock.
int ensure_cached_volume(const char* img_host, const char* img_guest, std::string* backing_guest,
                         std::string* name, uint64_t* size, uint64_t* free, struct stat* st_out,
                         std::string* error, int* lock_out) {
  *lock_out = -1;
  char root[path::kMax];
  if (!cache_root_path(root, sizeof root, true)) {
    *error = "cannot create CoreSimulator cache directory";
    return d::EIO_;
  }
  int lock = lock_cache(root);
  if (lock < 0) {
    *error = "cannot lock CoreSimulator cache directory";
    return d::EIO_;
  }
  std::string unpack_staging = std::string(root) + "/.staging-" + std::to_string(static_cast<int>(getpid()));
  for (int attempt = 0; attempt < 3; ++attempt) {
    int src_fd = open(img_host, O_RDONLY | O_CLOEXEC);
    if (src_fd < 0) {
      int oe = errno;
      unlock_cache(lock);
      *error = std::string(img_guest) + ": " + strerror(oe);
      return d::err(oe);
    }
    struct ScopedFd {
      int fd;
      ~ScopedFd() { if (fd >= 0) close(fd); }
    } pinned_src{src_fd};

    struct stat st_before {};
    std::string key;
    if (!cache_key_for_fd(src_fd, &st_before, &key)) {
      unlock_cache(lock);
      return kCacheBypass;
    }

    std::string dst = std::string(root) + "/" + key;
    std::string meta = dst + ".meta";
    std::string backing_for_key = std::string(kCacheDirGuest) + "/" + key;
    struct stat st;
    if (lstat(dst.c_str(), &st) == 0 && S_ISDIR(st.st_mode) && read_cache_meta(meta, name, size, free)) {
      utimensat(AT_FDCWD, meta.c_str(), nullptr, 0);
      *backing_guest = backing_for_key;
      if (st_out) *st_out = st_before;
      *lock_out = lock;
      logf("ikernel: disk image cache hit %s -> %s (shared backing)", key.c_str(), name->c_str());
      return 0;
    }
    // Cache miss: reclaim any unreferenced incomplete destination directory (missing or invalid
    // .meta) before extracting so it does not consume space needed for extraction.
    if (lstat(dst.c_str(), &st) == 0 &&
        trap::volume_backing_refs(backing_for_key.c_str()) == 0) {
      unlink(meta.c_str());
      evict_cache_dir(root, dst);
      logf("ikernel: disk image cache reclaimed incomplete unused entry %s", key.c_str());
    }

    int e = 0;
    constexpr int kMaxEnospcReclaims = 8;
    for (int reclaim = 0; reclaim <= kMaxEnospcReclaims; ++reclaim) {
      remove_tree(unpack_staging.c_str());
      if (lseek(src_fd, 0, SEEK_SET) != 0) {
        e = d::err(errno);
        *error = std::string("cannot seek disk image: ") + strerror(errno);
        break;
      }
      logf("ikernel: disk image %s: unpacking into shared cache %s", img_guest, key.c_str());
      e = unpack(img_host, unpack_staging.c_str(), name, size, free, error, src_fd);
      if (e != d::ENOSPC_) break;
      remove_tree(unpack_staging.c_str());
      if (reclaim == kMaxEnospcReclaims || !reclaim_one_lru_cache_entry(root, key)) break;
    }
    if (e) {
      remove_tree(unpack_staging.c_str());
      unlock_cache(lock);
      logf("ikernel: disk image %s: %s", img_guest, error->c_str());
      return e;
    }

    // Re-verify the exact pinned descriptor that fwprep read before publishing under `key`
    // (detects any concurrent in-place write or xattr mutation during extraction).
    struct stat st_after {};
    std::string key_after;
    const bool stable = cache_key_for_fd(src_fd, &st_after, &key_after) &&
                        st_after.st_dev == st_before.st_dev && st_after.st_ino == st_before.st_ino &&
                        key_after == key;
    if (!stable) {
      remove_tree(unpack_staging.c_str());
      logf("ikernel: disk image %s mutated during cached unpack (attempt %d): discarding staging",
           img_guest, attempt + 1);
      continue;
    }
    // If fwprep fell back to the basename of "/proc/self/fd/3", restore the image's stem name.
    if (*name == "3" && img_guest && img_guest[0]) {
      const char* base = strrchr(img_guest, '/');
      std::string stem = base ? base + 1 : img_guest;
      size_t dot = stem.rfind('.');
      if (dot != std::string::npos && dot > 0) stem.resize(dot);
      if (!stem.empty()) *name = stem;
    }

    if (trap::volume_backing_refs((std::string(kCacheDirGuest) + "/" + key).c_str()) > 0) {
      // Another process just mounted this backing key; keep the live backing intact.
      remove_tree(unpack_staging.c_str());
      *backing_guest = std::string(kCacheDirGuest) + "/" + key;
      if (st_out) *st_out = st_after;
      *lock_out = lock;
      return 0;
    }
    // Invalidate any stale metadata before replacing the directory, move the old directory away
    // atomically, publish the new directory, and write metadata last so partial content is never
    // paired with a valid .meta file.
    unlink(meta.c_str());
    if (lstat(dst.c_str(), &st) == 0) evict_cache_dir(root, dst);
    if (rename(unpack_staging.c_str(), dst.c_str()) != 0) {
      int re = errno;
      remove_tree(unpack_staging.c_str());
      unlock_cache(lock);
      *error = std::string("cannot publish cached disk image: ") + strerror(re);
      return d::err(re);
    }
    if (!save_cache_meta(root, key, *name, *size, *free)) {
      evict_cache_dir(root, dst);
      unlock_cache(lock);
      *error = "cannot write cached disk image metadata";
      return d::EIO_;
    }
    prune_cache(root, key);
    *backing_guest = std::string(kCacheDirGuest) + "/" + key;
    if (st_out) *st_out = st_after;
    *lock_out = lock;
    return 0;
  }
  unlock_cache(lock);
  return kCacheBypass;
}

bool csv_has_option(const char* opts, const char* want) {
  if (!opts || !want) return false;
  size_t wlen = strlen(want);
  const char* p = opts;
  while (*p) {
    const char* comma = strchr(p, ',');
    size_t len = comma ? static_cast<size_t>(comma - p) : strlen(p);
    if (len == wlen && strncmp(p, want, wlen) == 0) return true;
    if (!comma) break;
    p = comma + 1;
  }
  return false;
}

}  // namespace

const char* g_fwprep = nullptr;

[[gnu::noinline]] int attach(const char* image, const char* mount_point, bool browse, char* on, size_t on_cap, char* error,
           size_t error_cap, const char* from_override, std::string* vol_name_out,
           int disk_slot, uint32_t disk_gen) {
  const bool track_device = (disk_slot >= 0 && disk_gen != 0);
  char img_host[path::kMax], img_guest[path::kMax];
  error[0] = 0;
  if (track_device && !iokit::disk_image_alive(disk_slot, disk_gen)) {
    snprintf(error, error_cap, "%s: device ejected", image);
    return d::ENXIO_;
  }
  if (int e = path::resolve(image, true, img_host, img_guest)) {
    snprintf(error, error_cap, "%s: %s", image, strerror(e == d::ENOENT_ ? ENOENT : EINVAL));
    return e;
  }
  struct stat st;
  if (stat(img_host, &st) != 0) {
    int e = errno;
    snprintf(error, error_cap, "%s: %s", image, strerror(e));
    return d::err(e);
  }
  if (!S_ISREG(st.st_mode) && !(S_ISDIR(st.st_mode) && ends_with(img_guest, ".sparsebundle"))) {
    snprintf(error, error_cap, "%s: not a disk image", image);
    return d::EINVAL_;
  }
  bool cacheable = false;
  if (mount_point) {
    // Only in /Volumes or /Library/Developer/CoreSimulator/: refused before unpacking.
    char mp_host[path::kMax], mp_guest[path::kMax];
    if (path::resolve(mount_point, false, mp_host, mp_guest) != 0 || !allowed_mount_point(mp_guest)) {
      snprintf(error, error_cap, "%s: disk images attach in /Volumes only", mount_point);
      return d::EINVAL_;
    }
    cacheable = core_simulator_mount_point(mp_guest);
    char existing[path::kMax] = {};
    if (trap::volume_of_image(st.st_dev, st.st_ino, existing, sizeof existing) &&
        strcmp(existing, mp_guest) == 0) {
      snprintf(on, on_cap, "%s", existing);
      return 0;
    }
  } else if (trap::volume_of_image(st.st_dev, st.st_ino, on, on_cap)) {
    return 0;
  }

  if (cacheable && S_ISREG(st.st_mode)) {
    std::string backing_guest, name, msg;
    uint64_t size = 0, free = 0;
    struct stat verified_st = st;
    CacheLockGuard cache_lock;
    int e = ensure_cached_volume(img_host, img_guest, &backing_guest, &name, &size, &free,
                                 &verified_st, &msg, &cache_lock.fd);
    if (e == kCacheBypass) {
      cacheable = false;
    } else if (e) {
      snprintf(error, error_cap, "%s", msg.c_str());
      return e;
    }
    if (cacheable) {
      if (track_device && !iokit::disk_image_alive(disk_slot, disk_gen)) {
        snprintf(error, error_cap, "%s: device ejected", img_guest);
        return d::ENXIO_;
      }
      for (char& c : name)
        if (c == '/') c = ':';
      if (vol_name_out) *vol_name_out = name;
      char raw_token[2 * kTokenBytes + 1];
      if (!make_token(raw_token, sizeof raw_token)) {
        snprintf(error, error_cap, "the volume cannot be marked for its removal at the next boot");
        return d::EIO_;
      }
      // Prefix "c:" distinguishes a cached-mount placeholder directory from an unpacked volume
      // so boot() removes it only with rmdir() and can never delete a guest file.
      char token[2 * kTokenBytes + 4];
      snprintf(token, sizeof token, "c:%s", raw_token);
      std::string from(kSourceMax, '\0');
      if (from_override && from_override[0]) snprintf(from.data(), from.size(), "%s", from_override);
      else mount_source(name.c_str(), from.data(), from.size());
      int list = lock_list();
      if (list < 0) {
        snprintf(error, error_cap, "the list of attached volumes cannot be locked");
        return d::EIO_;
      }
      char unused_host[path::kMax], canonical[path::kMax];
      if (path::resolve(mount_point, false, unused_host, canonical) != 0 || !allowed_mount_point(canonical)) {
        unlock_list(list);
        snprintf(error, error_cap, "%s: disk images attach in /Volumes only", mount_point);
        return d::EINVAL_;
      }
      if (strlen(canonical) >= kMountPointMax) {
        unlock_list(list);
        snprintf(error, error_cap, "the volume's name is too long");
        return d::ENAMETOOLONG_;
      }
      if (trap::is_volume(canonical)) {
        unlock_list(list);
        snprintf(error, error_cap, "%s: mount point not available", canonical);
        return d::EBUSY_;
      }
      // Build host path directly from root + canonical (never redirected via g_volume_to_host).
      size_t rl = path::root_len();
      while (rl > 1 && path::root()[rl - 1] == '/') --rl;
      std::string target_host = std::string(path::root(), rl) + canonical;
      // Validate emptiness, create/mark/list placeholder, and reserve/publish the mount all under
      // VolumePlaces so a concurrent guest create under CoreSimulator cannot slip a file into
      // target_host before it becomes read-only.
      int32_t fsid = -1;
      int place_err = 0;
      {
        trap::VolumePlaces places;
        int pk = place_kind(target_host.c_str());
        if (pk < 0) {
          place_err = d::EBUSY_;
        } else {
          bool created = false;
          if (pk == 0) {
            if (mkdir(target_host.c_str(), 0755) != 0) {
              place_err = d::err(errno);
              snprintf(error, error_cap, "%s: %s", canonical, strerror(errno));
            } else {
              created = true;
            }
          }
          if (!place_err) {
            if (lsetxattr(target_host.c_str(), kMarkAttr, token, strlen(token), 0) != 0 ||
                !update_list(list, token, target_host.c_str(), false)) {
              lremovexattr(target_host.c_str(), kMarkAttr);
              if (created) rmdir(target_host.c_str());
              place_err = d::EIO_;
              snprintf(error, error_cap, "the volume cannot be listed for its removal at the next boot");
            } else {
              fsid = trap::add_volume(canonical, from.c_str(), name.c_str(),
                                      kVolumeFlags | (browse ? 0 : kDontBrowse), img_guest,
                                      verified_st.st_dev, verified_st.st_ino, size, free, true,
                                      token, backing_guest.c_str());
              if (fsid < 0) {
                lremovexattr(target_host.c_str(), kMarkAttr);
                if (created) rmdir(target_host.c_str());
                update_list(list, nullptr, target_host.c_str(), true);
                place_err = d::EBUSY_;
                snprintf(error, error_cap, "%s",
                         fsid == -2 ? "mount point not available" : "too many disk images attached");
              } else {
                bool committed = false;
                if (track_device) {
                  auto commit_cached = [](void* p) -> bool {
                    return trap::publish_volume(*static_cast<int32_t*>(p));
                  };
                  committed = iokit::commit_disk_image_mount(disk_slot, disk_gen, name.c_str(),
                                                             commit_cached, &fsid);
                } else {
                  committed = trap::publish_volume(fsid);
                }
                if (!committed) {
                  // Device departed/reused before publication (or publication failed): cancel
                  // the pending slot without ever publishing or posting VQ_MOUNT/VQ_UNMOUNT.
                  lremovexattr(target_host.c_str(), kMarkAttr);
                  if (created) rmdir(target_host.c_str());
                  trap::cancel_volume(fsid);
                  update_list(list, nullptr, target_host.c_str(), true);
                  place_err = track_device ? d::ENXIO_ : d::EIO_;
                  snprintf(error, error_cap, "%s: %s", canonical,
                           track_device ? "device ejected" : "volume publication failed");
                }
              }
            }
          }
        }
      }
      unlock_list(list);
      if (place_err) {
        if (!error[0]) snprintf(error, error_cap, "%s: mount point not available", canonical);
        return place_err;
      }
      logf("ikernel: disk image %s attached at %s (shared backing %s)", img_guest, canonical,
           backing_guest.c_str());
      snprintf(on, on_cap, "%s", canonical);
      return 0;
    }
  }

  char volumes[path::kMax];
  if (path::resolve("/Volumes", true, volumes) != 0) {
    snprintf(error, error_cap, "no /Volumes");
    return d::ENOENT_;
  }
  if (mkdir(volumes, 0755) == 0) {
    chmod(volumes, 0755);
    d::set_guest_mode(volumes, -1, 0755);
  }
  char staging[path::kMax];
  snprintf(staging, sizeof staging, "%s/%s%d", volumes, kAttachPrefix, static_cast<int>(getpid()));
  HiddenFolder hidden(staging);
  remove_tree(staging);
  std::string name, msg;
  uint64_t size = 0, free = 0;
  logf("ikernel: disk image %s: unpacking", img_guest);
  int e = unpack(img_host, staging, &name, &size, &free, &msg);
  if (e) {
    remove_tree(staging);
    logf("ikernel: disk image %s: %s", img_guest, msg.c_str());
    snprintf(error, error_cap, "%s", msg.c_str());
    return e;
  }
  if (track_device && !iokit::disk_image_alive(disk_slot, disk_gen)) {
    remove_tree(staging);
    snprintf(error, error_cap, "%s: device ejected", img_guest);
    return d::ENXIO_;
  }
  for (char& c : name)
    if (c == '/') c = ':';
  if (vol_name_out) *vol_name_out = name;
  // The volume's folder marked as this attachment's (kMarkAttr), for a boot to know it.
  char token[2 * kTokenBytes + 1];
  if (!make_token(token, sizeof token) || lsetxattr(staging, kMarkAttr, token, strlen(token), 0) != 0) {
    remove_tree(staging);
    snprintf(error, error_cap, "the volume cannot be marked for its removal at the next boot");
    return d::EIO_;
  }

  // f_mntfromname: explicit device node for mount_apfs, or the name %-escaped (mount_source).
  std::string from(kSourceMax, '\0');
  if (from_override && from_override[0]) {
    snprintf(from.data(), from.size(), "%s", from_override);
  } else {
    mount_source(name.c_str(), from.data(), from.size());
  }

  // Where: the mount point asked for (made, or an empty folder), or /Volumes/NAME, NAME 1, ...
  // All under the list's lock (lock_list). A place is listed (a boot removes it if this is cut
  // short), then taken in the mount table, which makes it read-only (no guest writes into an
  // empty mount point from then on) but not yet seen as mounted (pending: no getfsstat, hdiutil
  // info or attach of the same image finds it), and only then does the volume's folder move there:
  // rename(2) replaces an empty folder, and refuses one that is not, or anything else. Nothing
  // can fail after the move, so a mount point given is never lost: a failure before it leaves
  // the folder as it was.
  int list = lock_list();
  if (list < 0) {
    remove_tree(staging);
    snprintf(error, error_cap, "the list of attached volumes cannot be locked");
    return d::EIO_;
  }
  char target_guest[path::kMax], target_host[path::kMax];
  bool placed = false;
  const char* failure = nullptr;  // why no place was tried further
  int failure_code = 0;
  for (int i = 0; i < 100 && !placed && !failure; ++i) {
    if (mount_point) {
      if (i) break;
      snprintf(target_guest, sizeof target_guest, "%s", mount_point);
    } else if (i == 0) {
      snprintf(target_guest, sizeof target_guest, "/Volumes/%s", name.c_str());
    } else {
      snprintf(target_guest, sizeof target_guest, "/Volumes/%s %d", name.c_str(), i);
    }
    char canonical[path::kMax];
    if (path::resolve(target_guest, false, target_host, canonical) != 0) continue;
    // Only in /Volumes or /Library/Developer/CoreSimulator/: what is mounted elsewhere would
    // be left behind by a reboot's cleanup.
    if (!allowed_mount_point(canonical)) break;
    if (trap::is_volume(canonical)) continue;
    if (strlen(canonical) >= kMountPointMax) {
      failure = "the volume's name is too long";
      failure_code = d::ENAMETOOLONG_;
      break;
    }
    if (place_kind(target_host) < 0) continue;  // something else is there (an eject leaving, a folder)
    // Not attached unless a boot would remove it.
    if (!update_list(list, token, target_host, false)) {
      failure = "the volume cannot be listed for its removal at the next boot";
      failure_code = d::EIO_;
      break;
    }
    // Typed apfs, as every other volume here, whatever the image's file system: with "hfs",
    // LaunchServices refuses its apps ("executable is missing", lsregister -10813: Finder
    // shows them crossed out), and Finder takes no volume whose getattrlist says HFS+.
    // Reserved (pending): read-only from here, but not seen as mounted until it is there.
    // The reservation is this attach's own (its fsid): publishing or cancelling it touches no
    // other slot.
    // Reserved with no guest call between its read-only check and its making something here
    // (trap::VolumePlaces): one made before keeps the mount point from taking the volume (the
    // rename below fails, not empty), one after is refused.
    int32_t fsid;
    {
      trap::VolumePlaces places;
      fsid = trap::add_volume(canonical, from.c_str(), name.c_str(), kVolumeFlags | (browse ? 0 : kDontBrowse),
                              img_guest, st.st_dev, st.st_ino, size, free, true, token);
    }
    if (fsid == -2) {  // taken meanwhile: another place
      update_list(list, nullptr, target_host, true);
      continue;
    }
    if (fsid < 0) {
      update_list(list, nullptr, target_host, true);
      failure = "too many disk images attached";
      failure_code = d::EBUSY_;
      break;
    }
    bool committed = false;
    bool ejected = false;
    if (track_device) {
      struct PlainCommit {
        const char* staging;
        const char* target_host;
        int32_t fsid;
        bool callback_ran = false;
        bool renamed = false;
      } ctx{staging, target_host, fsid};
      auto commit_plain = [](void* p) -> bool {
        auto* c = static_cast<PlainCommit*>(p);
        c->callback_ran = true;
        if (rename(c->staging, c->target_host) != 0) return false;
        c->renamed = true;
        return trap::publish_volume(c->fsid);
      };
      committed = iokit::commit_disk_image_mount(disk_slot, disk_gen, name.c_str(), commit_plain,
                                                 &ctx);
      ejected = !committed && !ctx.callback_ran;
      if (!committed && ctx.renamed) (void)rename(target_host, staging);
    } else if (rename(staging, target_host) == 0) {
      committed = trap::publish_volume(fsid);
      if (!committed) (void)rename(target_host, staging);
    }
    if (committed) {
      snprintf(target_guest, sizeof target_guest, "%s", canonical);
      placed = true;
    } else {
      trap::cancel_volume(fsid);
      update_list(list, nullptr, target_host, true);
      if (ejected) {
        failure = "device ejected";
        failure_code = d::ENXIO_;
        break;
      }
    }
  }
  if (!placed) {
    unlock_list(list);
    remove_tree(staging);
    if (failure) {
      snprintf(error, error_cap, "%s", failure);
      return failure_code;
    }
    snprintf(error, error_cap, "%s: mount point not available (disk images attach in /Volumes)",
             mount_point ? mount_point : name.c_str());
    return d::EBUSY_;
  }
  unlock_list(list);
  logf("ikernel: disk image %s attached at %s", img_guest, target_guest);
  snprintf(on, on_cap, "%s", target_guest);
  return 0;
}

[[gnu::noinline]] int detach(const char* on, bool force) {
  // Acquire the list lock before selecting cached vs ordinary detach or reading the backing
  // identity so a concurrent detach + remount at `on` cannot cause us to check the wrong
  // backing and remove a busy replacement mount.
  int list = lock_list();
  if (list < 0) return d::EIO_;
  if (!trap::is_volume(on)) {
    unlock_list(list);
    return d::EINVAL_;
  }
  char backing_guest[kMountPointMax] = {};
  if (trap::volume_backing(on, backing_guest, sizeof backing_guest)) {
    size_t rl = path::root_len();
    while (rl > 1 && path::root()[rl - 1] == '/') --rl;
    std::string mp_host = std::string(path::root(), rl) + on;
    std::string backing_host = std::string(path::root(), rl) + backing_guest;
    int refs = trap::volume_backing_refs(backing_guest);
    // Keep the eject reservation alive through remove_volume so no concurrent guest open can
    // slip between the busy scan and removal of the last mount.
    trap::VolumeAccess eject((refs <= 1 && !force) ? backing_host.c_str() : nullptr,
                             trap::VolumeAccess::Kind::Eject);
    if (refs <= 1 && !force && (!eject || in_use(backing_host.c_str()))) {
      unlock_list(list);
      logf("ikernel: disk image volume %s busy: not detached", on);
      return d::EBUSY_;
    }
    trap::remove_volume(on);
    lremovexattr(mp_host.c_str(), kMarkAttr);
    rmdir(mp_host.c_str());
    update_list(list, nullptr, mp_host.c_str(), true);
    unlock_list(list);
    char cache_root[path::kMax];
    if (cache_root_path(cache_root, sizeof cache_root, false)) {
      int cl = lock_cache(cache_root);
      if (cl >= 0) {
        std::string meta = backing_host + ".meta";
        utimensat(AT_FDCWD, meta.c_str(), nullptr, 0);
        const char* slash = strrchr(backing_guest, '/');
        prune_cache(cache_root, slash ? slash + 1 : "");
        unlock_cache(cl);
      }
    }
    logf("ikernel: disk image volume %s detached (backing kept cached)", on);
    return 0;
  }

  char host[path::kMax];
  if (path::resolve(on, false, host) != 0) {
    unlock_list(list);
    return d::EINVAL_;
  }
  // All under the list's lock (lock_list): what is mounted at `on`, whether it is busy, its
  // leaving its mount point and the mount table, and the list changed to match. No attach
  // takes the mount point in the middle, and nothing opened while this waited for the lock
  // is missed. Then its files are deleted: in a hidden folder of /Volumes beside it (the
  // guest's root: a system's deletion takes it too), which the next boot removes if this is
  // cut short (the guest powered off).
  // Busy, as a mounted volume is: its files would go from under the programs using them.
  // The list lock serializes ejects but not guest opens. Close admission
  // before taking the process snapshot, and reopen on every failed eject.
  trap::VolumeAccess eject(force ? nullptr : host, trap::VolumeAccess::Kind::Eject);
  if (!force && (!eject || in_use(host))) {
    unlock_list(list);
    logf("ikernel: disk image volume %s busy: not detached", on);
    return d::EBUSY_;
  }
  // Its folder moves away first, while the mount table still makes it read-only: no guest
  // write or rename lands in it in the meantime to be deleted with it. Where it goes, a hidden
  // folder of /Volumes, is read-only as well (diskimage::in_hidden_folder), before the move
  // and after it, also if this is killed before it is deleted: a descriptor a program keeps
  // into the folder (a directory open in it) follows it there, and nothing written through it
  // would survive the deletion. A folder that cannot move stays mounted.
  static std::atomic<unsigned> detaches;
  char gone[path::kMax];
  snprintf(gone, sizeof gone, "%s", host);
  char* slash = strrchr(gone, '/');
  if (!slash) {
    unlock_list(list);
    return d::EINVAL_;
  }
  size_t room = sizeof gone - static_cast<size_t>(slash + 1 - gone);
  HiddenFolder hidden(gone);
  int e = 0;
  // A name of this process's taken by an eject an earlier process of this pid left (killed
  // before it deleted its folder): the next one.
  for (int tries = 0; tries < 64; ++tries) {
    int n = snprintf(slash + 1, room, "%s%d-%u", kDetachPrefix, static_cast<int>(getpid()),
                     detaches.fetch_add(1, std::memory_order_relaxed));
    if (n < 0 || static_cast<size_t>(n) >= room) {
      e = ENAMETOOLONG;
      break;
    }
    e = rename(host, gone) == 0 ? 0 : errno;
    if (e != EEXIST && e != ENOTEMPTY && e != ENOTDIR) break;
  }
  struct stat st;
  if (e == ENOENT && lstat(host, &st) != 0 && errno == ENOENT) {
    // Its folder is gone already: an eject killed after moving it, before the mount table
    // was told. What is left of it is read-only (in_hidden_folder) until a boot removes it.
    trap::remove_volume(on);
    update_list(list, nullptr, host, true);
    unlock_list(list);
    logf("ikernel: disk image volume %s detached (its folder was gone)", on);
    return 0;
  }
  if (e) {
    unlock_list(list);
    logf("ikernel: disk image volume %s: cannot move it away (%s): not detached", on, strerror(e));
    return d::EIO_;
  }
  trap::remove_volume(on);
  // A record left (the list could not be written) is harmless: a boot removes only a folder
  // that still carries the record's token (kMarkAttr), and this one is gone.
  update_list(list, nullptr, host, true);
  unlock_list(list);
  remove_tree(gone);
  logf("ikernel: disk image volume %s detached", on);
  return 0;
}

// The exec becomes /bin/sh printing out and err, exiting with code, after posting notice
// (notifyutil: root_exec) if there is one.
char** answer(const std::string& out, const std::string& err, int code, const char* notice) {
  // sh -c SCRIPT sh OUT ERR CODE NOTICE
  const char* script =
      "[ -n \"$4\" ] && /usr/bin/notifyutil -p \"$4\" >/dev/null 2>&1; "
      "printf '%s' \"$1\"; printf '%s' \"$2\" >&2; exit \"$3\"";
  return make_argv({"sh", "-c", script, "sh", out, err, std::to_string(code), notice ? notice : ""});
}

// hdiutil info: the images attached, as hdiutil lists them (text, or -plist).
std::string info(bool plist) {
  std::vector<trap::AttachedVolume> vols(kMaxListed);  // not on the signal stack: 1.3 KB each
  int n = trap::list_volumes(vols.data(), kMaxListed);
  std::string out;
  if (plist) {
    out = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
          "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" "
          "\"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n"
          "<plist version=\"1.0\">\n<dict>\n\t<key>framework</key>\n\t<string>idroid</string>\n"
          "\t<key>images</key>\n\t<array>\n";
  } else {
    out = "framework       : idroid (ikernel disk images: unpacked, read-only)\n";
  }
  for (int i = 0; i < n; ++i) {
    const trap::AttachedVolume& v = vols[i];
    int disk = v.disk;
    std::string d = "/dev/disk" + std::to_string(disk);
    if (plist) {
      out += "\t\t<dict>\n\t\t\t<key>image-path</key>\n\t\t\t<string>" + xml_escape(v.image) +
             "</string>\n\t\t\t<key>image-type</key>\n\t\t\t<string>read-only disk image</string>\n"
             "\t\t\t<key>writeable</key>\n\t\t\t<false/>\n\t\t\t<key>removable</key>\n\t\t\t<true/>\n"
             "\t\t\t<key>system-entities</key>\n\t\t\t<array>\n\t\t\t\t<dict>\n"
             "\t\t\t\t\t<key>content-hint</key>\n\t\t\t\t\t<string>Apple_HFS</string>\n"
             "\t\t\t\t\t<key>dev-entry</key>\n\t\t\t\t\t<string>" + d + "s1</string>\n"
             "\t\t\t\t\t<key>mount-point</key>\n\t\t\t\t\t<string>" + xml_escape(v.on) + "</string>\n"
             "\t\t\t\t</dict>\n\t\t\t</array>\n\t\t</dict>\n";
    } else {
      out += "================================================\n"
             "image-path      : " + std::string(v.image) + "\n"
             "image-type      : read-only disk image\n"
             "blockcount      : " + std::to_string(v.size / 512) + "\n"
             "blocksize       : 512\n"
             "writeable       : FALSE\n"
             "removable       : TRUE\n"
             "image-encrypted : false\n" +
             d + "          \tApple_partition_scheme         \t\n" +
             d + "s1        \tApple_HFS                      \t" + v.on + "\n";
    }
  }
  if (plist) out += "\t</array>\n</dict>\n</plist>\n";
  return out;
}

// diskarbitrationd's probes of the internal disk's APFS volumes, which no tool here can read
// (there is no /dev/rdisk): "apfs.util -p disk0s1s1 removable readonly" (the volume's name,
// FSUR_RECOGNIZED), "apfs.util -k disk0s1s1" (its UUID, FSUR_IO_SUCCESS) and "fsck_apfs -q
// /dev/rdisk0s1s1" (clean). The verb is the option; the target, the BSD name.
const char* apfs_probe(const char* exe, const char* const* argv) {
  const char* base = strrchr(exe, '/');
  base = base ? base + 1 : exe;
  bool util = strcmp(base, "apfs.util") == 0, fsck = strcmp(base, "fsck_apfs") == 0;
  if (!(util || fsck) || !argv[0] || !argv[1] || !argv[2]) return nullptr;
  if (util ? strcmp(argv[1], "-p") && strcmp(argv[1], "-k") : strcmp(argv[1], "-q") || argv[3]) return nullptr;
  const char* dev = argv[2];
  if (!strncmp(dev, "/dev/", 5)) dev += 5;
  if (!strncmp(dev, "rdisk", 5)) ++dev;
  return iokit::apfs_volume(dev, nullptr, nullptr) ? dev : nullptr;
}

[[gnu::noinline]] bool plan_exec(const char* exe, const char* const* argv, ExecRequest& request) {
  if (!d::g_macos_ssv) return false;
  if (const char* dev = apfs_probe(exe, argv)) {
    request = {};
    request.verb = argv[1];
    request.target = dev;
    return true;
  }
  if (strcmp(exe, "/sbin/mount_apfs") == 0) {
    bool browse = true;
    const char* dev = nullptr;
    const char* mp = nullptr;
    for (int i = 1; argv[i]; ++i) {
      const char* a = argv[i];
      if (a[0] == '-' && a[1]) {
        if (strcmp(a, "-o") == 0 && argv[i + 1]) {
          if (csv_has_option(argv[++i], "nobrowse")) browse = false;
        } else if ((strcmp(a, "-s") == 0 || strcmp(a, "-t") == 0 || strcmp(a, "-u") == 0 ||
                    strcmp(a, "-g") == 0 || strcmp(a, "-m") == 0) &&
                   argv[i + 1]) {
          ++i;
        }
      } else if (!dev) {
        dev = a;
      } else if (!mp) {
        mp = a;
      }
    }
    if (dev && mp) {
      const char* bsd = dev;
      if (!strncmp(bsd, "/dev/", 5)) bsd += 5;
      if (!strncmp(bsd, "rdisk", 5)) ++bsd;
      std::string img_guest;
      int slot = -1;
      if (iokit::disk_image_for_bsd(bsd, &img_guest, &slot)) {
        request = {};
        request.verb = "mount_apfs";
        request.target = dev;
        request.dev_path = dev;
        request.mount_point = mp;
        request.attaching = true;
        request.browse = browse;
        request.mount_apfs = true;
        request.disk_slot = slot;
        return true;
      }
    }
    return false;
  }
  if (strcmp(exe, "/usr/bin/hdiutil") != 0) return false;
  if (!argv[0] || !argv[1]) return false;
  std::string verb = argv[1];
  bool attaching = verb == "attach" || verb == "mount";
  bool detaching = verb == "detach" || verb == "eject" || verb == "unmount";
  if (verb == "info") {
    bool plist = false;
    for (int i = 2; argv[i]; ++i) plist |= strcmp(argv[i], "-plist") == 0;
    request.verb = argv[1];
    request.plist = plist;
    return true;
  }
  if (!attaching && !detaching) return false;

  bool plist = false, quiet = false, browse = true, force = false;
  const char* mount_point = nullptr;
  const char* mount_root = nullptr;
  const char* target = nullptr;
  for (int i = 2; argv[i]; ++i) {
    std::string a = argv[i];
    if (a.size() > 1 && a[0] == '-') {
      while (a.size() > 1 && a[0] == '-') a.erase(0, 1);
      if (a == "plist") plist = true;
      else if (a == "quiet") quiet = true;
      else if (a == "force") force = true;
      else if (a == "nobrowse") browse = false;
      else if (a == "mountpoint" && argv[i + 1]) mount_point = argv[++i];
      else if (a == "mountroot" && argv[i + 1]) mount_root = argv[++i];
      else if ((a == "shadow" || a == "drivekey" || a == "section" || a == "owners" || a == "imagekey" ||
                a == "recover" || a == "cacert" || a == "encryption" || a == "certificate" || a == "pubkey") &&
               argv[i + 1] && argv[i + 1][0] != '-')
        ++i;
    } else if (!target) {
      target = argv[i];
    }
  }
  if (!target) return false;

  request = {};
  request.verb = argv[1];
  request.target = target;
  request.mount_point = mount_point;
  request.mount_root = mount_root;
  request.attaching = attaching;
  request.plist = plist;
  request.quiet = quiet;
  request.browse = browse;
  request.force = force;
  return true;
}

[[gnu::noinline]] char** run_exec(const ExecRequest& request) {
  auto [verb, target, mount_point, mount_root, dev_path, attaching, plist, quiet, browse, force,
        mount_apfs, disk_slot] = request;
  if (mount_apfs) {
    const char* bsd = dev_path ? dev_path : target;
    if (!strncmp(bsd, "/dev/", 5)) bsd += 5;
    if (!strncmp(bsd, "rdisk", 5)) ++bsd;
    std::string img_guest;
    int slot = disk_slot;
    uint32_t gen = 0;
    if (!iokit::disk_image_for_bsd(bsd, &img_guest, &slot, &gen))
      return answer("", std::string("mount_apfs: volume ") + bsd + " not found\n", 1, nullptr);
    char on[path::kMax], msg[1024];
    std::string vol_name;
    int e = attach(img_guest.c_str(), mount_point, browse, on, sizeof on, msg, sizeof msg,
                   dev_path, &vol_name, slot, gen);
    if (e) {
      return answer("", std::string("mount_apfs: volume could not be mounted: ") + msg + "\n", 1,
                    nullptr);
    }
    return answer("", "", 0, "com.apple.system.kernel.mount");
  }
  if (strcmp(verb, "info") == 0) return answer(info(plist), "", 0, nullptr);
  if (verb[0] == '-') {  // apfs_probe
    std::string name, uuid;
    iokit::apfs_volume(target, &name, &uuid);
    if (strcmp(verb, "-p") == 0) return answer(name, "", 255, nullptr);  // FSUR_RECOGNIZED (-1)
    if (strcmp(verb, "-k") == 0) return answer(uuid, "", 253, nullptr);  // FSUR_IO_SUCCESS (-3)
    return answer("", "", 0, nullptr);
  }
  std::string out, err;
  int code = 0;
  const char* notice = nullptr;
  if (attaching) {
    char on[path::kMax], msg[1024];
    std::string mp;
    if (!mount_point && mount_root) {
      // NAME under the root: the volume's name is not known yet; the image's is near it.
      std::string base = target;
      size_t s = base.rfind('/');
      if (s != std::string::npos) base.erase(0, s + 1);
      size_t dot = base.rfind('.');
      if (dot != std::string::npos && dot > 0) base.erase(dot);
      mp = std::string(mount_root) + "/" + base;
      mount_point = mp.c_str();
    }
    int e = attach(target, mount_point, browse, on, sizeof on, msg, sizeof msg);
    if (e) {
      err = std::string("hdiutil: attach failed - ") + msg + "\n";
      code = 1;
    } else {
      notice = "com.apple.system.kernel.mount";
      int n = disk_number(on);
      if (plist) {
        out = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
              "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" "
              "\"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n"
              "<plist version=\"1.0\">\n<dict>\n\t<key>system-entities</key>\n\t<array>\n\t\t<dict>\n"
              "\t\t\t<key>content-hint</key>\n\t\t\t<string>Apple_HFS</string>\n"
              "\t\t\t<key>dev-entry</key>\n\t\t\t<string>/dev/disk" + std::to_string(n) + "s1</string>\n"
              "\t\t\t<key>mount-point</key>\n\t\t\t<string>" + xml_escape(on) + "</string>\n"
              "\t\t\t<key>potentially-mountable</key>\n\t\t\t<true/>\n"
              "\t\t\t<key>volume-kind</key>\n\t\t\t<string>hfs</string>\n"
              "\t\t</dict>\n\t</array>\n</dict>\n</plist>\n";
      } else if (!quiet) {
        char line[path::kMax + 128];
        snprintf(line, sizeof line, "/dev/disk%d          \tApple_partition_scheme         \t\n"
                 "/dev/disk%ds1        \tApple_HFS                      \t%s\n", n, n, on);
        out = line;
      }
    }
  } else {
    char host[path::kMax], canonical[path::kMax] = "";
    // By device (/dev/disk4, disk4s1: what attach printed) or by mount point.
    int dn = -1;
    if (sscanf(target, "/dev/disk%d", &dn) == 1 || sscanf(target, "disk%d", &dn) == 1) {
      if (dn >= 0) {
        std::vector<trap::AttachedVolume> vols(kMaxListed);
        int count = trap::list_volumes(vols.data(), kMaxListed);
        for (int i = 0; i < count; ++i)
          if (vols[i].disk == dn) snprintf(canonical, sizeof canonical, "%s", vols[i].on);
      }
    } else if (path::resolve(target, false, host, canonical) != 0) {
      canonical[0] = 0;
    }
    if (!canonical[0] || !trap::is_volume(canonical))
      return answer("", std::string("hdiutil: ") + verb + " failed - No such volume\n", 1, nullptr);
    int n = disk_number(canonical);
    if (int e = detach(canonical, force)) {
      err = std::string("hdiutil: ") + verb + " failed - " +
            (e == d::EBUSY_ ? "Resource busy" : canonical) + "\n";
      code = 1;
    } else {
      notice = "com.apple.system.kernel.unmount";
      if (!quiet) out = "\"disk" + std::to_string(n) + "\" ejected.\n";
    }
  }
  return answer(out, err, code, notice);
}

[[gnu::noinline]] void opening(const char* host_path, int linux_flags) {
  if (!d::g_macos_ssv || (linux_flags & O_ACCMODE) != O_RDONLY ||
      !ends_with(g_exe_path, "/CoreServices/DiskImageMounter.app/Contents/MacOS/DiskImageMounter"))
    return;
  // A sparse bundle is a folder: its open, or that of a file in it, is the bundle's.
  char bundle[path::kMax];
  if (const char* b = strstr(host_path, ".sparsebundle"); b && (b[13] == 0 || b[13] == '/')) {
    int blen = snprintf(bundle, sizeof bundle, "%.*s", static_cast<int>(b + 13 - host_path), host_path);
    if (blen < 0 || static_cast<size_t>(blen) >= sizeof bundle) return;
    host_path = bundle;
  }
  if (!image_name(host_path)) return;
  size_t rl = path::root_len();
  if (strncmp(host_path, path::root(), rl) != 0 || host_path[rl] != '/') return;
  struct stat st;
  if (stat(host_path, &st) != 0 || !(S_ISREG(st.st_mode) || S_ISDIR(st.st_mode))) return;
  const char* guest = host_path + rl;
  char on[path::kMax], msg[1024];
  if (!trap::begin_open_exec()) return;
  if (attach(guest, nullptr, true, on, sizeof on, msg, sizeof msg)) {
    trap::end_open_exec();
    return;  // DiskImageMounter reports the error.
  }
  // DiskImageMounter's work is done: it becomes what tells diskarbitrationd (and so Finder)
  // of the volume, and opens it, as Finder does an image's that asks to be opened.
  const char* argv[] = {"sh", "-c",
                        "/usr/bin/notifyutil -p com.apple.system.kernel.mount >/dev/null 2>&1; "
                        "sleep 1; exec /usr/bin/open \"$1\"",
                        "sh", on, nullptr};
  proc::exec_replace("/bin/sh", argv);
}

[[gnu::noinline]] bool root_exec(const char* exe, char* const* argv) {
  if (!d::g_macos_ssv || strcmp(exe, "/usr/bin/notifyutil") != 0 || !argv[0] || !argv[1] || !argv[2] || argv[3]) return false;
  return strcmp(argv[1], "-p") == 0 && (strcmp(argv[2], "com.apple.system.kernel.mount") == 0 ||
                                        strcmp(argv[2], "com.apple.system.kernel.unmount") == 0);
}

void boot() {
  size_t rl = path::root_len();
  std::string lf = list_path("");
  unlink(list_path(".new").c_str());  // a list change cut short: the list before it stands
  if (FILE* f = fopen(lf.c_str(), "re")) {
    char* line = nullptr;
    size_t cap = 0;
    while (getline(&line, &cap, f) > 0) {
      line[strcspn(line, "\n")] = 0;
      // "TOKEN PATH": only what is in the guest's /Volumes, and only the folder that still
      // carries the token (kMarkAttr), not one made at that place since.
      char* sp = strchr(line, ' ');
      if (!sp) continue;
      *sp = 0;
      const char* token = line;
      const char* p = sp + 1;
      if (strncmp(p, path::root(), rl) != 0 || !allowed_mount_point(p + rl) || strstr(p, "/../")) continue;
      char mark[2 * kTokenBytes + 5];
      ssize_t n = lgetxattr(p, kMarkAttr, mark, sizeof mark - 1);
      if (n > 0 && static_cast<size_t>(n) == strlen(token) && memcmp(mark, token, static_cast<size_t>(n)) == 0) {
        if (strncmp(token, "c:", 2) == 0) {
          // Cached-mount placeholder: strip the mark and rmdir only so any guest file is safe.
          lremovexattr(p, kMarkAttr);
          rmdir(p);
        } else {
          remove_tree(p);
        }
      } else if (n >= 0 || errno != ENOENT)
        logf("ikernel: %s: not the disk image volume attached there: left", p);
    }
    free(line);
    fclose(f);
    unlink(lf.c_str());
  }
  // An attach (the first one included: no list yet) or an eject that a reboot cut short.
  for (const char* dir_guest : {"/Volumes", "/Library/Developer/CoreSimulator/Volumes",
                                "/Library/Developer/CoreSimulator/Images/mnt"}) {
    char dhost[path::kMax];
    if (path::resolve(dir_guest, true, dhost) == 0) {
      if (DIR* dir = opendir(dhost)) {
        while (dirent* e = readdir(dir)) {
          if (strncmp(e->d_name, kAttachPrefix, strlen(kAttachPrefix)) != 0 &&
              strncmp(e->d_name, kDetachPrefix, strlen(kDetachPrefix)) != 0)
            continue;
          char p[path::kMax + 256];
          snprintf(p, sizeof p, "%s/%s", dhost, e->d_name);
          remove_tree(p);
        }
        closedir(dir);
      }
    }
  }
  // Clean up stale temporary artifacts (.staging-*, .evict-*, *.meta.new) and any incomplete
  // cache directories left without valid metadata inside the CoreSimulator cache.
  char cache_root[path::kMax];
  if (cache_root_path(cache_root, sizeof cache_root, false)) {
    if (DIR* dir = opendir(cache_root)) {
      while (dirent* e = readdir(dir)) {
        std::string nm = e->d_name;
        if (nm == "." || nm == ".." || nm == ".cache.lock") continue;
        char p[path::kMax + 256];
        snprintf(p, sizeof p, "%s/%s", cache_root, e->d_name);
        if (nm.rfind(".staging-", 0) == 0 || nm.rfind(".evict-", 0) == 0 ||
            ends_with(nm, ".meta.new")) {
          remove_tree(p);
          continue;
        }
        if (ends_with(nm, ".meta")) {
          std::string dirp = std::string(cache_root) + "/" + nm.substr(0, nm.size() - 5);
          struct stat dst_st;
          if (lstat(dirp.c_str(), &dst_st) != 0 || !S_ISDIR(dst_st.st_mode)) unlink(p);
          continue;
        }
        if (nm[0] == '.') continue;
        struct stat st;
        if (lstat(p, &st) == 0 && S_ISDIR(st.st_mode)) {
          std::string meta = std::string(p) + ".meta";
          if (!has_valid_cache_meta(meta)) {
            unlink(meta.c_str());
            remove_tree(p);
          }
        }
      }
      closedir(dir);
    }
  }
  iokit::boot_disk_images();
}

}  // namespace idroid::diskimage
