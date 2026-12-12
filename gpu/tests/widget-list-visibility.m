// SPDX-License-Identifier: GPL-3.0-or-later

// Exercise visibility delivery in a standalone guest without a window server.
#import "../bundle/widget_list_visibility.m"
#include <assert.h>
#include <stdio.h>

static BOOL tracking, accessibility;
static NSUInteger transitions[16], calls, invalidations;

@interface TestWindow : NSObject
@end
@implementation TestWindow
+ (id)mainScreen { return self; }
+ (NSInteger)maximumFramesPerSecond { return 120; }
- (id)screen { return self.class; }
- (id)windowScene { return self; }
- (NSInteger)interfaceOrientation { return UIInterfaceOrientationPortrait; }
- (CGRect)bounds { return CGRectMake(0, 0, 390, 844); }
- (BOOL)isTracking { return tracking; }
- (id)superview { return nil; }
@end

@interface TestList : NSObject {
@public CGFloat x; NSUInteger state;
}
@end
static TestWindow *window;
@implementation TestList
- (id)init {
    if ((self = [super init])) { x = -387; state = Hidden; }
    return self;
}
- (id)window { return window; }
- (id)superview { return window; }
- (CGRect)bounds { return CGRectMake(0, 0, 390, 965); }
- (CGRect)convertRect:(CGRect)r toView:(id)view { return CGRectOffset(r, x, 0); }
@end

@interface TestLink : NSObject
@end
@implementation TestLink
+ (id)displayLinkWithTarget:(id)target selector:(SEL)sel { return [[[self alloc] init] autorelease]; }
- (void)setPreferredFramesPerSecond:(NSInteger)fps { assert(fps == 120); }
- (void)addToRunLoop:(NSRunLoop *)loop forMode:(NSString *)mode { assert(loop == NSRunLoop.mainRunLoop); }
- (void)invalidate { ++invalidations; }
@end

static BOOL accessibilityEnabled(void) { return accessibility; }
static NSUInteger get(UIView *list, SEL ignored) { return ((TestList *)list)->state; }
static UIEdgeInsets margins(UIView *list, SEL sel, NSInteger orientation) {
    assert(orientation == UIInterfaceOrientationPortrait);
    return (UIEdgeInsets){0, 28, 0, 28};
}
static void set(UIView *list, SEL ignored, NSUInteger mode) {
    assert(calls < sizeof transitions / sizeof transitions[0]);
    transitions[calls++] = mode;
    ((TestList *)list)->state = mode;
}
static void request(TestList *list, NSUInteger mode) { requestVisibility((UIView *)list, setSelector, mode); }

int main(void) {
    @autoreleasepool {
        window = [TestWindow new];
        screenClass = scrollClass = TestWindow.class;
        linkClass = TestLink.class;
        voiceOverRunning = switchControlRunning = accessibilityEnabled;
        visibility = get; listInsets = margins; setVisibility = set;
        deadlines = [[NSMapTable weakToStrongObjectsMapTable] retain];
        tracking = YES;
        TestList *list = [TestList new];

        request(list, VisibleInTransition);
        request(list, VisibleInTransition);
        [IDroidListVisibility refresh:nil];
        assert(!calls && deadlines.count == 1 && displayLink);
        request(list, Hidden);
        assert(calls == 1 && transitions[0] == Hidden && !displayLink && !deadlines.count);

        request(list, VisibleInTransition);
        request(list, 0);  // A committed visible state follows the pending transition.
        assert(calls == 3 && transitions[1] == VisibleInTransition && transitions[2] == 0);
        request(list, Hidden);
        request(list, VisibleInTransition);
        list->x = -350;
        [IDroidListVisibility refresh:nil];
        [IDroidListVisibility refresh:nil];
        assert(calls == 5 && list->state == VisibleInTransition && !displayLink);

        list->x = -387;
        request(list, Hidden);
        request(list, VisibleInTransition);
        tracking = NO;
        [IDroidListVisibility refresh:nil];
        assert(calls == 7 && list->state == VisibleInTransition && !displayLink);

        tracking = YES;
        accessibility = YES;
        request(list, Hidden);
        request(list, VisibleInTransition);
        assert(calls == 9 && !displayLink);
        accessibility = NO;
        request(list, Hidden);
        request(list, VisibleInTransition);
        [deadlines setObject:@0 forKey:(UIView *)list];
        [IDroidListVisibility refresh:nil];
        assert(calls == 11 && list->state == VisibleInTransition && !displayLink);

        request(list, Hidden);
        TestList *removed = [TestList new];
        request(removed, VisibleInTransition);
        [removed release];
        [list release];
        [IDroidListVisibility refresh:nil];
        assert(calls == 12 && !displayLink && invalidations == 6);
        [deadlines release];
        [window release];
        puts("PASS list visibility cancellation, publication, expiry, accessibility and weak ownership");
    }
    return 0;
}
