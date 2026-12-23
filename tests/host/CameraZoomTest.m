// SPDX-License-Identifier: GPL-3.0-or-later
#import "../../guest/camera/CameraZoom.m"
#include <assert.h>

static double reported;
static double factor(id self, SEL cmd, NSInteger position) { return reported; }

static void assertNear(double actual, double expected) {
  assert(fabs(actual - expected) < 1e-6);
}

int main(void) {
  @autoreleasepool {
    NSDictionary *wide = @{@"uniqueName": @"Back Camera", @"iDroidStream": @5};
    NSDictionary *dual = @{@"uniqueName": @"Back Dual Wide Camera"};
    NSDictionary *ultra = @{@"uniqueName": @"Back Ultra Wide Camera"};
    assert(!separateWideStream(nil));
    assert(!separateWideStream(@[ultra]));
    assert(!separateWideStream(@[@{@"uniqueName": @"Back Camera"}]));
    assert(!separateWideStream(@[wide, dual]));
    assert(separateWideStream(@[wide, ultra]));

    originalFactor = factor;
    reported = 2;
    double zoom = 1.3;
    for (int i = 0; i < 2; ++i) zoom *= wideFactor(nil, NULL, 0);
    assert(zoom == 1.3);
    assert(wideFactor(nil, NULL, 1) == 2);
    reported = 1.5;
    assert(wideFactor(nil, NULL, 0) == 1.5);

    // Hardware zoom splitting and residual digital crop.
    double hw = 0.0, digital = 0.0;
    splitZoomFactor(3.0, 20.0, &hw, &digital);
    assertNear(hw, 3.0);
    assertNear(digital, 1.0);

    splitZoomFactor(3.0, 2.0, &hw, &digital);
    assertNear(hw, 2.0);
    assertNear(digital, 1.5);

    splitZoomFactor(3.0, 1.0, &hw, &digital);
    assertNear(hw, 1.0);
    assertNear(digital, 3.0);

    splitZoomFactor(1.0, 20.0, &hw, &digital);
    assertNear(hw, 1.0);
    assertNear(digital, 1.0);

    splitZoomFactor(NAN, 20.0, &hw, &digital);
    assertNear(hw, 1.0);
    assertNear(digital, 1.0);

    // Exponential ramp duration and interpolation.
    assertNear(rampDurationForRate(1.0, 4.0, 2.0), 1.0);
    assertNear(rampDurationForRate(4.0, 1.0, 2.0), 1.0);
    assertNear(rampDurationForRate(2.0, 2.0, 2.0), 0.0);
    assertNear(rampFactorAt(1.0, 4.0, 0.0), 1.0);
    assertNear(rampFactorAt(1.0, 4.0, 0.5), 2.0);
    assertNear(rampFactorAt(1.0, 4.0, 1.0), 4.0);
  }
}
