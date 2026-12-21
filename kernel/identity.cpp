// SPDX-License-Identifier: GPL-3.0-or-later

#include "identity.h"

#include <fcntl.h>
#include <unistd.h>

#include <cerrno>
#include <cstdio>
#include <initializer_list>
#include <cstdlib>
#include <cstring>
#include <string>

#include "path.h"

namespace idroid::identity {
namespace {

Identity g_id;
char g_root_machine[32] = "iPhone14,7";
char g_root_board[32] = "D27AP";
char g_root_target[32] = "D27";
bool g_loaded = false;
bool g_model_overridden = false;
unsigned g_scale = 3;

void set(char* dst, size_t cap, const char* v) { snprintf(dst, cap, "%s", v); }

void apply(const char* k, const char* v) {
  if (!*v) return;
  if (!strcmp(k, "machine")) {
    set(g_id.machine, sizeof g_id.machine, v);
    set(g_root_machine, sizeof g_root_machine, v);
    if (!strncmp(v, "iPad", 4)) g_scale = 2;
  } else if (!strcmp(k, "board")) {
    set(g_id.board, sizeof g_id.board, v);
    set(g_root_board, sizeof g_root_board, v);
  } else if (!strcmp(k, "target_type")) {
    set(g_id.target_type, sizeof g_id.target_type, v);
    set(g_root_target, sizeof g_root_target, v);
  }
  else if (!strcmp(k, "hostname")) set(g_id.hostname, sizeof g_id.hostname, v);
  else if (!strcmp(k, "os_build")) set(g_id.os_build, sizeof g_id.os_build, v);
  else if (!strcmp(k, "os_version")) set(g_id.os_version, sizeof g_id.os_version, v);
  else if (!strcmp(k, "kern_version")) set(g_id.kern_version, sizeof g_id.kern_version, v);
  else if (!strcmp(k, "panel_width")) g_id.panel_width = static_cast<uint32_t>(atoi(v));
  else if (!strcmp(k, "panel_height")) g_id.panel_height = static_cast<uint32_t>(atoi(v));
  else if (!strcmp(k, "panel_ppi")) g_id.panel_ppi = static_cast<uint32_t>(atoi(v));
}

}  // namespace

const Identity& get() {
  if (g_loaded) return g_id;
  g_loaded = true;
  char hp[path::kMax];
  if (path::resolve("/System/Library/Caches/idroid/identity", true, hp) != 0) return g_id;
  int fd = open(hp, O_RDONLY | O_CLOEXEC);
  if (fd < 0) return g_id;
  char buf[2048];
  ssize_t n = read(fd, buf, sizeof buf - 1);
  close(fd);
  if (n <= 0) return g_id;
  buf[n] = 0;
  for (char* line = buf; line && *line;) {
    char* nl = strchr(line, '\n');
    if (nl) *nl = 0;
    if (char* eq = strchr(line, '=')) {
      *eq = 0;
      apply(line, eq + 1);
    }
    line = nl ? nl + 1 : nullptr;
  }
  if (!g_id.panel_width || !g_id.panel_height || !g_id.panel_ppi) {
    Identity phone;
    g_id.panel_width = phone.panel_width, g_id.panel_height = phone.panel_height, g_id.panel_ppi = phone.panel_ppi;
  }
  return g_id;
}

unsigned display_scale() { return g_scale; }

// XNU CPU family interface constants from osfmk/mach/machine.h (CPUFAMILY_ARM_*).
// Values marked "approx" fall back to the nearest published family until Apple publishes one.
constexpr uint32_t kCpuFamilyA13 = 0x462504d2u;          // CPUFAMILY_ARM_LIGHTNING_THUNDER
constexpr uint32_t kCpuFamilyA14M1 = 0x1b588bb3u;        // CPUFAMILY_ARM_FIRESTORM_ICESTORM
constexpr uint32_t kCpuFamilyA15M2 = 0xda33d83du;        // CPUFAMILY_ARM_BLIZZARD_AVALANCHE
constexpr uint32_t kCpuFamilyA16 = 0x8765edeau;          // CPUFAMILY_ARM_EVEREST_SAWTOOTH
constexpr uint32_t kCpuFamilyM3 = 0xfa33415eu;           // CPUFAMILY_ARM_IBIZA
constexpr uint32_t kCpuFamilyA17Pro = 0x2876f5b5u;       // CPUFAMILY_ARM_COLL
constexpr uint32_t kCpuFamilyA18 = 0x204526d0u;          // CPUFAMILY_ARM_TUPAI
constexpr uint32_t kCpuFamilyA18Pro = 0x75d4acb9u;       // CPUFAMILY_ARM_TAHITI
constexpr uint32_t kCpuFamilyM4 = 0x6f5129acu;           // CPUFAMILY_ARM_DONAN
constexpr uint32_t kCpuFamilyA19 = 0x01d7a72bu;          // CPUFAMILY_ARM_TILOS
constexpr uint32_t kCpuFamilyA19Pro = 0xab345f09u;       // CPUFAMILY_ARM_THERA
constexpr uint32_t kCpuFamilyM5 = 0x1d5a87e8u;           // CPUFAMILY_ARM_HIDRA
constexpr uint32_t kCpuFamilyA20ProApprox = kCpuFamilyA19Pro;  // approx: no public XNU ID yet

bool configure_device_model(const char* model) {
  if (!model || !ios()) return false;
  const char* prefix = nullptr;
  const char* host = "iPhone";
  if (!strncmp(model, "iPhone", 6)) {
    prefix = "iPhone";
    host = "iPhone";
  } else if (!strncmp(model, "iPad", 4)) {
    prefix = "iPad";
    host = "iPad";
  } else if (!strncmp(model, "iPod", 4)) {
    prefix = "iPod";
    host = "iPod";
  } else {
    return false;
  }
  const char* rest = model + strlen(prefix);
  unsigned major = 0, minor = 0;
  if (sscanf(rest, "%2u,%2u", &major, &minor) != 2) return false;
  if (major < 1 || major > 99 || minor < 1 || minor > 99) return false;
  char canon[32];
  snprintf(canon, sizeof canon, "%s%u,%u", prefix, major, minor);
  if (strcmp(model, canon) != 0) return false;
  set(g_id.machine, sizeof g_id.machine, canon);
  set(g_id.hostname, sizeof g_id.hostname, host);
  set(g_id.board, sizeof g_id.board, g_root_board);
  set(g_id.target_type, sizeof g_id.target_type, g_root_target);
  if (!strcmp(prefix, "iPhone")) {
    if (major >= 19) g_id.cpu_family = kCpuFamilyA20ProApprox;
    else if (major == 18) g_id.cpu_family = kCpuFamilyA19Pro;
    else if (major == 17) g_id.cpu_family = kCpuFamilyA18Pro;
    else if (major == 16) g_id.cpu_family = kCpuFamilyA17Pro;
    else if (major == 15) g_id.cpu_family = kCpuFamilyA16;
    else if (major == 14) g_id.cpu_family = kCpuFamilyA15M2;
    else if (major == 13) g_id.cpu_family = kCpuFamilyA14M1;
    else if (major == 12) g_id.cpu_family = kCpuFamilyA13;
    else g_id.cpu_family = kCpuFamilyA15M2;  // approx fallback for older unlisted iPhones
  } else if (!strcmp(prefix, "iPad")) {
    if (major >= 19) g_id.cpu_family = kCpuFamilyA20ProApprox;
    else if (major >= 17) g_id.cpu_family = kCpuFamilyM5;
    else if (!strcmp(canon, "iPad16,1") || !strcmp(canon, "iPad16,2"))
      g_id.cpu_family = kCpuFamilyA17Pro;
    else if (major == 16) g_id.cpu_family = kCpuFamilyM4;
    else if (!strcmp(canon, "iPad15,7") || !strcmp(canon, "iPad15,8"))
      g_id.cpu_family = kCpuFamilyA16;
    else if (major == 15) g_id.cpu_family = kCpuFamilyM3;
    else if (major == 14) g_id.cpu_family = kCpuFamilyA15M2;
    else if (major == 13) g_id.cpu_family = kCpuFamilyA14M1;
    else if (major == 12) g_id.cpu_family = kCpuFamilyA13;
    else g_id.cpu_family = kCpuFamilyA15M2;  // approx fallback for older unlisted iPads
  } else {
    g_id.cpu_family = kCpuFamilyA15M2;  // approx fallback for iPod identifiers
  }

  struct ModelSpec {
    const char* machine;
    const char* board;
    const char* target;
    const char* pname;
    const char* model_num;
    const char* reg_model;
    uint32_t cpu_family;
  };
  // Recent 64-bit iPhone and iPad models (A13-A20 Pro / M1-M5). Sources:
  //   - Model identifiers and marketing names: pluwen/apple-device-model-list (GPL-3.0)
  //     and Apple Support device identification pages.
  //   - Board IDs (*AP), target types, order numbers, and regulatory Axxxx numbers:
  //     public hardware catalogs (The Apple Wiki, AppleDB, EveryMac) and Apple Support
  //     regulatory listings. Empty strings keep the installed root's device-tree value
  //     rather than guessing unverified identifiers.
  //   - CPU family IDs: XNU osfmk/mach/machine.h (CPUFAMILY_ARM_*); A20 Pro entries use
  //     kCpuFamilyA20ProApprox (CPUFAMILY_ARM_THERA) until a public XNU constant exists.
  static const ModelSpec kModels[] = {
      {"iPhone12,1", "N104AP", "N104", "iPhone 11", "", "", kCpuFamilyA13},
      {"iPhone12,3", "D421AP", "D421", "iPhone 11 Pro", "", "", kCpuFamilyA13},
      {"iPhone12,5", "D431AP", "D431", "iPhone 11 Pro Max", "", "", kCpuFamilyA13},
      {"iPhone12,8", "D79AP", "D79", "iPhone SE (2nd generation)", "", "", kCpuFamilyA13},
      {"iPhone13,1", "D52gAP", "D52g", "iPhone 12 mini", "", "", kCpuFamilyA14M1},
      {"iPhone13,2", "D53gAP", "D53g", "iPhone 12", "", "", kCpuFamilyA14M1},
      {"iPhone13,3", "D53pAP", "D53p", "iPhone 12 Pro", "", "", kCpuFamilyA14M1},
      {"iPhone13,4", "D54pAP", "D54p", "iPhone 12 Pro Max", "", "", kCpuFamilyA14M1},
      {"iPhone14,4", "D16AP", "D16", "iPhone 13 mini", "", "", kCpuFamilyA15M2},
      {"iPhone14,5", "D17AP", "D17", "iPhone 13", "", "", kCpuFamilyA15M2},
      {"iPhone14,2", "D63AP", "D63", "iPhone 13 Pro", "", "", kCpuFamilyA15M2},
      {"iPhone14,3", "D64AP", "D64", "iPhone 13 Pro Max", "", "", kCpuFamilyA15M2},
      {"iPhone14,6", "D49AP", "D49", "iPhone SE (3rd generation)", "", "", kCpuFamilyA15M2},
      {"iPhone14,7", "D27AP", "D27", "iPhone 14", "MPUF3", "A2649", kCpuFamilyA15M2},
      {"iPhone14,8", "D28AP", "D28", "iPhone 14 Plus", "MQ4X3", "A2632", kCpuFamilyA15M2},
      {"iPhone15,2", "D73AP", "D73", "iPhone 14 Pro", "MQ0G3", "A2650", kCpuFamilyA16},
      {"iPhone15,3", "D74AP", "D74", "iPhone 14 Pro Max", "MQ8T3", "A2651", kCpuFamilyA16},
      {"iPhone15,4", "D37AP", "D37", "iPhone 15", "MTP03", "A2846", kCpuFamilyA16},
      {"iPhone15,5", "D38AP", "D38", "iPhone 15 Plus", "MU1V3", "A2847", kCpuFamilyA16},
      {"iPhone16,1", "D83AP", "D83", "iPhone 15 Pro", "MTQU3", "A2848", kCpuFamilyA17Pro},
      {"iPhone16,2", "D84AP", "D84", "iPhone 15 Pro Max", "MU683", "A2849", kCpuFamilyA17Pro},
      {"iPhone17,3", "D47AP", "D47", "iPhone 16", "MYAP3", "A3081", kCpuFamilyA18},
      {"iPhone17,4", "D48AP", "D48", "iPhone 16 Plus", "MXUT3", "A3082", kCpuFamilyA18},
      {"iPhone17,1", "D93AP", "D93", "iPhone 16 Pro", "MYND3", "A3083", kCpuFamilyA18Pro},
      {"iPhone17,2", "D94AP", "D94", "iPhone 16 Pro Max", "MYW33", "A3084", kCpuFamilyA18Pro},
      {"iPhone17,5", "V59AP", "V59", "iPhone 16e", "MD1Q4", "A3212", kCpuFamilyA18},
      {"iPhone18,1", "V53AP", "V53", "iPhone 17 Pro", "", "A3256", kCpuFamilyA19Pro},
      {"iPhone18,2", "V54AP", "V54", "iPhone 17 Pro Max", "", "A3257", kCpuFamilyA19Pro},
      {"iPhone18,3", "V57AP", "V57", "iPhone 17", "", "A3258", kCpuFamilyA19},
      {"iPhone18,4", "D23AP", "D23", "iPhone Air", "", "A3260", kCpuFamilyA19Pro},
      {"iPhone18,5", "V159AP", "V159", "iPhone 17e", "", "A3575", kCpuFamilyA19},
      {"iPhone19,2", "V63AP", "V63", "iPhone 18 Pro", "", "A3472", kCpuFamilyA20ProApprox},
      {"iPhone19,3", "V64AP", "V64", "iPhone 18 Pro Max", "", "A3473", kCpuFamilyA20ProApprox},
      {"iPhone19,7", "V64sAP", "V64s", "iPhone 18 Pro Max", "", "A3717", kCpuFamilyA20ProApprox},
      {"iPhone19,4", "V68AP", "V68", "iPhone Duo", "", "A3447", kCpuFamilyA20ProApprox},
      {"iPad12,1", "", "", "iPad 9", "", "", kCpuFamilyA13},
      {"iPad12,2", "", "", "iPad 9", "", "", kCpuFamilyA13},
      {"iPad13,18", "J271AP", "J271", "iPad 10", "", "", kCpuFamilyA14M1},
      {"iPad13,19", "", "", "iPad 10", "", "", kCpuFamilyA14M1},
      {"iPad15,7", "J481AP", "J481", "iPad (A16)", "", "", kCpuFamilyA16},
      {"iPad15,8", "J482AP", "J482", "iPad (A16)", "", "", kCpuFamilyA16},
      {"iPad13,1", "", "", "iPad Air 4", "", "", kCpuFamilyA14M1},
      {"iPad13,2", "", "", "iPad Air 4", "", "", kCpuFamilyA14M1},
      {"iPad13,16", "J407AP", "J407", "iPad Air 5", "", "", kCpuFamilyA14M1},
      {"iPad13,17", "J408AP", "J408", "iPad Air 5", "", "", kCpuFamilyA14M1},
      {"iPad14,8", "J507AP", "J507", "iPad Air 11-inch (M2)", "MUWC3", "A2902", kCpuFamilyA15M2},
      {"iPad14,9", "J508AP", "J508", "iPad Air 11-inch (M2)", "MUXD3", "A2903", kCpuFamilyA15M2},
      {"iPad15,3", "J607AP", "J607", "iPad Air 11-inch (M3)", "", "", kCpuFamilyM3},
      {"iPad15,4", "J608AP", "J608", "iPad Air 11-inch (M3)", "", "", kCpuFamilyM3},
      {"iPad16,8", "J707AP", "J707", "iPad Air 11-inch (M4)", "", "A3459", kCpuFamilyM4},
      {"iPad16,9", "J708AP", "J708", "iPad Air 11-inch (M4)", "", "A3460", kCpuFamilyM4},
      {"iPad14,10", "J537AP", "J537", "iPad Air 13-inch (M2)", "MV273", "A2898", kCpuFamilyA15M2},
      {"iPad14,11", "J538AP", "J538", "iPad Air 13-inch (M2)", "MV6R3", "A2899", kCpuFamilyA15M2},
      {"iPad15,5", "J637AP", "J637", "iPad Air 13-inch (M3)", "", "", kCpuFamilyM3},
      {"iPad15,6", "J638AP", "J638", "iPad Air 13-inch (M3)", "", "", kCpuFamilyM3},
      {"iPad16,10", "J737AP", "J737", "iPad Air 13-inch (M4)", "", "A3461", kCpuFamilyM4},
      {"iPad16,11", "J738AP", "J738", "iPad Air 13-inch (M4)", "", "A3462", kCpuFamilyM4},
      {"iPad14,1", "J310AP", "J310", "iPad mini (6th generation)", "MK7M3", "A2567", kCpuFamilyA15M2},
      {"iPad14,2", "J311AP", "J311", "iPad mini (6th generation)", "MK893", "A2568", kCpuFamilyA15M2},
      {"iPad16,1", "J410AP", "J410", "iPad mini (A17 Pro)", "MXN63", "A2993", kCpuFamilyA17Pro},
      {"iPad16,2", "J411AP", "J411", "iPad mini (A17 Pro)", "MXPN3", "A2995", kCpuFamilyA17Pro},
      {"iPad19,1", "J510AP", "J510", "iPad mini (A20 Pro)", "", "", kCpuFamilyA20ProApprox},
      {"iPad19,2", "J511AP", "J511", "iPad mini (A20 Pro)", "", "", kCpuFamilyA20ProApprox},
      {"iPad13,4", "J517AP", "J517", "iPad Pro 11-inch 3", "", "", kCpuFamilyA14M1},
      {"iPad13,5", "", "", "iPad Pro 11-inch 3", "", "", kCpuFamilyA14M1},
      {"iPad13,6", "", "", "iPad Pro 11-inch 3", "", "", kCpuFamilyA14M1},
      {"iPad13,7", "", "", "iPad Pro 11-inch 3", "", "", kCpuFamilyA14M1},
      {"iPad14,3", "J617AP", "J617", "iPad Pro (11-inch) (4th generation)", "MNXD3", "A2759", kCpuFamilyA15M2},
      {"iPad14,4", "J618AP", "J618", "iPad Pro (11-inch) (4th generation)", "MNYN3", "A2435", kCpuFamilyA15M2},
      {"iPad16,3", "J717AP", "J717", "iPad Pro 11-inch (M4)", "MVV83", "A2836", kCpuFamilyM4},
      {"iPad16,4", "J718AP", "J718", "iPad Pro 11-inch (M4)", "MVW53", "A2837", kCpuFamilyM4},
      {"iPad17,1", "J817AP", "J817", "iPad Pro 11-inch (M5)", "", "A3357", kCpuFamilyM5},
      {"iPad17,2", "J818AP", "J818", "iPad Pro 11-inch (M5)", "", "A3358", kCpuFamilyM5},
      {"iPad13,8", "J522AP", "J522", "iPad Pro 12.9-inch 5", "", "", kCpuFamilyA14M1},
      {"iPad13,9", "", "", "iPad Pro 12.9-inch 5", "", "", kCpuFamilyA14M1},
      {"iPad13,10", "", "", "iPad Pro 12.9-inch 5", "", "", kCpuFamilyA14M1},
      {"iPad13,11", "", "", "iPad Pro 12.9-inch 5", "", "", kCpuFamilyA14M1},
      {"iPad14,5", "J620AP", "J620", "iPad Pro (12.9-inch) (6th generation)", "MNXP3", "A2436", kCpuFamilyA15M2},
      {"iPad14,6", "J621AP", "J621", "iPad Pro (12.9-inch) (6th generation)", "MNYF3", "A2437", kCpuFamilyA15M2},
      {"iPad16,5", "J720AP", "J720", "iPad Pro 13-inch (M4)", "MVX23", "A2925", kCpuFamilyM4},
      {"iPad16,6", "J721AP", "J721", "iPad Pro 13-inch (M4)", "MVX83", "A2926", kCpuFamilyM4},
      {"iPad17,3", "J820AP", "J820", "iPad Pro 13-inch (M5)", "", "A3360", kCpuFamilyM5},
      {"iPad17,4", "J821AP", "J821", "iPad Pro 13-inch (M5)", "", "A3361", kCpuFamilyM5},
  };
  const char* pname = canon;
  set(g_id.model_number, sizeof g_id.model_number, "");
  set(g_id.regulatory_model, sizeof g_id.regulatory_model, "");
  for (const auto& m : kModels) {
    if (!strcmp(canon, m.machine)) {
      if (m.board[0]) set(g_id.board, sizeof g_id.board, m.board);
      if (m.target[0]) set(g_id.target_type, sizeof g_id.target_type, m.target);
      pname = m.pname;
      set(g_id.model_number, sizeof g_id.model_number, m.model_num);
      set(g_id.regulatory_model, sizeof g_id.regulatory_model, m.reg_model);
      if (m.cpu_family != 0) g_id.cpu_family = m.cpu_family;
      break;
    }
  }
  set(g_id.product_name, sizeof g_id.product_name, pname);
  set(g_id.marketing_name, sizeof g_id.marketing_name, pname);
  g_model_overridden = true;
  return true;
}

bool model_overridden() { return g_model_overridden; }

bool sync_mobilegestalt_mode(const char* root, unsigned width, unsigned height, bool dynamic_island) {
  if (!root || !ios()) return false;
  std::string d(root);
  while (d.size() > 1 && d.back() == '/') d.pop_back();
  size_t slash = d.find_last_of('/');
  if (slash != std::string::npos) d.resize(slash ? slash : 1);
  else d = ".";
  const std::string marker = (d == "/" ? "" : d) + "/display-mode";
  const std::string cache = std::string(root) +
      "/private/var/containers/Shared/SystemGroup/systemgroup.com.apple.mobilegestaltcache"
      "/Library/Caches/com.apple.MobileGestalt.plist";

  char last[96] = {};
  bool had_marker = false;
  if (FILE* f = fopen(marker.c_str(), "r")) {
    had_marker = true;
    if (!fgets(last, sizeof last, f)) last[0] = 0;
    fclose(f);
  }

  // Ordinary iPad boots have no display-mode marker: leave their cache untouched unless an
  // override is active or an earlier override marker must be cleared.
  if (!phone() && !model_overridden()) {
    if (!had_marker) return false;
    if (unlink(cache.c_str()) == 0 || errno == ENOENT) {
      unlink(marker.c_str());
      return true;
    }
    return false;
  }

  char mode[96];
  if (!model_overridden()) {
    snprintf(mode, sizeof mode, "%ux%u@%u%s\n", width, height, display_scale(),
             dynamic_island ? " island" : "");
  } else {
    snprintf(mode, sizeof mode, "%ux%u@%u%s|%s|v2\n", width, height, display_scale(),
             dynamic_island ? " island" : "", get().machine);
  }
  if (!had_marker || strcmp(last, mode) != 0) {
    if (unlink(cache.c_str()) == 0 || errno == ENOENT) {
      if (FILE* f = fopen(marker.c_str(), "w")) {
        fputs(mode, f);
        fclose(f);
      }
      return true;
    }
  }
  return false;
}

bool configure_display(const char* spec) {
  if (!phone()) return false;
  // PhoneDisplay rounds to even points from the stock aspect through 21:9. Its WIDTHS are
  // these (PhoneDisplayTest and tests/host/identitytest.cpp check both sides).
  unsigned w, h, scale;
  if (sscanf(spec, "%4ux%4u@%1u", &w, &h, &scale) != 3) return false;
  for (unsigned points : {320u, 346u, 360u, 390u, 406u, 460u, 520u}) {
    if ((scale == 2 || scale == 3) && w == points * scale && h % (2 * scale) == 0 &&
        h >= 2 * ((points * 422 + 195) / 390) * scale && h <= 2 * ((points * 7 + 3) / 6) * scale) {
      char mode[32];
      snprintf(mode, sizeof mode, "%ux%u@%u", w, h, scale);
      if (strcmp(spec, mode)) continue;
      g_id.panel_width = w;
      g_id.panel_height = h;
      g_id.panel_ppi = (460 * w + 585) / 1170;
      g_scale = scale;
      return true;
    }
  }
  return false;
}

bool phone() { get(); return strncmp(g_root_machine, "iPhone", 6) == 0; }
bool homeview() { get(); return strcmp(g_root_machine, "HomeAccessory17,1") == 0; }
bool tv() {
  get();
  return strncmp(g_root_machine, "AppleTV", 7) == 0 || homeview();
}
bool watch() { get(); return strncmp(g_root_machine, "Watch", 5) == 0; }
bool mac() { get(); return strncmp(g_root_machine, "Mac", 3) == 0; }

bool ios() { return phone() || strncmp(g_root_machine, "iPad", 4) == 0; }

}  // namespace idroid::identity
