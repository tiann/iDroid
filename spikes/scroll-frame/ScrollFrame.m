// SPDX-License-Identifier: GPL-3.0-or-later
// Opt-in UIKit experiment. Private selectors and their signatures are from
// the Objective-C metadata in UIKitCore, QuartzCore and SpringBoardHome (24B156).
#import <UIKit/UIKit.h>
#import <QuartzCore/QuartzCore.h>
#import <objc/runtime.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>

#include "FramePlan.h"

static unsigned (*startFrame)(id, SEL, int, double, double);
static void (*setDeadline)(id, SEL, double);
static void (*setTime)(id, SEL, double);
static double (*earlyWakeupOffset)(id, SEL);
static double (*expectedWakeup)(id, SEL, double, unsigned);
static void (*handlePan)(UIScrollView *, SEL, UIPanGestureRecognizer *);
static void (*didScroll)(id, SEL, UIScrollView *);
static void (*setVisibility)(id, SEL, NSUInteger);
static Class rootFolder, iconModel;
static SEL visibilitySelector;

// One main-thread transaction can cover several views. The first active
// pan owns the plan. Never carry a plan across windows or between pans.
static __weak UIScrollView *tracked;
static __weak UIWindow *trackedWindow;
static UIUpdateLink *updates;
static FramePlan plan;
static BOOL dispatching, inScroll, nested, inactive;

// SpringBoard can keep isDragging set during the snap after a cancelled
// pan. The gesture ends before that animation starts.
static BOOL trackingPan(UIScrollView *view) {
  if (inactive || !view.isDragging || !view.window || view.isZooming) return NO;
  UIGestureRecognizerState state = view.panGestureRecognizer.state;
  return state == UIGestureRecognizerStateBegan || state == UIGestureRecognizerStateChanged;
}

static BOOL stillTracking(void) {
  UIScrollView *view = tracked;
  return trackingPan(view) && view.window == trackedWindow;
}

static void stopObserving(void);

static unsigned beginFrame(id object, SEL cmd, int reason, double model, double deadline) {
  if (!pthread_main_np() || !updates || nested || plan.committing)
    return startFrame(object, cmd, reason, model, deadline);
  if (!stillTracking()) {
    stopObserving();
    return startFrame(object, cmd, reason, model, deadline);
  }
  double shift = startPlan(&plan, reason, model, deadline, CACurrentMediaTime());
  return startFrame(object, cmd, reason, model - shift, deadline - shift);
}

static void deadlineForUpdate(id object, SEL cmd, double value) {
  setDeadline(object, cmd, pthread_main_np() ? updateDeadline(&plan, value) : value);
}

static void timeForCommit(id object, SEL cmd, double value) {
  setTime(object, cmd, pthread_main_np() ? commitTime(&plan, value) : value);
}

static double leadForDispatch(id object, SEL cmd) {
  double normal = earlyWakeupOffset(object, cmd);
  return pthread_main_np() ? wakeupLead(&plan, normal) : normal;
}

static double wakeForDisplay(id object, SEL cmd, double deadline, unsigned display) {
  double value = expectedWakeup(object, cmd, deadline, display);
  return pthread_main_np() ? scheduledWake(&plan, deadline, display, value) : value;
}

// On 24B156 the expensive Home transitions were 3 -> 2 as the widget
// went offscreen, then 2 -> 3 on a reversal. A single transition can
// outlast the time left after commit at 120 Hz. Keep a nearby widget's
// scene alive across a reversal within the same drag. Never replay a
// superseded state or apply it to a reused view.
@protocol HomeIcon <NSObject>
- (BOOL)isWidgetIcon;
- (BOOL)isWidgetStackIcon;
@end

@protocol HomeIconView
- (id<HomeIcon>)icon;
- (NSUInteger)contentVisibility;
- (BOOL)isEditing;
@end

typedef UIView<HomeIconView> IconView;
enum { kLeaving = 2, kShowing = 3, kMaxWidgets = 8 };
typedef struct {
  __weak IconView *view;
  __weak id model;
} Widget;
static Widget held[kMaxWidgets];
static unsigned heldCount;

enum Position { Outside, Nearby, Visible };
static enum Position position(IconView *icon, UIScrollView *view) {
  if (!icon.window || icon.window != view.window || ![icon isDescendantOfView:view])
    return Outside;
  CGRect rect = [icon convertRect:icon.bounds toView:view];
  CGRect screen = view.bounds;
  if (CGRectIsEmpty(rect)) return Outside;
  if (CGRectIntersectsRect(screen, rect)) return Visible;
  return CGRectIntersectsRect(CGRectInset(screen, -screen.size.width / 2, 0), rect)
             ? Nearby : Outside;
}

static void forgetWidget(unsigned i) {
  --heldCount;
  if (i != heldCount) held[i] = held[heldCount];
  held[heldCount] = (Widget){0};
}

