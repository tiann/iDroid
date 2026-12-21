// SPDX-License-Identifier: GPL-3.0-or-later

// Host test of identity::configure_display (built for Android, run on the device): every
// mode the app's PhoneDisplay can pass as --phone-display is one ikernel accepts, so no
// choice in Settings stops iOS from booting, and modes it cannot make are refused.
//   scripts/test-host.sh
#include <cmath>
#include <cstdarg>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <filesystem>
#include <string>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

#include "../../kernel/identity.h"
#include "../../kernel/path.h"

namespace idroid {
uint32_t g_log_mask = 0;
void logf(const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  vfprintf(stderr, fmt, ap);
  va_end(ap);
  fputc(10, stderr);
}
[[noreturn]] void fatal(const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  vfprintf(stderr, fmt, ap);
  va_end(ap);
  abort();
}
}  // namespace idroid

using namespace idroid;

static int failures;

// PhoneDisplay.WIDTHS, in app/src/dev/idroid/panel/PhoneDisplay.java.
static const int kWidths[] = {320, 346, 360, 390, 406, 460, 520};

// The mode PhoneDisplay makes for these points and scale on a panel of shortSide x longSide
// (0 x 0: no panel known), as its constructor works it out.
static std::string phone_display(int points, int scale, int shortSide, int longSide) {
  float ratio = shortSide > 0 ? static_cast<float>(longSide) / shortSide : 0;
  if (ratio < 844.0f / 390 || ratio > 21.0f / 9) ratio = 844.0f / 390;
  int height = 2 * static_cast<int>(std::lround(points * ratio / 2)) * scale;
  char spec[32];
  snprintf(spec, sizeof spec, "%dx%d@%d", points * scale, height, scale);
  return spec;
}

static void expect(const std::string& spec, bool want) {
  bool got = identity::configure_display(spec.c_str());
  if (got != want) {
    fprintf(stderr, "FAIL %s: %s, want %s\n", spec.c_str(), got ? "accepted" : "refused",
            want ? "accepted" : "refused");
    ++failures;
  } else {
    printf("ok %s %s\n", spec.c_str(), got ? "accepted" : "refused");
  }
}

