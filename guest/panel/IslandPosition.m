// SPDX-License-Identifier: GPL-3.0-or-later
#import <UIKit/UIKit.h>
#import <objc/runtime.h>
#include <stdlib.h>
#include <string.h>

// SpringBoard on iOS 27.2.1 has a separate SBSystemApertureWindow for the island.
// Keep its scene, display shape and safe areas intact. Only move the root content
// of that window so the status bar and ordinary application windows do not move.
static void (*layoutWindow)(UIWindow *, SEL);
static int lift;

static void layoutIsland(UIWindow *window, SEL cmd) {
  layoutWindow(window, cmd);
  UIView *content = window.rootViewController.viewIfLoaded;
  if (!content) return;
  CGSize size = window.bounds.size;
  CGAffineTransform transform = content.transform;
  // Leave presentation transitions and transforms applied by the system alone.
  if (transform.a != 1 || transform.d != 1 || transform.b || transform.c || transform.tx ||
      (transform.ty != 0 && transform.ty != -lift)) return;
  CGFloat y = size.width > 0 && size.height > size.width ? -lift : 0;
  if (transform.ty != y) {
    transform.ty = y;
    content.transform = transform;
  }
}

__attribute__((constructor)) static void installIslandPosition(void) {
  const char *value = getenv("IDROID_ISLAND_LIFT");
  const char *name = getprogname();
  if (!value || !name || strcmp(name, "SpringBoard")) return;
  char *end;
  long points = strtol(value, &end, 10);
  if (*end || points < 1 || points > 10) return;
  Class cls = objc_lookUpClass("SBSystemApertureWindow");
  if (!cls || ![cls isSubclassOfClass:[UIWindow class]]) return;
  SEL sel = @selector(layoutSubviews);
  Method method = class_getInstanceMethod(cls, sel);
  if (!method || strcmp(method_getTypeEncoding(method), "v16@0:8")) return;
  lift = (int)points;
  layoutWindow = (void *)method_getImplementation(method);
  // An inherited implementation belongs to UIWindow. Never replace it there.
  if (!class_addMethod(cls, sel, (IMP)layoutIsland, method_getTypeEncoding(method))) {
    Method own = class_getInstanceMethod(cls, sel);
    if (own != class_getInstanceMethod(class_getSuperclass(cls), sel))
      layoutWindow = (void *)method_setImplementation(own, (IMP)layoutIsland);
  }
}