static void releaseWidgets(BOOL all) {
  for (unsigned i = 0; i < heldCount;) {
    IconView *icon = held[i].view;
    id model = held[i].model;
    BOOL valid = icon && model && icon.icon == model && icon.contentVisibility == kShowing;
    enum Position where = valid ? position(icon, tracked) : Outside;
    if (!all && where == Nearby && !icon.isEditing) {
      ++i;
      continue;
    }
    forgetWidget(i);
    if (valid && where != Visible) setVisibility(icon, visibilitySelector, kLeaving);
  }
}

static void visibilityChanged(IconView *icon, SEL cmd, NSUInteger value) {
  if (!pthread_main_np()) return setVisibility(icon, cmd, value);
  for (unsigned i = 0; i < heldCount; ++i) {
    if (held[i].view == icon) {
      forgetWidget(i);
      break;
    }
  }
  if (inScroll && heldCount < kMaxWidgets && value == kLeaving &&
      icon.contentVisibility == kShowing && !icon.isEditing) {
    id<HomeIcon> model = icon.icon;
    if ([model isKindOfClass:iconModel] && (model.isWidgetIcon || model.isWidgetStackIcon) &&
        position(icon, tracked) == Nearby) {
      held[heldCount++] = (Widget){icon, model};
      return;
    }
  }
  setVisibility(icon, cmd, value);
}

static BOOL sameUpdate(UIUpdateInfo *info) {
  return !info.isImmediatePresentationExpected && !info.isPerformingLowLatencyPhases &&
         matchesUpdate(&plan, info.modelTime, info.completionDeadlineTime,
                       info.estimatedPresentationTime);
}

static void endCallbacks(void) {
  if (!nested) return;
  nested = NO;
  [CATransaction commit];
}

static void stopObserving(void) {
  // Let this update close its own child and flush its original parent.
  if (nested || plan.committing) return;
  updates.enabled = NO;
  updates = nil;
  plan = (FramePlan){0};
  dispatching = NO;
  releaseWidgets(YES);
  tracked = nil;
  trackedWindow = nil;
}

static void observe(UIScrollView *view) {
  tracked = view;
  trackedWindow = view.window;
  updates = [UIUpdateLink updateLinkForView:view];
  // A replaced link can still finish its current update. Only the link
  // for the current scroll view may change the plan or close a transaction.
  [updates addActionToPhase:UIUpdateActionPhase.beforeEventDispatch
                    handler:^(UIUpdateLink *link, UIUpdateInfo *info) {
    if (link != updates) return;
    if (sameUpdate(info)) plan.dispatch = CACurrentMediaTime();
    else plan = (FramePlan){0};
    dispatching = plan.shift > 0 && plan.dispatch > 0;
  }];
  [updates addActionToPhase:UIUpdateActionPhase.beforeCADisplayLinkDispatch
                    handler:^(UIUpdateLink *link, UIUpdateInfo *info) {
    if (link != updates) return;
    dispatching = NO;
    if (!plan.shift || !plan.dispatch || nested || !sameUpdate(info)) return;
    // Ensure a parent exists even if the input event did not edit a layer.
    // A DisplayLink's automatic commit constraint stays with the child.
    // Its layer edits still leave with the parent's single UIKit flush.
    [CATransaction setValue:@YES forKey:@"dev.idroid.frame.parent"];
    [CATransaction begin];
    nested = YES;
  }];
  [updates addActionToPhase:UIUpdateActionPhase.afterCADisplayLinkDispatch
                    handler:^(UIUpdateLink *link, __unused UIUpdateInfo *info) {
    if (link == updates) endCallbacks();
  }];
  [updates addActionToPhase:UIUpdateActionPhase.beforeCATransactionCommit
                    handler:^(UIUpdateLink *link, UIUpdateInfo *info) {
    if (link != updates) return;
    endCallbacks();
    plan.committing = plan.dispatch > 0 && sameUpdate(info);
    plan.sawDeadline = NO;
  }];
  [updates addActionToPhase:UIUpdateActionPhase.afterCATransactionCommit
                    handler:^(UIUpdateLink *link, UIUpdateInfo *info) {
    if (link != updates) return;
    if (plan.committing && sameUpdate(info)) finishPlan(&plan, CACurrentMediaTime());
    plan.committing = NO;
  }];
  [updates addActionToPhase:UIUpdateActionPhase.afterUpdateComplete
                    handler:^(UIUpdateLink *link, __unused UIUpdateInfo *info) {
    if (link != updates) return;
    plan.committing = dispatching = NO;
    endCallbacks();
    if (stillTracking()) releaseWidgets(!plan.shift);
    else stopObserving();
  }];
  updates.enabled = YES;
}

static void pan(UIScrollView *view, SEL cmd, UIPanGestureRecognizer *gesture) {
  handlePan(view, cmd, gesture);
  if (!pthread_main_np() || nested || plan.committing || dispatching ||
      gesture != view.panGestureRecognizer || !trackingPan(view)) return;
  if (updates) {
    if (stillTracking()) return;
    stopObserving();
  }
  observe(view);
}

