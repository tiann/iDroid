// SPDX-License-Identifier: GPL-3.0-or-later

#include "identity.h"

#include <fcntl.h>
#include <unistd.h>

#include <cstdio>
#include <initializer_list>
#include <cstdlib>
#include <cstring>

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
    if (major >= 19) g_id.cpu_family = 0xab345f09u;      // A20 Pro (fallback: A19 Pro / Thera)
    else if (major == 18) g_id.cpu_family = 0xab345f09u; // A19 Pro (Thera)
    else if (major == 17) g_id.cpu_family = 0x75d4acb9u; // A18 Pro (Tahiti)
    else if (major == 16) g_id.cpu_family = 0x2876f5b5u; // A17 Pro (Coll)
    else if (major == 15) g_id.cpu_family = 0x8765edeau; // A16 Bionic
    else if (major == 14) g_id.cpu_family = 0xda33d83du; // A15 Bionic
    else if (major == 13) g_id.cpu_family = 0x1b588bb3u; // A14 Bionic
    else if (major == 12) g_id.cpu_family = 0x462504d2u; // A13 Bionic
    else g_id.cpu_family = 0xda33d83du;
  } else if (!strcmp(prefix, "iPad")) {
    if (major >= 19) g_id.cpu_family = 0xab345f09u;      // A20 Pro (fallback: A19 Pro / Thera)
    else if (major >= 17) g_id.cpu_family = 0x1d5a87e8u; // M5 (Hidra)
    else if (!strcmp(canon, "iPad16,1") || !strcmp(canon, "iPad16,2"))
      g_id.cpu_family = 0x2876f5b5u;                     // A17 Pro (Coll)
    else if (major == 16) g_id.cpu_family = 0x6f5129acu; // M4 (Donan)
    else if (!strcmp(canon, "iPad15,7") || !strcmp(canon, "iPad15,8"))
      g_id.cpu_family = 0x8765edeau;                     // A16 Bionic
    else if (major == 15) g_id.cpu_family = 0xfa33415eu; // M3 (Ibiza)
    else if (major == 14) g_id.cpu_family = 0xda33d83du; // M2 / A15
    else if (major == 13) g_id.cpu_family = 0x1b588bb3u; // M1 / A14
    else if (major == 12) g_id.cpu_family = 0x462504d2u; // A13 Bionic
    else g_id.cpu_family = 0xda33d83du;
  } else {
    g_id.cpu_family = 0xda33d83du;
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
  // Synced from pluwen/apple-device-model-list (iPhone, iPad, iPod Touch).
  static const ModelSpec kModels[] = {
      {"iPhone1,1", "", "", "iPhone", "", "", 0u},
      {"iPhone1,2", "", "", "iPhone 3G", "", "", 0u},
      {"iPhone2,1", "", "", "iPhone 3GS", "", "", 0u},
      {"iPhone3,1", "", "", "iPhone 4", "", "", 0u},
      {"iPhone3,2", "", "", "iPhone 4", "", "", 0u},
      {"iPhone3,3", "", "", "iPhone 4", "", "", 0u},
      {"iPhone4,1", "", "", "iPhone 4S", "", "", 0u},
      {"iPhone4,2", "", "", "iPhone 4S", "", "", 0u},
      {"iPhone4,3", "", "", "iPhone 4S", "", "", 0u},
      {"iPhone5,1", "", "", "iPhone 5", "", "", 0u},
      {"iPhone5,2", "", "", "iPhone 5", "", "", 0u},
      {"iPhone5,3", "", "", "iPhone 5C", "", "", 0u},
      {"iPhone5,4", "", "", "iPhone 5C", "", "", 0u},
      {"iPhone6,1", "", "", "iPhone 5S", "", "", 0u},
      {"iPhone6,2", "", "", "iPhone 5S", "", "", 0u},
      {"iPhone7,2", "", "", "iPhone 6", "", "", 0u},
      {"iPhone7,1", "", "", "iPhone 6 Plus", "", "", 0u},
      {"iPhone8,1", "", "", "iPhone 6S", "", "", 0u},
      {"iPhone8,2", "", "", "iPhone 6S Plus", "", "", 0u},
      {"iPhone8,4", "", "", "iPhone SE", "", "", 0u},
      {"iPhone9,1", "", "", "iPhone 7", "", "", 0u},
      {"iPhone9,3", "", "", "iPhone 7", "", "", 0u},
      {"iPhone9,2", "", "", "iPhone 7 Plus", "", "", 0u},
      {"iPhone9,4", "", "", "iPhone 7 Plus", "", "", 0u},
      {"iPhone10,1", "", "", "iPhone 8", "", "", 0u},
      {"iPhone10,4", "", "", "iPhone 8", "", "", 0u},
      {"iPhone10,2", "", "", "iPhone 8 Plus", "", "", 0u},
      {"iPhone10,5", "", "", "iPhone 8 Plus", "", "", 0u},
      {"iPhone10,3", "", "", "iPhone X", "", "", 0u},
      {"iPhone10,6", "", "", "iPhone X", "", "", 0u},
      {"iPhone11,2", "", "", "iPhone XS", "", "", 0u},
      {"iPhone11,4", "", "", "iPhone XS Max", "", "", 0u},
      {"iPhone11,6", "", "", "iPhone XS Max", "", "", 0u},
      {"iPhone11,8", "", "", "iPhone XR", "", "", 0u},
      {"iPhone12,1", "N104AP", "N104", "iPhone 11", "", "", 0x462504d2u},
      {"iPhone12,3", "D421AP", "D421", "iPhone 11 Pro", "", "", 0x462504d2u},
      {"iPhone12,5", "D431AP", "D431", "iPhone 11 Pro Max", "", "", 0x462504d2u},
      {"iPhone12,8", "D79AP", "D79", "iPhone SE (2nd generation)", "", "", 0x462504d2u},
      {"iPhone13,1", "D52gAP", "D52g", "iPhone 12 mini", "", "", 0x1b588bb3u},
      {"iPhone13,2", "D53gAP", "D53g", "iPhone 12", "", "", 0x1b588bb3u},
      {"iPhone13,3", "D53pAP", "D53p", "iPhone 12 Pro", "", "", 0x1b588bb3u},
      {"iPhone13,4", "D54pAP", "D54p", "iPhone 12 Pro Max", "", "", 0x1b588bb3u},
      {"iPhone14,4", "D16AP", "D16", "iPhone 13 mini", "", "", 0xda33d83du},
      {"iPhone14,5", "D17AP", "D17", "iPhone 13", "", "", 0xda33d83du},
      {"iPhone14,2", "D63AP", "D63", "iPhone 13 Pro", "", "", 0xda33d83du},
      {"iPhone14,3", "D64AP", "D64", "iPhone 13 Pro Max", "", "", 0xda33d83du},
      {"iPhone14,6", "D49AP", "D49", "iPhone SE (3rd generation)", "", "", 0xda33d83du},
      {"iPhone14,7", "D27AP", "D27", "iPhone 14", "MPUF3", "A2649", 0xda33d83du},
      {"iPhone14,8", "D28AP", "D28", "iPhone 14 Plus", "MQ4X3", "A2632", 0xda33d83du},
      {"iPhone15,2", "D73AP", "D73", "iPhone 14 Pro", "MQ0G3", "A2650", 0x8765edeau},
      {"iPhone15,3", "D74AP", "D74", "iPhone 14 Pro Max", "MQ8T3", "A2651", 0x8765edeau},
      {"iPhone15,4", "D37AP", "D37", "iPhone 15", "MTP03", "A2846", 0x8765edeau},
      {"iPhone15,5", "D38AP", "D38", "iPhone 15 Plus", "MU1V3", "A2847", 0x8765edeau},
      {"iPhone16,1", "D83AP", "D83", "iPhone 15 Pro", "MTQU3", "A2848", 0x2876f5b5u},
      {"iPhone16,2", "D84AP", "D84", "iPhone 15 Pro Max", "MU683", "A2849", 0x2876f5b5u},
      {"iPhone17,3", "D47AP", "D47", "iPhone 16", "MYAP3", "A3081", 0x204526d0u},
      {"iPhone17,4", "D48AP", "D48", "iPhone 16 Plus", "MXUT3", "A3082", 0x204526d0u},
      {"iPhone17,1", "D93AP", "D93", "iPhone 16 Pro", "MYND3", "A3083", 0x75d4acb9u},
      {"iPhone17,2", "D94AP", "D94", "iPhone 16 Pro Max", "MYW33", "A3084", 0x75d4acb9u},
      {"iPhone17,5", "V59AP", "V59", "iPhone 16e", "MD1Q4", "A3212", 0x204526d0u},
      {"iPhone18,1", "V53AP", "V53", "iPhone 17 Pro", "", "A3256", 0xab345f09u},
      {"iPhone18,2", "V54AP", "V54", "iPhone 17 Pro Max", "", "A3257", 0xab345f09u},
      {"iPhone18,3", "V57AP", "V57", "iPhone 17", "", "A3258", 0x01d7a72bu},
      {"iPhone18,4", "D23AP", "D23", "iPhone Air", "", "A3260", 0xab345f09u},
      {"iPhone18,5", "V159AP", "V159", "iPhone 17e", "", "A3575", 0x01d7a72bu},
      {"iPhone19,2", "V63AP", "V63", "iPhone 18 Pro", "", "A3472", 0xab345f09u},
      {"iPhone19,3", "V64AP", "V64", "iPhone 18 Pro Max", "", "A3473", 0xab345f09u},
      {"iPhone19,7", "V64sAP", "V64s", "iPhone 18 Pro Max", "", "A3717", 0xab345f09u},
      {"iPhone19,4", "V68AP", "V68", "iPhone Duo", "", "A3447", 0xab345f09u},
      {"iPad1,1", "", "", "iPad", "", "", 0u},
      {"iPad2,1", "", "", "iPad 2", "", "", 0u},
      {"iPad2,2", "", "", "iPad 2", "", "", 0u},
      {"iPad2,3", "", "", "iPad 2", "", "", 0u},
      {"iPad2,4", "", "", "iPad 2", "", "", 0u},
      {"iPad3,1", "", "", "iPad 3", "", "", 0u},
      {"iPad3,2", "", "", "iPad 3", "", "", 0u},
      {"iPad3,3", "", "", "iPad 3", "", "", 0u},
      {"iPad3,4", "", "", "iPad 4", "", "", 0u},
      {"iPad3,5", "", "", "iPad 4", "", "", 0u},
      {"iPad3,6", "", "", "iPad 4", "", "", 0u},
      {"iPad6,11", "", "", "iPad 5", "", "", 0u},
      {"iPad6,12", "", "", "iPad 5", "", "", 0u},
      {"iPad7,5", "", "", "iPad 6", "", "", 0u},
      {"iPad7,6", "", "", "iPad 6", "", "", 0u},
      {"iPad7,11", "", "", "iPad 7", "", "", 0u},
      {"iPad7,12", "", "", "iPad 7", "", "", 0u},
      {"iPad11,6", "", "", "iPad 8", "", "", 0u},
      {"iPad11,7", "", "", "iPad 8", "", "", 0u},
      {"iPad12,1", "", "", "iPad 9", "", "", 0x462504d2u},
      {"iPad12,2", "", "", "iPad 9", "", "", 0x462504d2u},
      {"iPad13,18", "J271AP", "J271", "iPad 10", "", "", 0x1b588bb3u},
      {"iPad13,19", "", "", "iPad 10", "", "", 0x1b588bb3u},
      {"iPad15,7", "J481AP", "J481", "iPad (A16)", "", "", 0x8765edeau},
      {"iPad15,8", "J482AP", "J482", "iPad (A16)", "", "", 0x8765edeau},
      {"iPad4,1", "", "", "iPad Air", "", "", 0u},
      {"iPad4,2", "", "", "iPad Air", "", "", 0u},
      {"iPad4,3", "", "", "iPad Air", "", "", 0u},
      {"iPad5,3", "", "", "iPad Air 2", "", "", 0u},
      {"iPad5,4", "", "", "iPad Air 2", "", "", 0u},
      {"iPad11,3", "", "", "iPad Air 3", "", "", 0u},
      {"iPad11,4", "", "", "iPad Air 3", "", "", 0u},
      {"iPad13,1", "", "", "iPad Air 4", "", "", 0x1b588bb3u},
      {"iPad13,2", "", "", "iPad Air 4", "", "", 0x1b588bb3u},
      {"iPad13,16", "J407AP", "J407", "iPad Air 5", "", "", 0x1b588bb3u},
      {"iPad13,17", "J408AP", "J408", "iPad Air 5", "", "", 0x1b588bb3u},
      {"iPad14,8", "J507AP", "J507", "iPad Air 11-inch (M2)", "MUWC3", "A2902", 0xda33d83du},
      {"iPad14,9", "J508AP", "J508", "iPad Air 11-inch (M2)", "MUXD3", "A2903", 0xda33d83du},
      {"iPad15,3", "J607AP", "J607", "iPad Air 11-inch (M3)", "", "", 0xfa33415eu},
      {"iPad15,4", "J608AP", "J608", "iPad Air 11-inch (M3)", "", "", 0xfa33415eu},
      {"iPad16,8", "J707AP", "J707", "iPad Air 11-inch (M4)", "", "A3459", 0x6f5129acu},
      {"iPad16,9", "J708AP", "J708", "iPad Air 11-inch (M4)", "", "A3460", 0x6f5129acu},
      {"iPad14,10", "J537AP", "J537", "iPad Air 13-inch (M2)", "MV273", "A2898", 0xda33d83du},
      {"iPad14,11", "J538AP", "J538", "iPad Air 13-inch (M2)", "MV6R3", "A2899", 0xda33d83du},
      {"iPad15,5", "J637AP", "J637", "iPad Air 13-inch (M3)", "", "", 0xfa33415eu},
      {"iPad15,6", "J638AP", "J638", "iPad Air 13-inch (M3)", "", "", 0xfa33415eu},
      {"iPad16,10", "J737AP", "J737", "iPad Air 13-inch (M4)", "", "A3461", 0x6f5129acu},
      {"iPad16,11", "J738AP", "J738", "iPad Air 13-inch (M4)", "", "A3462", 0x6f5129acu},
      {"iPad2,5", "", "", "iPad Mini", "", "", 0u},
      {"iPad2,6", "", "", "iPad Mini", "", "", 0u},
      {"iPad2,7", "", "", "iPad Mini", "", "", 0u},
      {"iPad4,4", "", "", "iPad Mini 2", "", "", 0u},
      {"iPad4,5", "", "", "iPad Mini 2", "", "", 0u},
      {"iPad4,6", "", "", "iPad Mini 2", "", "", 0u},
      {"iPad4,7", "", "", "iPad Mini 3", "", "", 0u},
      {"iPad4,8", "", "", "iPad Mini 3", "", "", 0u},
      {"iPad4,9", "", "", "iPad Mini 3", "", "", 0u},
      {"iPad5,1", "", "", "iPad Mini 4", "", "", 0u},
      {"iPad5,2", "", "", "iPad Mini 4", "", "", 0u},
      {"iPad11,1", "", "", "iPad Mini 5", "", "", 0u},
      {"iPad11,2", "", "", "iPad Mini 5", "", "", 0u},
      {"iPad14,1", "J310AP", "J310", "iPad mini (6th generation)", "MK7M3", "A2567", 0xda33d83du},
      {"iPad14,2", "J311AP", "J311", "iPad mini (6th generation)", "MK893", "A2568", 0xda33d83du},
      {"iPad16,1", "J410AP", "J410", "iPad mini (A17 Pro)", "MXN63", "A2993", 0x2876f5b5u},
      {"iPad16,2", "J411AP", "J411", "iPad mini (A17 Pro)", "MXPN3", "A2995", 0x2876f5b5u},
      {"iPad19,1", "J510AP", "J510", "iPad mini (A20 Pro)", "", "", 0xab345f09u},
      {"iPad19,2", "J511AP", "J511", "iPad mini (A20 Pro)", "", "", 0xab345f09u},
      {"iPad6,3", "", "", "iPad Pro 9.7-inch", "", "", 0u},
      {"iPad6,4", "", "", "iPad Pro 9.7-inch", "", "", 0u},
      {"iPad7,3", "", "", "iPad Pro 10.5-inch", "", "", 0u},
      {"iPad7,4", "", "", "iPad Pro 10.5-inch", "", "", 0u},
      {"iPad8,1", "", "", "iPad Pro 11-inch", "", "", 0u},
      {"iPad8,2", "", "", "iPad Pro 11-inch", "", "", 0u},
      {"iPad8,3", "", "", "iPad Pro 11-inch", "", "", 0u},
      {"iPad8,4", "", "", "iPad Pro 11-inch", "", "", 0u},
      {"iPad8,9", "", "", "iPad Pro 11-inch 2", "", "", 0u},
      {"iPad8,10", "", "", "iPad Pro 11-inch 2", "", "", 0u},
      {"iPad13,4", "J517AP", "J517", "iPad Pro 11-inch 3", "", "", 0x1b588bb3u},
      {"iPad13,5", "", "", "iPad Pro 11-inch 3", "", "", 0x1b588bb3u},
      {"iPad13,6", "", "", "iPad Pro 11-inch 3", "", "", 0x1b588bb3u},
      {"iPad13,7", "", "", "iPad Pro 11-inch 3", "", "", 0x1b588bb3u},
      {"iPad14,3", "J617AP", "J617", "iPad Pro (11-inch) (4th generation)", "MNXD3", "A2759", 0xda33d83du},
      {"iPad14,4", "J618AP", "J618", "iPad Pro (11-inch) (4th generation)", "MNYN3", "A2435", 0xda33d83du},
      {"iPad16,3", "J717AP", "J717", "iPad Pro 11-inch (M4)", "MVV83", "A2836", 0x6f5129acu},
      {"iPad16,4", "J718AP", "J718", "iPad Pro 11-inch (M4)", "MVW53", "A2837", 0x6f5129acu},
      {"iPad17,1", "J817AP", "J817", "iPad Pro 11-inch (M5)", "", "A3357", 0x1d5a87e8u},
      {"iPad17,2", "J818AP", "J818", "iPad Pro 11-inch (M5)", "", "A3358", 0x1d5a87e8u},
      {"iPad6,7", "", "", "iPad Pro 12.9-inch", "", "", 0u},
      {"iPad6,8", "", "", "iPad Pro 12.9-inch", "", "", 0u},
      {"iPad7,1", "", "", "iPad Pro 12.9-inch 2", "", "", 0u},
      {"iPad7,2", "", "", "iPad Pro 12.9-inch 2", "", "", 0u},
      {"iPad8,5", "", "", "iPad Pro 12.9-inch 3", "", "", 0u},
      {"iPad8,6", "", "", "iPad Pro 12.9-inch 3", "", "", 0u},
      {"iPad8,7", "", "", "iPad Pro 12.9-inch 3", "", "", 0u},
      {"iPad8,8", "", "", "iPad Pro 12.9-inch 3", "", "", 0u},
      {"iPad8,11", "", "", "iPad Pro 12.9-inch 4", "", "", 0u},
      {"iPad8,12", "", "", "iPad Pro 12.9-inch 4", "", "", 0u},
      {"iPad13,8", "J522AP", "J522", "iPad Pro 12.9-inch 5", "", "", 0x1b588bb3u},
      {"iPad13,9", "", "", "iPad Pro 12.9-inch 5", "", "", 0x1b588bb3u},
      {"iPad13,10", "", "", "iPad Pro 12.9-inch 5", "", "", 0x1b588bb3u},
      {"iPad13,11", "", "", "iPad Pro 12.9-inch 5", "", "", 0x1b588bb3u},
      {"iPad14,5", "J620AP", "J620", "iPad Pro (12.9-inch) (6th generation)", "MNXP3", "A2436", 0xda33d83du},
      {"iPad14,6", "J621AP", "J621", "iPad Pro (12.9-inch) (6th generation)", "MNYF3", "A2437", 0xda33d83du},
      {"iPad16,5", "J720AP", "J720", "iPad Pro 13-inch (M4)", "MVX23", "A2925", 0x6f5129acu},
      {"iPad16,6", "J721AP", "J721", "iPad Pro 13-inch (M4)", "MVX83", "A2926", 0x6f5129acu},
      {"iPad17,3", "J820AP", "J820", "iPad Pro 13-inch (M5)", "", "A3360", 0x1d5a87e8u},
      {"iPad17,4", "J821AP", "J821", "iPad Pro 13-inch (M5)", "", "A3361", 0x1d5a87e8u},
      {"iPod1,1", "", "", "iPod Touch", "", "", 0u},
      {"iPod2,1", "", "", "iPod Touch 2", "", "", 0u},
      {"iPod3,1", "", "", "iPod Touch 3", "", "", 0u},
      {"iPod4,1", "", "", "iPod Touch 4", "", "", 0u},
      {"iPod5,1", "", "", "iPod Touch 5", "", "", 0u},
      {"iPod7,1", "", "", "iPod Touch 6", "", "", 0u},
      {"iPod9,1", "", "", "iPod Touch 7", "", "", 0u},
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
