// SPDX-License-Identifier: GPL-3.0-or-later

#import <UIKit/UIKit.h>
#import <QuartzCore/QuartzCore.h>
#import <objc/runtime.h>

#include <dlfcn.h>
#include <math.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

// SpringBoardHome's visibility getter, setter and layout interface were observed
// on iPhone14,7. Its SBHStringFromContentVisibility and SBHContentVisibilityIsVisible
// identify these two states. Forward all other states in their original order.
enum { Hidden = 2, VisibleInTransition = 3 };
static void (*setVisibility)(UIView *, SEL, NSUInteger);
static NSUInteger (*visibility)(UIView *, SEL);
static UIEdgeInsets (*listInsets)(UIView *, SEL, NSInteger);
static SEL setSelector, getSelector, insetsSelector;
static Class screenClass, scrollClass, linkClass;
static BOOL (*voiceOverRunning)(void), (*switchControlRunning)(void);
static NSMapTable<UIView *, NSNumber *> *deadlines;
static CADisplayLink *displayLink;

static uint64_t monotonicNS(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000 + ts.tv_nsec;
}

static BOOL onlyGutterExposed(UIView *list) {
    UIWindow *window = list.window;
    if (!window.windowScene || window.screen != [screenClass mainScreen] ||
        voiceOverRunning() || switchControlRunning()) return NO;
    CGRect viewport = window.bounds;
    CGRect page = [list convertRect:list.bounds toView:window];
    if (viewport.size.width < 200 || fabs(page.size.width - viewport.size.width) > 1 ||
        page.size.height < viewport.size.height * 0.72 ||
        CGRectGetMaxY(page) <= CGRectGetMinY(viewport) ||
        CGRectGetMinY(page) >= CGRectGetMaxY(viewport)) return NO;
    CGRect inside = CGRectIntersection(viewport, page);
    CGFloat width = CGRectIsNull(inside) ? 0 : inside.size.width;
    // In the measured drag the adjoining list exposed 2.67–5.33 points.
    // Keep half the layout's own margin for drawing and cap the deferral at 10 pt.
    if (width > 10 || CGRectGetMidX(page) == CGRectGetMidX(viewport)) return NO;
#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wdeprecated-declarations"
    UIEdgeInsets insets = listInsets(list, insetsSelector, window.windowScene.interfaceOrientation);
#pragma clang diagnostic pop
    CGFloat margin = CGRectGetMidX(page) < CGRectGetMidX(viewport) ? insets.right : insets.left;
    if (!isfinite(margin) || width >= margin * 0.5) return NO;
    for (UIView *parent = list.superview; parent; parent = parent.superview) {
        if ([parent isKindOfClass:scrollClass] && [(UIScrollView *)parent isTracking]) return YES;
    }
    return NO;
}

static void stopWatching(void) {
    [displayLink invalidate];
    [displayLink release];
    displayLink = nil;
}

static void publishTransition(UIView *list) {
    [deadlines removeObjectForKey:list];
    setVisibility(list, setSelector, VisibleInTransition);
}

@interface IDroidListVisibility : NSObject
+ (void)refresh:(CADisplayLink *)sender;
@end

@implementation IDroidListVisibility
+ (void)refresh:(CADisplayLink *)sender {
    (void)sender;
    // A list or its window can disappear while the finger is down. Keep lists
    // weak and take a snapshot because invoking the setter may reenter this hook.
    NSArray *lists = deadlines.keyEnumerator.allObjects;
    uint64_t now = monotonicNS();
    for (UIView *list in lists) {
        NSNumber *deadline = [deadlines objectForKey:list];
        if (deadline && (now >= deadline.unsignedLongLongValue || !onlyGutterExposed(list)))
            publishTransition(list);
    }
    if (!lists.count || !deadlines.count) stopWatching();
}
@end

static void requestVisibility(UIView *list, SEL selector, NSUInteger mode) {
    if (![NSThread isMainThread]) {
        setVisibility(list, selector, mode);
        return;
    }
    NSNumber *deadline = [deadlines objectForKey:list];
    if (deadline) {
        if (mode == Hidden) {
            [deadlines removeObjectForKey:list];
        } else {
            if (mode == VisibleInTransition && monotonicNS() < deadline.unsignedLongLongValue &&
                onlyGutterExposed(list)) return;
            publishTransition(list);
        }
        if (!deadlines.count) stopWatching();
        if (mode == VisibleInTransition) return;
    }
    if (mode == VisibleInTransition && deadlines.count < 4 &&
        visibility(list, getSelector) == Hidden && onlyGutterExposed(list)) {
        [deadlines setObject:@(monotonicNS() + 150000000) forKey:list];
        if (!displayLink) {
            displayLink = [[linkClass displayLinkWithTarget:IDroidListVisibility.class
                                                  selector:@selector(refresh:)] retain];
            displayLink.preferredFramesPerSecond = list.window.screen.maximumFramesPerSecond;
            [displayLink addToRunLoop:NSRunLoop.mainRunLoop forMode:NSRunLoopCommonModes];
        }
        return;
    }
    setVisibility(list, selector, mode);
}

__attribute__((constructor)) static void configureListVisibility(void) {
    const char *enable = getenv("IDROID_WIDGET_LIST_VISIBILITY");
    if (!enable || strcmp(enable, "1") || strcmp(getprogname(), "SpringBoard")) return;
    @autoreleasepool {
        // The Metal bundle also loads in processes that do not link UIKit.
        // Resolve its classes and accessibility queries only inside SpringBoard.
        screenClass = NSClassFromString(@"UIScreen");
        scrollClass = NSClassFromString(@"UIScrollView");
        linkClass = NSClassFromString(@"CADisplayLink");
        voiceOverRunning = dlsym(RTLD_DEFAULT, "UIAccessibilityIsVoiceOverRunning");
        switchControlRunning = dlsym(RTLD_DEFAULT, "UIAccessibilityIsSwitchControlRunning");
        if (!screenClass || !scrollClass || !linkClass || !voiceOverRunning || !switchControlRunning) return;
        Class cls = NSClassFromString(@"SBIconListView");
        setSelector = NSSelectorFromString(@"setContentVisibility:");
        getSelector = NSSelectorFromString(@"contentVisibility");
        insetsSelector = NSSelectorFromString(@"layoutInsetsForOrientation:");
        Method setter = class_getInstanceMethod(cls, setSelector);
        Method getter = class_getInstanceMethod(cls, getSelector);
        Method layout = class_getInstanceMethod(cls, insetsSelector);
        if (!setter || !getter || !layout || strcmp(method_getTypeEncoding(setter), "v24@0:8Q16") ||
            strcmp(method_getTypeEncoding(getter), "Q16@0:8") || method_getNumberOfArguments(layout) != 3) return;
        char type[128], arg[16];
        method_getReturnType(layout, type, sizeof type);
        method_getArgumentType(layout, 2, arg, sizeof arg);
        if (strcmp(type, @encode(UIEdgeInsets)) || (strcmp(arg, "q") && strcmp(arg, "Q"))) return;
        listInsets = (void *)method_getImplementation(layout);
        visibility = (void *)method_getImplementation(getter);
        deadlines = [[NSMapTable weakToStrongObjectsMapTable] retain];
        setVisibility = (void *)method_getImplementation(setter);
        // If another firmware inherits this method, override only the list class.
        if (!class_addMethod(cls, setSelector, (IMP)requestVisibility, method_getTypeEncoding(setter)))
            method_setImplementation(setter, (IMP)requestVisibility);
    }
}