static void scroll(id folder, SEL cmd, UIScrollView *view) {
  if (!pthread_main_np() || !dispatching || inScroll || view != tracked ||
      ![folder isKindOfClass:rootFolder] || !stillTracking())
    return didScroll(folder, cmd, view);
  inScroll = YES;
  didScroll(folder, cmd, view);
  inScroll = NO;
}

// The signature lists the return type followed by self, _cmd and the
// explicit arguments. Reject inherited methods so installing a replacement
// cannot change the implementation on a superclass.
static Method checked(Class cls, SEL selector, const char *signature) {
  Method m = class_getInstanceMethod(cls, selector);
  if (!m || m == class_getInstanceMethod(class_getSuperclass(cls), selector) ||
      method_getNumberOfArguments(m) + 1 != strlen(signature)) return NULL;
  char type[32];
  method_getReturnType(m, type, sizeof(type));
  if (type[0] != signature[0]) return NULL;
  for (unsigned i = 0; i < method_getNumberOfArguments(m); ++i) {
    method_getArgumentType(m, i, type, sizeof(type));
    if (type[0] != signature[i + 1]) return NULL;
  }
  return m;
}

static void installWidgetHooks(void) {
  Class icon = objc_lookUpClass("SBIconView");
  rootFolder = objc_lookUpClass("SBRootFolderView");
  visibilitySelector = sel_registerName("setContentVisibility:");
  Method move = checked(objc_lookUpClass("SBFolderView"), @selector(scrollViewDidScroll:), "v@:@");
  Method visible = checked(icon, visibilitySelector, "v@:Q");
  iconModel = objc_lookUpClass("SBIcon");
  if (!rootFolder || ![icon isSubclassOfClass:UIView.class] || !move ||
      !visible || !checked(icon, @selector(icon), "@@:") ||
      !checked(icon, @selector(contentVisibility), "Q@:") ||
      !checked(icon, @selector(isEditing), "B@:") ||
      !checked(iconModel, @selector(isWidgetIcon), "B@:") ||
      !checked(iconModel, @selector(isWidgetStackIcon), "B@:")) return;
  didScroll = (void *)method_getImplementation(move);
  setVisibility = (void *)method_getImplementation(visible);
  method_setImplementation(move, (IMP)scroll);
  method_setImplementation(visible, (IMP)visibilityChanged);
}

static void install(void) {
  Class transaction = object_getClass(CATransaction.class);
  SEL start = sel_registerName("startFrameWithReason:beginTime:commitDeadline:");
  Method begin = checked(transaction, start, "I@:idd");
  Method deadline = checked(transaction, sel_registerName("setUpdateDeadline:"), "v@:d");
  Method commit = checked(transaction, sel_registerName("setCommitTime:"), "v@:d");
  Method drag = checked(UIScrollView.class, sel_registerName("handlePan:"), "v@:@");
  Class displayLink = object_getClass(CADisplayLink.class);
  Method offset = checked(displayLink, sel_registerName("earlyWakeupOffset"), "d@:");
  SEL wake = sel_registerName("expectedWakeupBeforeCommitDeadline:forDisplayWithId:");
  Method expected = checked(displayLink, wake, "d@:dI");
  if (!drag || !begin || !deadline || !commit || !offset || !expected) return;
  startFrame = (void *)method_getImplementation(begin);
  setDeadline = (void *)method_getImplementation(deadline);
  setTime = (void *)method_getImplementation(commit);
  handlePan = (void *)method_getImplementation(drag);
  earlyWakeupOffset = (void *)method_getImplementation(offset);
  expectedWakeup = (void *)method_getImplementation(expected);
  method_setImplementation(expected, (IMP)wakeForDisplay);
  method_setImplementation(offset, (IMP)leadForDispatch);
  method_setImplementation(begin, (IMP)beginFrame);
  method_setImplementation(deadline, (IMP)deadlineForUpdate);
  method_setImplementation(commit, (IMP)timeForCommit);
  method_setImplementation(drag, (IMP)pan);
  if (!strcmp(getprogname(), "SpringBoard")) installWidgetHooks();
  [NSNotificationCenter.defaultCenter addObserverForName:UIApplicationWillResignActiveNotification
      object:nil queue:NSOperationQueue.mainQueue usingBlock:^(__unused NSNotification *note) {
    inactive = YES;
    stopObserving();
  }];
  [NSNotificationCenter.defaultCenter addObserverForName:UIApplicationDidBecomeActiveNotification
      object:nil queue:NSOperationQueue.mainQueue usingBlock:^(__unused NSNotification *note) {
    inactive = NO;
  }];
}

__attribute__((constructor)) static void scrollFrames(void) {
  [NSNotificationCenter.defaultCenter addObserverForName:UIApplicationDidFinishLaunchingNotification
      object:nil queue:NSOperationQueue.mainQueue usingBlock:^(__unused NSNotification *note) {
    static dispatch_once_t once;
    dispatch_once(&once, ^{ install(); });
  }];
}
