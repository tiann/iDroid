// SPDX-License-Identifier: GPL-3.0-or-later
// Loaded into SpringBoard (ikernel, proc.cpp): reports the interface orientations the screen
// in front allows (a UIInterfaceOrientationMask) through /dev/idroid-orientation-mask, which
// only SpringBoard may write. A desktop window on Android then knows an app, or the Home
// Screen, that holds the device's way up, not only which way iOS is turned (DesktopControls).
//
// Observed in SpringBoard on 24B156 (names only): SpringBoard's sceneManager lists the apps
// in front (externalForegroundApplicationSceneHandles), each scene handle answering
// supportedInterfaceOrientations as SpringBoard has settled them (Safari's 26: all but upside
// down) and isEffectivelyForeground; with none in front, the
// Home Screen's view controller answers for it (SBHomeScreenWindow's homeScreenViewController).
// Anything missing reports nothing, and the window goes by the way iOS is turned alone.
#import <UIKit/UIKit.h>
#import <objc/message.h>
#include <fcntl.h>
#include <stdio.h>
#include <unistd.h>

static NSUInteger gReported = NSUIntegerMax;

static NSUInteger maskOf(id object) {
  SEL s = @selector(supportedInterfaceOrientations);
  if (!object || ![object respondsToSelector:s]) return 0;
  return ((NSUInteger (*)(id, SEL))objc_msgSend)(object, s);
}

static id send(id object, NSString *selector) {
  SEL s = NSSelectorFromString(selector);
  if (!object || ![object respondsToSelector:s]) return nil;
  return ((id (*)(id, SEL))objc_msgSend)(object, s);
}

// What the apps in front all allow; 0 when none is (or none can be asked).
static NSUInteger foregroundMask(BOOL *any) {
  *any = NO;
  id handles = send(send(UIApplication.sharedApplication, @"sceneManager"), @"externalForegroundApplicationSceneHandles");
  if (![handles conformsToProtocol:@protocol(NSFastEnumeration)]) return 0;
  SEL foreground = NSSelectorFromString(@"isEffectivelyForeground");
  NSUInteger mask = UIInterfaceOrientationMaskAll;
  for (id handle in (id<NSFastEnumeration>)handles) {
    if ([handle respondsToSelector:foreground] && !((BOOL (*)(id, SEL))objc_msgSend)(handle, foreground)) continue;
    NSUInteger m = maskOf(handle);
    if (!m) continue;
    *any = YES;
    mask &= m;
  }
  return *any ? mask : 0;
}

static NSUInteger homeScreenMask(void) {
  Class homeWindow = NSClassFromString(@"SBHomeScreenWindow");
  if (!homeWindow) return 0;
  for (UIScene *scene in UIApplication.sharedApplication.connectedScenes) {
    if (![scene isKindOfClass:UIWindowScene.class]) continue;
    for (UIWindow *window in ((UIWindowScene *)scene).windows)
      if ([window isKindOfClass:homeWindow]) return maskOf(send(window, @"homeScreenViewController"));
  }
  return 0;
}

static void report(void) {
  BOOL any;
  NSUInteger mask = foregroundMask(&any);
  if (!any) mask = homeScreenMask();
  if (!mask || mask == gReported) return;
  int fd = open("/dev/idroid-orientation-mask", O_WRONLY | O_CLOEXEC);
  if (fd < 0) return;
  char line[24];
  int len = snprintf(line, sizeof line, "%lu\n", (unsigned long)mask);
  if (len > 0 && write(fd, line, (size_t)len) == len) gReported = mask;
  close(fd);
}

__attribute__((constructor)) static void installOrientationReport(void) {
  // On SpringBoard's main run loop, where its scene handles live; twice a second is cheap
  // (a few messages) and soon enough for a window that waits half a second to turn.
  CFRunLoopTimerRef timer = CFRunLoopTimerCreateWithHandler(
      kCFAllocatorDefault, CFAbsoluteTimeGetCurrent() + 5, 0.5, 0, 0, ^(CFRunLoopTimerRef t) {
        @autoreleasepool {
          report();
        }
      });
  CFRunLoopAddTimer(CFRunLoopGetMain(), timer, kCFRunLoopCommonModes);
  CFRelease(timer);
}
