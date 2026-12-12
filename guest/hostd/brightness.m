// SPDX-License-Identifier: GPL-3.0-or-later

// iOS's brightness, as this screen's. The slider in Control Center and Settings sets what
// backboardd keeps as the display's brightness; with no backlight behind the firmware it
// goes nowhere, so this module reads it, kPeriod seconds apart, and writes it to kFile when it
// changed:
//   1 SEQ LEVEL
// LEVEL from 0 to 1, as iOS has it (the slider's position); SEQ grows with each. The app
// (Brightness.java) sets its window's brightness to it.
//
// Read through BackBoardServices' BKSDisplayBrightnessGetCurrent, or, where the firmware has
// not got it, CoreBrightness' BrightnessSystemClient ("DisplayBrightness").
#include "hostd.h"

#include <dlfcn.h>
#include <math.h>
#include <stdio.h>
#include <time.h>

static const char kName[] = "brightness";
static const char kFile[] = "brightness";
static const double kPeriod = 0.5;
static const double kStep = 0.005;  // what counts as a change

@interface NSObject (IDroidBrightnessClient)
- (id)copyPropertyForKey:(NSString*)key;
@end

typedef float (*GetCurrent)(void);
static GetCurrent g_get;
static NSObject* g_client;
static bool g_looked;
static double g_sent = -1;
static long long g_seq;

static void look(void) {
  if (g_looked) return;
  g_looked = true;
  void* bbs = idhost_framework(kName, "BackBoardServices");
  if (bbs) g_get = (GetCurrent)dlsym(bbs, "BKSDisplayBrightnessGetCurrent");
  if (g_get) return;
  idhost_log(kName, "no BKSDisplayBrightnessGetCurrent: trying CoreBrightness");
  if (!idhost_framework(kName, "CoreBrightness")) return;
  Class cls = NSClassFromString(@"BrightnessSystemClient");
  if (cls && [cls instancesRespondToSelector:@selector(copyPropertyForKey:)]) g_client = [[cls alloc] init];
  else idhost_log(kName, "no BrightnessSystemClient: iOS's brightness stays in iOS");
}

// iOS's brightness from 0 to 1; NAN when it cannot be read.
static double level(void) {
  look();
  if (g_get) return g_get();
  if (!g_client) return NAN;
  id v = [g_client copyPropertyForKey:@"DisplayBrightness"];
  if ([v isKindOfClass:NSClassFromString(@"NSDictionary")]) v = [v valueForKey:@"Brightness"];
  if ([v respondsToSelector:@selector(doubleValue)]) return [(NSNumber*)v doubleValue];
  return NAN;
}

static void start(dispatch_queue_t queue) {
  g_seq = (long long)time(NULL) * 1000;  // grows across the daemon's runs too
  const long long session = g_seq;      // this run's: its first level is no slider move
  idhost_every(queue, kPeriod, ^{
    double v = level();
    if (isnan(v)) return;
    v = v < 0 ? 0 : v > 1 ? 1 : v;
    if (g_sent >= 0 && fabs(v - g_sent) < kStep) return;
    char line[64];
    snprintf(line, sizeof line, "1 %lld %.4f %lld\n", ++g_seq, v, session);
    if (!idhost_write(kFile, line)) {
      idhost_log(kName, "cannot write %s", kFile);
      return;
    }
    if (g_sent < 0) idhost_log(kName, "first level %.3f", v);
    else idhost_log(kName, "level %.3f", v);  // the slider's moves, to see whether iOS keeps them
    g_sent = v;
  });
}

IDHOST_MODULE(brightness, start)