int main() {
  const char* tmp = getenv("TMPDIR");
  if (!tmp || !*tmp) tmp = access("/data/local/tmp", W_OK) == 0 ? "/data/local/tmp" : "/tmp";
  char root[256];
  snprintf(root, sizeof root, "%s/identitytest.XXXXXX", tmp);
  char* dir = mkdtemp(root);
  if (!dir) {
    perror("mkdtemp");
    return 1;
  }
  std::string caches = std::string(dir) + "/System/Library/Caches/idroid";
  for (const char* sub : {"/System", "/System/Library", "/System/Library/Caches", "/System/Library/Caches/idroid"})
    mkdir((std::string(dir) + sub).c_str(), 0755);
  if (FILE* f = fopen((caches + "/identity").c_str(), "w")) {
    fputs("machine=iPhone15,2\n", f);
    fclose(f);
  }
  // Verify iPad MobileGestalt cache handling in an isolated child process before loading the phone root.
  {
    pid_t ipad_child = fork();
    if (ipad_child == 0) {
      int cfails = 0;
      char pbuf[256];
      snprintf(pbuf, sizeof pbuf, "%s/ipadtest.XXXXXX", tmp);
      char* pbase = mkdtemp(pbuf);
      if (!pbase) _exit(2);
      const std::string proot = std::string(pbase) + "/root";
      const std::string pcaches = proot + "/System/Library/Caches/idroid";
      const std::string mgdir =
          proot + "/private/var/containers/Shared/SystemGroup/systemgroup.com.apple.mobilegestaltcache/Library/Caches";
      const std::string mgcache = mgdir + "/com.apple.MobileGestalt.plist";
      const std::string marker = std::string(pbase) + "/display-mode";
      std::error_code ec;
      std::filesystem::create_directories(pcaches, ec);
      std::filesystem::create_directories(mgdir, ec);
      if (FILE* f = fopen((pcaches + "/identity").c_str(), "w")) {
        fputs("machine=iPad14,1\nboard=J310AP\ntarget_type=J310\n", f);
        fclose(f);
      }
      auto write_cache = [&] {
        if (FILE* f = fopen(mgcache.c_str(), "w")) {
          fputs("cache", f);
          fclose(f);
        }
      };
      auto exists = [](const std::string& p) { return access(p.c_str(), F_OK) == 0; };
      path::set_root(proot.c_str());

      // 1. Initial unmodified iPad boot leaves cache untouched and writes no marker.
      write_cache();
      if (identity::sync_mobilegestalt_mode(proot.c_str(), 1488, 2266, false) ||
          !exists(mgcache) || exists(marker)) {
        fprintf(stderr, "FAIL initial unmodified iPad boot\n");
        ++cfails;
      }

      // 2 & 3. Overridden iPad boot clears cache and writes marker; repeat boot keeps cache.
      pid_t ov_child = fork();
      if (ov_child == 0) {
        int ofails = 0;
        if (!identity::configure_device_model("iPad17,3")) ++ofails;
        if (!identity::sync_mobilegestalt_mode(proot.c_str(), 1488, 2266, false) ||
            exists(mgcache) || !exists(marker)) {
          fprintf(stderr, "FAIL overridden iPad boot cache invalidation\n");
          ++ofails;
        }
        char buf[96] = {};
        if (FILE* f = fopen(marker.c_str(), "r")) {
          if (!fgets(buf, sizeof buf, f)) buf[0] = 0;
          fclose(f);
        }
        if (!strstr(buf, "|iPad17,3|v2\n")) {
          fprintf(stderr, "FAIL overridden iPad marker: %s\n", buf);
          ++ofails;
        }
        write_cache();
        if (identity::sync_mobilegestalt_mode(proot.c_str(), 1488, 2266, false) ||
            !exists(mgcache)) {
          fprintf(stderr, "FAIL repeated overridden iPad boot cleared cache\n");
          ++ofails;
        }
        _exit(ofails ? 1 : 0);
      }
      int ov_status = -1;
      if (ov_child <= 0 || waitpid(ov_child, &ov_status, 0) != ov_child ||
          !WIFEXITED(ov_status) || WEXITSTATUS(ov_status) != 0) {
        ++cfails;
      }

      // 4. Reverting to unmodified iPad boot clears cache and removes marker.
      write_cache();
      if (!identity::sync_mobilegestalt_mode(proot.c_str(), 1488, 2266, false) ||
          exists(mgcache) || exists(marker)) {
        fprintf(stderr, "FAIL revert unmodified iPad boot\n");
        ++cfails;
      }

      // 5. Subsequent unmodified iPad boot keeps cache and writes no marker.
      write_cache();
      if (identity::sync_mobilegestalt_mode(proot.c_str(), 1488, 2266, false) ||
          !exists(mgcache) || exists(marker)) {
        fprintf(stderr, "FAIL subsequent unmodified iPad boot\n");
        ++cfails;
      }

      std::filesystem::remove_all(pbase, ec);
      _exit(cfails ? 1 : 0);
    }
    int ipad_status = -1;
    if (ipad_child <= 0 || waitpid(ipad_child, &ipad_status, 0) != ipad_child ||
        !WIFEXITED(ipad_status) || WEXITSTATUS(ipad_status) != 0) {
      fprintf(stderr, "FAIL iPad MobileGestalt cache lifecycle test\n");
      ++failures;
    } else {
      printf("ok iPad MobileGestalt cache lifecycle\n");
    }
  }

  path::set_root(dir);

  // Every width at both backing scales: the stock aspect (no panel), the Galaxy A56's
  // 1080 x 2340 (19.5:9), a 20:9 phone and the 21:9 limit.
  const int panels[][2] = {{0, 0}, {1080, 2340}, {1080, 2400}, {1080, 2520}};
  for (int points : kWidths)
    for (int scale = 2; scale <= 3; ++scale)
      for (const auto& p : panels) expect(phone_display(points, scale, p[0], p[1]), true);

  // 360 pt at 3x on a 1080 x 2340 panel is the panel's own pixels.
  if (phone_display(360, 3, 1080, 2340) != "1080x2340@3") {
    fprintf(stderr, "FAIL 360 pt on 1080 x 2340: %s\n", phone_display(360, 3, 1080, 2340).c_str());
    ++failures;
  }
  if (!identity::configure_display("1080x2340@3") || identity::display_scale() != 3 ||
      identity::get().panel_width != 1080 || identity::get().panel_height != 2340) {
    fprintf(stderr, "FAIL 1080x2340@3 does not set the panel\n");
    ++failures;
  }

  // What PhoneDisplay never makes.
  expect("1080x2340@4", false);   // no 4x
  expect("1083x2340@3", false);   // not a width it offers
  expect("1110x2406@3", false);   // 370 pt: not offered
  expect("1080x2342@3", false);   // an odd height in points
  expect("1080x2334@3", false);   // shorter than the stock aspect
  expect("1080x2526@3", false);   // longer than 21:9
  expect("1080x02340@3", false);  // not written as PhoneDisplay writes it

  // Device model override validation and mapping table checks.
  auto expect_model_refused = [&](const char* model) {
    if (identity::configure_device_model(model)) {
      fprintf(stderr, "FAIL model %s: accepted, want refused\n", model ? model : "(null)");
      ++failures;
    } else {
      printf("ok model %s refused\n", model ? model : "(null)");
    }
  };
  expect_model_refused(nullptr);
  expect_model_refused("");
  expect_model_refused("MacBookAir10,1");
  expect_model_refused("Watch7,1");
  expect_model_refused("iPhone19");
  expect_model_refused("iPhone01,2");
  expect_model_refused("iPhone0,1");
  expect_model_refused("iPhone100,1");
  expect_model_refused("iPhone19,2 ");

  struct ModelCase {
    const char* machine;
    const char* pname;
    const char* board;
    const char* target;
    const char* reg;
    uint32_t cpu_family;
  };
  const ModelCase kCases[] = {
      {"iPhone14,7", "iPhone 14", "D27AP", "D27", "A2649", 0xda33d83du},
      {"iPhone16,2", "iPhone 15 Pro Max", "D84AP", "D84", "A2849", 0x2876f5b5u},
      {"iPhone17,1", "iPhone 16 Pro", "D93AP", "D93", "A3083", 0x75d4acb9u},
      {"iPhone17,3", "iPhone 16", "D47AP", "D47", "A3081", 0x204526d0u},
      {"iPhone18,5", "iPhone 17e", "V159AP", "V159", "A3575", 0x01d7a72bu},
      {"iPhone19,2", "iPhone 18 Pro", "V63AP", "V63", "A3472", 0xab345f09u},
      {"iPhone19,3", "iPhone 18 Pro Max", "V64AP", "V64", "A3473", 0xab345f09u},
      {"iPhone19,4", "iPhone Duo", "V68AP", "V68", "A3447", 0xab345f09u},
      {"iPhone19,7", "iPhone 18 Pro Max", "V64sAP", "V64s", "A3717", 0xab345f09u},
      {"iPad15,7", "iPad (A16)", "J481AP", "J481", "", 0x8765edeau},
      {"iPad16,8", "iPad Air 11-inch (M4)", "J707AP", "J707", "A3459", 0x6f5129acu},
      {"iPad17,3", "iPad Pro 13-inch (M5)", "J820AP", "J820", "A3360", 0x1d5a87e8u},
      {"iPad12,1", "iPad 9", "D27AP", "D27", "", 0x462504d2u},
      {"iPad19,1", "iPad mini (A20 Pro)", "J510AP", "J510", "", 0xab345f09u},
      {"iPhone7,2", "iPhone7,2", "D27AP", "D27", "", 0xda33d83du},
      {"iPhone20,1", "iPhone20,1", "D27AP", "D27", "", 0xab345f09u},
  };
  for (const auto& c : kCases) {
    if (!identity::configure_device_model(c.machine)) {
      fprintf(stderr, "FAIL model %s: refused\n", c.machine);
      ++failures;
      continue;
    }
    const auto& id = identity::get();
    if (strcmp(id.machine, c.machine) != 0 || strcmp(id.product_name, c.pname) != 0 ||
        strcmp(id.marketing_name, c.pname) != 0 || strcmp(id.board, c.board) != 0 ||
        strcmp(id.target_type, c.target) != 0 || strcmp(id.regulatory_model, c.reg) != 0 ||
        id.cpu_family != c.cpu_family || !identity::model_overridden()) {
      fprintf(stderr,
              "FAIL model %s: got pname='%s' board='%s' target='%s' reg='%s' cpu=0x%08x\n",
              c.machine, id.product_name, id.board, id.target_type, id.regulatory_model,
              id.cpu_family);
      ++failures;
    } else {
      printf("ok model %s -> %s (%s)\n", c.machine, id.product_name, id.board);
    }
  }

  // Switching from an explicit-board model to a model without an explicit board resets
  // board/target to the root fallback and clears the regulatory model.
  if (!identity::configure_device_model("iPhone19,2") ||
      !identity::configure_device_model("iPad12,1")) {
    fprintf(stderr, "FAIL fallback model switch\n");
    ++failures;
  } else {
    const auto& id = identity::get();
    if (strcmp(id.product_name, "iPad 9") != 0 || strcmp(id.board, "D27AP") != 0 ||
        strcmp(id.target_type, "D27") != 0 || strcmp(id.regulatory_model, "") != 0) {
      fprintf(stderr, "FAIL fallback reset: got pname='%s' board='%s' target='%s' reg='%s'\n",
              id.product_name, id.board, id.target_type, id.regulatory_model);
      ++failures;
    }
  }

  // Spoofing an iPhone root as an iPad keeps root-firmware phone() classification true.
  if (!identity::configure_device_model("iPad17,3") || !identity::phone() || !identity::ios()) {
    fprintf(stderr, "FAIL root classification after iPad override\n");
    ++failures;
  }

  std::error_code error;
  std::filesystem::remove_all(dir, error);
  if (failures) {
    fprintf(stderr, "identitytest: %d failures\n", failures);
    return 1;
  }
  printf("identitytest: done\n");
  return 0;
}
